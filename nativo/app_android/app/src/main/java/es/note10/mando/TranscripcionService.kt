package es.note10.mando

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.ServiceInfo
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.Vad
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * La transcripción del sonido del portátil (pestaña Transcripción, desde el 7-12-2026). Servicio en primer plano:
 * sigue con la pantalla apagada o con la app en segundo plano.
 *
 * Orden de las cosas: carga los modelos, abre su socket «note10mando_audio» (solo acepta a adb) y SOLO ENTONCES
 * pide al puente «transcribir empezar <origen>»; el puente arranca enviar_audio.exe, que llega al socket por
 * «adb forward». Para parar, el hilo que lee el audio deja de leer y cierra el socket: enviar_audio ve que no puede
 * enviar y termina solo (y el puente lo para si no).
 *
 * Es el código medido el 7-12 (Voz.kt) con sus condiciones: el directo (Kroko + Silero) se crea en un hilo con
 * prioridad de audio, Parakeet y CAM++ con la normal (los hilos de ONNX Runtime heredan la del que crea el modelo);
 * Oido y Juntador solo se tocan desde el hilo que lee.
 */
class TranscripcionService : Service() {
    companion object {
        private const val TAG = "Transcripcion"
        private const val SOCKET = "note10mando_audio"
        private const val MAX_HORAS = 4
        @Volatile private var trabajo: Trabajo? = null
        val activa get() = trabajo != null

        /** Desde la pantalla (hilo principal). Devuelve por qué no puede empezar, o null si empieza. */
        fun empezar(ctx: Context, origen: String): String? {
            if (trabajo != null || Transcripcion.fase.value != Transcripcion.Fase.PARADA) return "Ya está en marcha"
            if (Medicion.corriendo) return "Hay una medición en marcha en el móvil"
            if (Enlace.estado.value != Enlace.Estado.CONECTADO) return "El portátil no está conectado"
            if (!Voz.Rutas(File(ctx.getExternalFilesDir(null), "modelos")).completas()) return "Faltan los modelos de voz en el móvil"
            VistaPrevia.cerrar("empieza una transcripción")   // la transcripción va justa de tiempo: sin cámara
            Transcripcion.fase.value = Transcripcion.Fase.CARGANDO
            Transcripcion.mensaje.value = null
            ctx.startForegroundService(Intent(ctx, TranscripcionService::class.java).putExtra("origen", origen)
                .putExtra("grabar_yo", Transcripcion.grabarYo.value).putExtra("grabar_todo", Transcripcion.grabarTodo.value)
                .putExtra("guardar_solo", Transcripcion.guardarSolo.value))
            return null
        }

        fun parar() { trabajo?.parar(null) }

        /** Solo la app de depuración: la prueba de turnos con dos wav que prepara el PC (origen «prueba»). */
        fun depurable(ctx: Context) = (ctx.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0

        /** El puente contestó a «transcribir empezar»: si no pudo, se deja de esperar el sonido. */
        fun respuestaPuente(ok: Boolean, texto: String) {
            if (!ok) trabajo?.parar(texto.ifEmpty { "El portátil no pudo mandar el sonido" })
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("transcripcion", "Transcripción", NotificationManager.IMPORTANCE_LOW))
        val abrir = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT),
            PendingIntent.FLAG_IMMUTABLE)
        val aviso = Notification.Builder(this, "transcripcion")
            .setContentTitle("Transcribiendo el sonido del portátil")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(abrir)
            .setOngoing(true)
            .build()
        // siempre primero: Android exige startForeground después de startForegroundService
        startForeground(2, aviso, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        val origen = intent?.getStringExtra("origen")?.takeIf { o -> Transcripcion.ORIGENES.any { it.first == o } || (o == "prueba" && depurable(this)) }
        if (trabajo != null) return START_NOT_STICKY
        if (origen == null) {
            Handler(Looper.getMainLooper()).post { Transcripcion.fase.value = Transcripcion.Fase.PARADA }
            stopForeground(STOP_FOREGROUND_REMOVE); stopSelf(); return START_NOT_STICKY
        }
        val t = Trabajo(origen, intent.getBooleanExtra("grabar_yo", false), intent.getBooleanExtra("grabar_todo", false),
            intent.getBooleanExtra("guardar_solo", false))
        trabajo = t
        thread(name = "transcripcion") {
            try { t.correr() } finally {
                trabajo = null
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                // el enlace siguió abierto por la transcripción aunque la app no estuviera a la vista: se cierra cuando
                // ha salido el texto al PC y ha llegado su respuesta
                Handler(Looper.getMainLooper()).postDelayed({ if (!MainActivity.visible && !activa) Enlace.parar() }, 8000)
            }
        }
        return START_NOT_STICKY
    }

