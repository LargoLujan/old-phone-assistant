package es.note10.mando

import android.content.Context
import android.graphics.BitmapFactory
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.util.Log
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.util.concurrent.Executors
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * El enlace con el puente del portátil (nativo/puente_portatil/puente.exe), 7-12-2026.
 *
 * La app abre un socket local («note10mando_control») y el portátil llega a él por adb:
 *   adb forward tcp:28651 localabstract:note10mando_control
 * Solo se aceptan conexiones de adb (uid 2000): otra app del móvil no puede hablar con nosotros. El puente, a su
 * vez, nos manda un reto y solo hace caso si contestamos con HMAC-SHA256 de la clave que él dejó por el cable en
 * files/enlace.clave (adb shell run-as). El móvil solo manda órdenes cerradas: verbo + identificador.
 *
 * Mensajes: 4 bytes de longitud (little-endian) + texto UTF-8. Del puente llega JSON; al puente van palabras.
 */
object Enlace {
    private const val TAG = "Enlace"
    private const val NOMBRE = "note10mando_control"
    private const val UID_ADB = 2000

    enum class Estado { SIN_PORTATIL, COMPROBANDO, CONECTADO }

    class AppPc(val id: String, val nombre: String, val web: Boolean, val icono: ImageBitmap?)
    class MicroPc(val id: String, val nombre: String, val defecto: Boolean)
    class SalidaPc(val id: String, val nombre: String, val tipo: String)
    class ProyectoPc(val id: String, val nombre: String, val detalle: String, val espacio: Boolean)

    val estado = mutableStateOf(Estado.SIN_PORTATIL)
    val equipo = mutableStateOf("")
    val versionPuente = mutableStateOf("")
    val apps = mutableStateListOf<AppPc>()
    /** El puente ya mandó la lista de apps / el estado de la cámara (para la pantalla de carga). */
    val appsRecibidas = mutableStateOf(false)
    val camaraRecibida = mutableStateOf(false)
    /** Los micrófonos del portátil (micro0, micro1...) y cuál es «Yo»: «defecto», «ninguno» o uno de la lista. */
    val micros = mutableStateListOf<MicroPc>()
    val microElegido = mutableStateOf("defecto")
    val volumen = mutableIntStateOf(-1)
    val silencio = mutableStateOf(false)
    /** Modo de energía de Windows: «eficiencia», «equilibrado», «rendimiento», «otro» o vacío si no se sabe (1.3.0). */
    val energia = mutableStateOf("")
    /** Mantener activo en el portátil (puente 1.5.0): true/false, o null si el puente no lo trae o no hay portátil. */
    val activoPc = mutableStateOf<Boolean?>(null)
    /** Herramientas del PC (puente 1.6.0): si el puente las trae, la salida de audio que suena y el micrófono. */
    val herramientas = mutableStateOf(false)
    val salidaNombre = mutableStateOf("")
    val salidaTipo = mutableStateOf("")
    val microSilencio = mutableStateOf(false)
    val hayMicro = mutableStateOf(false)
    /** Las salidas de audio (salida0...) y cuál suena; los proyectos recientes de VS Code (proy0...). */
    val salidas = mutableStateListOf<SalidaPc>()
    val salidaElegida = mutableStateOf("")
    val proyectos = mutableStateListOf<ProyectoPc>()
    val proyectosRecibidos = mutableStateOf(false)
    /** Red del PC: «wifi» (con rayas de 0 a 5, -1 si no se sabe), «cable», «ninguna» o vacío (puente antiguo). */
    val redTipo = mutableStateOf("")
    val redBarras = mutableIntStateOf(-1)
    /** Estado del asistente de la webcam (lo pide el puente a su página local); null si no está funcionando. */
    val camara = mutableStateOf<JSONObject?>(null)
    /** Último aviso del portátil («Abriendo Spotify»); la pantalla lo enseña un momento. */
    val aviso = mutableStateOf<Pair<Long, String>?>(null)
    /** Qué sonido manda ahora el portátil a la transcripción («navegador», «teams», «sistema» o vacío). */
    val audioPc = mutableStateOf("")
    /** El portátil está grabando (sigue aunque se caiga el enlace) y cuántas transcripciones esperan «Guardar como». */
    val grabandoPc = mutableStateOf(false)
    val pendientesPc = mutableIntStateOf(0)
    /** Carpeta del PC donde se guardan las transcripciones. */
    val carpetaPc = mutableStateOf("")
    /** La chuleta de las llamadas (chuleta.txt en la carpeta del proyecto en el PC; puente 1.8.0), para el «Modo llamada». */
    val chuleta = mutableStateOf("")