    private inner class Trabajo(val origen: String, val grabarYo: Boolean, val grabarTodo: Boolean, val guardarSolo: Boolean) {
        @Volatile var parando = false
        @Volatile var motivo: String? = null
        private val principal = Handler(Looper.getMainLooper())
        private val T = Transcripcion
        private val SR = Voz.SR
        private val rutas = Voz.Rutas(File(getExternalFilesDir(null), "modelos"))
        private val audioMuestras = AtomicLong(0)
        /** Llegó el canal del micrófono («Yo»). */
        @Volatile private var conMicro = false

        private fun ui(f: () -> Unit) { principal.post(f) }

        fun parar(porque: String?) {
            if (porque != null && motivo == null) motivo = porque
            parando = true
            // si está esperando a que llegue el portátil, despierta a accept() (esa conexión se rechaza y sale)
            thread(isDaemon = true) { runCatching { LocalSocket().use { it.connect(LocalSocketAddress(SOCKET)) } } }
        }

        fun correr() {
            val despierto = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "note10mando:transcripcion")
                .apply { acquire((MAX_HORAS * 60 + 10) * 60 * 1000L) }
            ui {
                T.fase.value = Transcripcion.Fase.CARGANDO; T.lineas.clear(); T.parcial.value = ""
                T.segundos.doubleValue = 0.0; T.hablantes.intValue = 0; T.mensaje.value = null; T.guardada.value = null
                T.nivelResto.floatValue = -120f; T.nivelYo.floatValue = -120f; T.conMicro.value = false; T.microNombre.value = ""; T.microMudo.value = false
            }
            val dir = Transcripcion.dir(this@TranscripcionService)
            var recP: OfflineRecognizer? = null
            var huella: SpeakerEmbeddingExtractor? = null
            val sesion = AtomicReference<Sesion?>(null)
            var guardada: String? = null
            fun guardar() {
                val s = sesion.get() ?: return
                if (s.vacia) return
                // el nombre del micro llega con la respuesta del puente, algo después que el sonido
                if (conMicro) s.micro = T.microNombre.value.ifEmpty { "sí" }
                try { s.guardar(dir, audioMuestras.get() / SR.toDouble()); guardada = s.nombre }
                catch (e: IOException) { Log.e(TAG, "no pude guardar", e); if (motivo == null) motivo = "No pude guardar la transcripción" }
            }
            try {
                recP = Voz.parakeet(rutas.parakeet, 2)
                huella = Voz.huella(rutas.campp)
                val refinador = Refinador(recP, huella, Voz.UMBRAL_VOZ, Voz.MIN_HUELLA)
                val cola = LinkedBlockingQueue<Frase>()
                val seguir = AtomicBoolean(true)
                val hiloP = thread(name = "refinado") {
                    var ultimoGuardado = SystemClock.elapsedRealtime()
                    while (seguir.get() || cola.isNotEmpty()) {
                        val f = cola.poll(200, TimeUnit.MILLISECONDS) ?: continue
                        val r = try { refinador.refinar(f) } catch (e: Exception) { Log.e(TAG, "refinado", e); null }
                        // si Parakeet no saca nada, vale lo que escribió el directo
                        val texto = r?.texto?.trim()?.ifEmpty { null } ?: f.directo.trim()
                        if (texto.isEmpty()) { ui { T.quitar(f.ids) }; continue }
                        val ini = f.inicio / SR.toDouble(); val fin = f.fin / SR.toDouble()
                        val hablante = r?.hablante ?: -1; val idioma = r?.idioma ?: ""
                        sesion.get()?.anadir(ini, fin, hablante, idioma, texto, f.directo)
                        val l = Transcripcion.Linea(f.ids, ini, fin, texto, f.directo, hablante, idioma, true)
                        val voces = refinador.hablantes
                        ui { T.reemplazar(l); T.hablantes.intValue = voces }
                        if (SystemClock.elapsedRealtime() - ultimoGuardado > 60_000) { guardar(); ultimoGuardado = SystemClock.elapsedRealtime() }
                    }
                }
                val hiloD = thread(name = "directo") { directo(cola, sesion) }
                hiloD.join()
                seguir.set(false)
                ui { T.fase.value = Transcripcion.Fase.TERMINANDO; T.parcial.value = "" }
                hiloP.join()
            } catch (t: Throwable) {
                Log.e(TAG, "fallo", t)
                if (motivo == null) motivo = "Algo falló: ${t.message}"
            } finally {
                guardar()
                runCatching { recP?.release() }; runCatching { huella?.release() }
                // «guardar solo»: al PC sin preguntar (el puente le pone nombre y le junta el audio grabado)
                val g0 = guardada
                if (guardarSolo && g0 != null) Exportar.alPc(File(dir, g0), true)?.let { if (motivo == null) motivo = "No se envió al PC: $it" }
                if (despierto.isHeld) despierto.release()
                val m = motivo; val g = guardada
                ui {
                    T.fase.value = Transcripcion.Fase.PARADA; T.parcial.value = ""; T.mensaje.value = m; T.guardada.value = g
                    T.cambiosHistorial.intValue++
                    // una prueba por adb pudo cambiar grabar/guardar solo en memoria: vuelven los ajustes del usuario
                    if (T.ajustesDePrueba) { T.ajustesDePrueba = false; T.cargar(applicationContext) }
                }
            }
        }