    private val principal = Handler(Looper.getMainLooper())
    private val envios = Executors.newSingleThreadExecutor { Thread(it, "enlace-envio").apply { isDaemon = true } }
    private lateinit var dirArchivos: File
    @Volatile private var activo = false
    @Volatile private var hilo: Thread? = null
    @Volatile private var salida: OutputStream? = null
    @Volatile private var cliente: LocalSocket? = null

    /** Empieza a esperar al portátil (al verse la app). */
    @Synchronized fun empezar(ctx: Context) {
        if (activo) return
        dirArchivos = ctx.filesDir
        activo = true
        hilo = Thread(::bucle, "enlace").apply { isDaemon = true; start() }
    }

    /** Deja de escuchar (al irse la app al fondo). */
    @Synchronized fun parar() {
        if (!activo) return
        activo = false
        try { cliente?.close() } catch (_: IOException) {}
        // accept() no se desbloquea al cerrar el LocalServerSocket: se le despierta conectándose a sí mismo
        try { LocalSocket().use { it.connect(LocalSocketAddress(NOMBRE)) } } catch (_: IOException) {}
        hilo = null
    }

    /** Manda una orden al portátil, p. ej. «abrir spotify». Si no hay portátil, no hace nada y devuelve false. */
    fun enviar(orden: String): Boolean {
        val s = salida ?: return false
        envios.execute {
            try { escribir(s, orden) } catch (e: IOException) { Log.w(TAG, "envío: ${e.message}") }
        }
        return true
    }

    private fun alPrincipal(f: () -> Unit) = principal.post(f)

    private fun bucle() {
        val servidor = try { LocalServerSocket(NOMBRE) } catch (e: IOException) {
            Log.e(TAG, "no pude abrir el socket: ${e.message}"); activo = false; return
        }
        try {
            while (activo) {
                val c = try { servidor.accept() } catch (e: IOException) { break }
                if (!activo) { c.close(); break }
                if (c.peerCredentials.uid != UID_ADB) { Log.w(TAG, "rechazado uid ${c.peerCredentials.uid}"); c.close(); continue }
                atender(c)
            }
        } finally {
            servidor.close()
            alPrincipal { estado.value = Estado.SIN_PORTATIL }
        }
    }