        private fun directo(cola: LinkedBlockingQueue<Frase>, sesion: AtomicReference<Sesion?>) {
            var rec: OnlineRecognizer? = null
            var vad: Vad? = null
            var servidor: LocalServerSocket? = null
            var conexion: LocalSocket? = null
            var pedido = false
            try {
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                rec = Voz.kroko(rutas.krokoEs, 1)
                vad = Voz.silero(rutas.silero, Voz.UMBRAL_VAD, Voz.SILENCIO_MIN, Voz.VOZ_MAX)
                if (parando) return
                // primero el socket, luego pedir el sonido: así solo puede llegar a esta app
                servidor = try { LocalServerSocket(SOCKET) } catch (e: IOException) {
                    motivo = "El canal del sonido está ocupado (¿hay una medición en marcha?)"; return
                }
                ui { T.fase.value = Transcripcion.Fase.ESPERANDO }
                val grabar = (if (grabarYo) " grabar_yo" else "") + (if (grabarTodo) " grabar_todo" else "")
                if (!Enlace.enviar("transcribir empezar $origen$grabar")) { motivo = "El portátil no está conectado"; return }
                pedido = true
                conexion = Voz.aceptarDeAdb(servidor, SOCKET, 30_000, sigue = { !parando })
                if (conexion == null) { if (motivo == null && !parando) motivo = "El portátil no mandó el sonido en 30 s"; return }
                conexion.soTimeout = 10_000     // llega un bloque cada 20 ms, también en silencio
                val s = Sesion(origen, System.currentTimeMillis())
                sesion.set(s)
                ui { T.fase.value = Transcripcion.Fase.ESCUCHANDO }
                val lector = LectorAudio(DataInputStream(BufferedInputStream(conexion.inputStream, 1 shl 16)))
                val juntador = Juntador(Voz.MIN_PARAKEET) { cola.put(it) }
                // «Yo» por el canal del micrófono: cada frase de Silero se parte donde cambia quién habla
                val lados = Lados()
                var idNuevo = -1
                val oido = Oido(rec, vad, Voz.RELLENO) { f ->
                    if (f.directo.isNotBlank()) {
                        val l = Transcripcion.Linea(f.ids, f.inicio / SR.toDouble(), f.fin / SR.toDouble(), f.directo.trim(), f.directo, -1, "", false)
                        ui { T.lineas.add(l) }
                    }
                    for (trozo in lados.partir(f) { idNuevo-- }) juntador.anadir(trozo)
                }
                try {
                    lector.leerCabecera()
                    lados.conMicro = lector.canales == 2
                    conMicro = lados.conMicro
                    ui { T.conMicro.value = lados.conMicro }
                    var siguientePintado = 0L
                    var mudoDesde = -1L; var mudo = false
                    val limite = MAX_HORAS * 3600L * SR
                    while (!parando) {
                        val r = lector.siguiente({ oido.meter(it) }, { a, b -> lados.meter(a, b) })
                        if (r < 0) { if (motivo == null) motivo = "El portátil dejó de mandar el sonido"; break }
                        if (r == 0) continue
                        juntador.tick(oido.procesadas, oido.hayVoz())
                        audioMuestras.set(lector.recibidas)
                        val ahora = SystemClock.elapsedRealtime()
                        if (ahora >= siguientePintado) {
                            val p = oido.parcial(); val seg = lector.recibidas / SR.toDouble()
                            val (nr, ny) = lados.niveles(8)
                            // silencio digital (ni ruido de fondo) 10 s seguidos: el micrófono no está dando sonido
                            if (lados.conMicro && ny <= -119f) { if (mudoDesde < 0) mudoDesde = ahora } else mudoDesde = -1L
                            val mudoAhora = mudoDesde >= 0 && ahora - mudoDesde >= 10_000
                            val cambio = mudoAhora != mudo; mudo = mudoAhora
                            ui { T.parcial.value = p; T.segundos.doubleValue = seg; T.nivelResto.floatValue = nr; T.nivelYo.floatValue = ny
                                 if (cambio) T.microMudo.value = mudoAhora }
                            siguientePintado = ahora + 250
                        }
                        if (lector.recibidas >= limite) { motivo = "Llegó al máximo de $MAX_HORAS horas"; break }
                    }
                } catch (e: IOException) {
                    // cable quitado, portátil apagado...: lo oído hasta aquí se guarda igual
                    if (motivo == null && !parando) motivo = "Se cortó el sonido del portátil"
                }
                oido.acabar()
                juntador.vaciar()
                audioMuestras.set(lector.recibidas)
            } catch (t: Throwable) {
                Log.e(TAG, "directo", t)
                if (motivo == null) motivo = "Algo falló en el directo: ${t.message}"
            } finally {
                runCatching { conexion?.shutdownInput() }; runCatching { conexion?.close() }; runCatching { servidor?.close() }
                if (pedido) Enlace.enviar("transcribir parar")
                runCatching { vad?.release() }; runCatching { rec?.release() }
            }
        }
    }
}