    private fun atender(c: LocalSocket) {
        cliente = c
        var latido: Thread? = null
        try {
            c.soTimeout = 8000   // el puente manda el estado cada segundo
            val ent = DataInputStream(BufferedInputStream(c.inputStream, 1 shl 16))
            val sal = BufferedOutputStream(c.outputStream)
            alPrincipal { estado.value = Estado.COMPROBANDO }
            while (activo) {
                val m = JSONObject(leer(ent))
                when (m.optString("t")) {
                    "hola" -> {
                        val eq = m.optString("equipo"); val v = m.optString("puente")
                        alPrincipal { equipo.value = eq; versionPuente.value = v }
                        escribir(sal, prueba(m.getString("reto")))
                    }
                    "clave_nueva" -> escribir(sal, prueba(m.getString("reto")))
                    "bienvenido" -> {
                        salida = sal
                        alPrincipal { estado.value = Estado.CONECTADO }
                        if (VistaPrevia.hayAnfitriones()) enviar("vista si")   // el puente lo olvida con cada enlace
                        if (Retorno.abierto) enviar("retorno empezar")          // ídem: lo para al caerse el enlace
                        latido = Thread({
                            try { while (true) { Thread.sleep(5000); enviar("ping") } } catch (_: InterruptedException) {}
                        }, "enlace-latido").apply { isDaemon = true; start() }
                    }
                    "apps" -> {
                        val l = m.getJSONArray("lista")
                        val nuevas = (0 until l.length()).map { i ->
                            val a = l.getJSONObject(i)
                            val png = a.optString("icono").takeIf { it.isNotEmpty() }?.let { Base64.decode(it, Base64.DEFAULT) }
                            val bmp = png?.let { BitmapFactory.decodeByteArray(it, 0, it.size)?.asImageBitmap() }
                            AppPc(a.getString("id"), a.getString("nombre"), a.optBoolean("web"), bmp)
                        }
                        alPrincipal { apps.clear(); apps.addAll(nuevas); appsRecibidas.value = true }
                    }
                    "salidas" -> {
                        val l = m.getJSONArray("lista")
                        val nuevas = (0 until l.length()).map { i -> l.getJSONObject(i).let { SalidaPc(it.getString("id"), it.getString("nombre"), it.optString("tipo")) } }
                        val a = m.optString("actual")
                        alPrincipal { salidas.clear(); salidas.addAll(nuevas); salidaElegida.value = a }
                    }
                    "vscode" -> {
                        val l = m.getJSONArray("lista")
                        val nuevos = (0 until l.length()).map { i -> l.getJSONObject(i).let { ProyectoPc(it.getString("id"), it.getString("nombre"), it.optString("detalle"), it.optBoolean("espacio")) } }
                        alPrincipal { proyectos.clear(); proyectos.addAll(nuevos); proyectosRecibidos.value = true }
                    }
                    "micros" -> {
                        val l = m.getJSONArray("lista")
                        val nuevos = (0 until l.length()).map { i -> l.getJSONObject(i).let { MicroPc(it.getString("id"), it.getString("nombre"), it.optBoolean("defecto")) } }
                        val e = m.optString("elegido", "defecto")
                        alPrincipal { micros.clear(); micros.addAll(nuevos); microElegido.value = e }
                    }
                    "estado" -> {
                        val v = m.optInt("volumen", -1); val s = m.optBoolean("silencio"); val a = m.optString("audio")
                        val g = m.optBoolean("grabando"); val pe = m.optInt("pendientes"); val en = m.optString("energia")
                        val ac = if (m.has("activo")) m.optBoolean("activo") else null
                        val her = m.has("salida"); val sn = m.optString("salida"); val st = m.optString("salida_tipo")
                        val ms = m.optBoolean("micro_silencio"); val hm = m.optBoolean("hay_micro")
                        alPrincipal { herramientas.value = her; salidaNombre.value = sn; salidaTipo.value = st; microSilencio.value = ms; hayMicro.value = hm }
                        alPrincipal { volumen.intValue = v; silencio.value = s; audioPc.value = a; grabandoPc.value = g; pendientesPc.intValue = pe; energia.value = en; activoPc.value = ac }
                    }
                    "red" -> {
                        val t = m.optString("tipo"); val b = m.optInt("barras", -1)
                        alPrincipal { redTipo.value = t; redBarras.intValue = b }
                    }
                    "ficha" -> alPrincipal { Monitor.ficha.value = m }
                    "monitor" -> alPrincipal { Monitor.recibir(m) }
                    "pc" -> {
                        val c = m.optString("carpeta")
                        alPrincipal { carpetaPc.value = c }
                    }
                    "chuleta" -> {
                        val t = m.optString("texto")
                        alPrincipal { chuleta.value = t }
                    }
                    "camara" -> {
                        val d = m.optJSONObject("datos")
                        VistaPrevia.estadoWebcam(d)   // aquí mismo: si la webcam arranca, la vista previa suelta la cámara ya
                        alPrincipal { camara.value = d; camaraRecibida.value = true }
                    }
                    "hecho" -> {
                        val t = m.optString("texto")
                        // si el portátil no puede mandar el sonido, la transcripción deja de esperarlo ya
                        if (m.optString("orden") == "transcribir") {
                            if (m.has("micro")) { val mic = m.optString("micro"); alPrincipal { Transcripcion.microNombre.value = mic } }
                            TranscripcionService.respuestaPuente(m.optBoolean("ok"), t)
                        }
                        if (t.isNotEmpty()) alPrincipal { aviso.value = System.currentTimeMillis() to t }
                    }
                }
            }
        } catch (e: Exception) {
            Log.i(TAG, "enlace cerrado: ${e.message}")
        } finally {
            latido?.interrupt()
            VistaPrevia.sinPortatil()
            salida = null
            cliente = null
            try { c.close() } catch (_: IOException) {}
            alPrincipal { estado.value = Estado.SIN_PORTATIL; grabandoPc.value = false; appsRecibidas.value = false; camaraRecibida.value = false; redTipo.value = ""; energia.value = ""; activoPc.value = null; herramientas.value = false; proyectosRecibidos.value = false; salidas.clear(); proyectos.clear() }
        }
    }

    private fun prueba(reto: String): String {
        val f = File(dirArchivos, "enlace.clave")
        val clave = if (f.isFile) f.readText().trim() else ""
        if (clave.length != 64) return "sin_clave"
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(desdeHex(clave), "HmacSHA256"))
        return "prueba " + mac.doFinal("note10mando|v1|$reto".toByteArray()).joinToString("") { "%02x".format(it) }
    }

    private fun desdeHex(s: String) = ByteArray(s.length / 2) { s.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private fun leer(ent: DataInputStream): String {
        val b = ByteArray(4); ent.readFully(b)
        val n = (b[0].toInt() and 255) or ((b[1].toInt() and 255) shl 8) or ((b[2].toInt() and 255) shl 16) or ((b[3].toInt() and 255) shl 24)
        require(n in 0..(8 shl 20)) { "mensaje demasiado grande" }
        val d = ByteArray(n); ent.readFully(d)
        return String(d, Charsets.UTF_8)
    }

    @Synchronized private fun escribir(s: OutputStream, texto: String) {
        val d = texto.toByteArray(Charsets.UTF_8)
        val n = d.size
        s.write(byteArrayOf(n.toByte(), (n shr 8).toByte(), (n shr 16).toByte(), (n shr 24).toByte()))
        s.write(d)
        s.flush()
    }
}
