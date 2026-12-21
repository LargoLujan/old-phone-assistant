package es.note10.mando

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.SurfaceTexture
import android.hardware.SensorManager
import android.os.SystemClock
import android.view.OrientationEventListener
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Handler
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import android.util.Range
import android.util.Size
import android.view.Surface
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.abs

/**
 * Webcam hecha por la propia app (fase 4, paso 1, 8-12-2026). Hasta ahora la imagen de la webcam la sacaba el
 * servidor de scrcpy que arranca el asistente por adb; para poder poner fondos (desenfoque, imagen, vídeo, Pirineo)
 * la cámara tiene que ser de la app. Aquí solo se manda la imagen tal cual, en el MISMO formato que scrcpy 5.0.1,
 * para que el portátil solo tenga que cambiar de enchufe:
 *
 *   portátil (adb forward tcp:N localabstract:note10mando_webcam) → este servicio
 *   ← 0x00                                   (ya escucha)
 *   → «lente=back ancho=1920 alto=1080 fps=30 kbps=12000\n»   (lista cerrada de claves; lo demás se ignora)
 *   ← nombre (64 bytes) · codec u32 (h264) · sesión (u32 0x80000000, ancho, alto)
 *   ← por paquete: u64 (pts | config 1<<62 | clave 1<<61) · u32 tamaño · datos H.264
 *
 * Solo atiende al adb (uid 2000 del shell, o root): cualquier app del móvil puede llamar a un enchufe «abstracto»,
 * así que se mira quién llama antes de mandar nada. Un cliente a la vez.
 *
 * Servicio en primer plano de tipo cámara: Android 12 solo deja usar la cámara en segundo plano si el servicio se
 * arrancó con la app a la vista; por eso se arranca en MainActivity.onStart y NO se para en onStop. Si el sistema lo
 * mata, no se rearranca solo (START_NOT_STICKY): un servicio rearrancado por el sistema ya no tendría la cámara.
 */
object WebcamApp {
    const val ENCHUFE = "note10mando_webcam"
    private const val TAG = "WebcamApp"

    /** Hay un PC recibiendo la imagen ahora: la vista previa no abre la cámara. */
    @Volatile var emitiendo = false; internal set
    /** Para la notificación: «W×H a F fps» mientras emite. */
    @Volatile var detalle = ""; internal set

    fun empezar(ctx: Context) {
        if (!VistaPrevia.permiso(ctx)) return
        try {
            ctx.startForegroundService(Intent(ctx, WebcamService::class.java))
        } catch (e: Exception) {
            Log.w(TAG, "no pude arrancar el servicio: ${e.message}")
        }
    }

    /**
     * Lo que pide el portátil, de una lista cerrada y con topes. [giro]: -1 = automático (lo decide el móvil con su
     * sensor) o los grados que se gira la imagen del sensor, como en el asistente (0 o 180 a mano). [patron]: en vez
     * de la cámara, mitad negra y mitad blanca (para medir el rango de color). [fondo] (0.9.4): «ninguno»,
     * «desenfocar», «plano» (0.9.6: un color liso detrás, para ver el borde) o «mascara» (prueba: la máscara de la
     * persona en gris). Para afinar el fondo sin reinstalar (0.9.5), en tantos por ciento: [desde]-[hasta], la
     * transición de la máscara; [suave], el peso de la máscara nueva frente a la anterior (100 = sin suavizar);
     * [afinar], el filtro guiado (0.9.6) que rehace el borde con los colores de la imagen; [radio] (píxeles de la
     * imagen reducida, par, 2-16) y [eps] (en diezmilésimas, 1-1000) lo ajustan; [recortes], el tope de recortes
     * por segundo; [medir], los tiempos de la GPU en el registro.
     * 0.9.7, fondo «habitacion» (la sala 3D): [camara] «sigue», «fija» o «barrido» (se mueve sola, para medir sin
     * nadie delante); [escena], la resolución de la sala en % de la salida (50-100); [soloSala] (sala=sola), sin
     * persona (no sale nada de la cámara). [captura]: tamaño de la grabación en % de la salida (100-150; 0 = el de
     * siempre, salvo con la sala, que graba al 150 % para acercarse sin perder detalle); para comparar en igualdad,
     * el fondo liso puede grabar igual que la sala.
     * 9-12, efectos de estudio: fondo «reflex» (desenfoque en disco con las luces como círculos, sin que la persona
     * tiña el fondo); [encuadre] (encuadre=1: la imagen sigue a la persona con zoom; graba al 150 % si no se pide
     * otra cosa); [luz] (luz=0-100: luz de relleno en la cara); [ruido] (ruido=1: menos ruido, en la cámara y entre
     * cuadros); [cara] (cara=1: la cámara mide la luz y el color en la cara); [prueba] (prueba=1: persona de mentira
     * y un punto de luz, para probar sin nadie delante).
     */
    data class Opciones(val lente: String, val ancho: Int, val alto: Int, val fps: Int, val kbps: Int,
                        val giro: Int = -1, val espejo: Boolean = false, val patron: Boolean = false,
                        val fondo: String = "ninguno", val desde: Int = 30, val hasta: Int = 70, val suave: Int = 70,
                        val afinar: Boolean = true, val recortes: Int = 20, val radio: Int = 4, val eps: Int = 10,
                        val medir: Boolean = false, val camara: String = "sigue", val escena: Int = 100,
                        val soloSala: Boolean = false, val captura: Int = 0,
                        val encuadre: Boolean = false, val luz: Int = 0, val ruido: Boolean = false,
                        val cara: Boolean = false, val prueba: Boolean = false) {
        /** Hace falta el recorte de la persona (un fondo, el encuadre o la luz). */
        val conMascara get() = !patron && (fondo != "ninguno" || encuadre || luz > 0)
        companion object {
            fun de(linea: String): Opciones {
                val m = HashMap<String, String>()
                for (p in linea.trim().split(' ')) {
                    val i = p.indexOf('=')
                    if (i > 0) m[p.substring(0, i)] = p.substring(i + 1)
                }
                fun n(k: String, def: Int, min: Int, max: Int) = (m[k]?.toIntOrNull() ?: def).coerceIn(min, max)
                val desde = n("desde", 30, 0, 95)
                return Opciones(
                    lente = if (m["lente"] == "front") "front" else "back",
                    ancho = n("ancho", 1920, 320, 3840),
                    alto = n("alto", 1080, 240, 2160),
                    fps = n("fps", 30, 5, 60),
                    kbps = n("kbps", 12_000, 500, 50_000),
                    giro = m["giro"]?.toIntOrNull()?.takeIf { it in setOf(0, 90, 180, 270) } ?: -1,
                    espejo = m["espejo"] == "1",
                    patron = m["patron"] == "1",
                    fondo = m["fondo"]?.takeIf { it == "desenfocar" || it == "reflex" || it == "mascara" || it == "plano" || it == "habitacion" } ?: "ninguno",
                    desde = desde,
                    hasta = n("hasta", 70, desde + 5, 100),
                    suave = n("suave", 70, 10, 100),
                    afinar = m["afinar"] != "0",
                    recortes = n("recortes", 20, 5, 30),
                    radio = n("radio", 4, 2, 16) / 2 * 2,
                    eps = n("eps", 10, 1, 1000),
                    medir = m["medir"] == "1",
                    camara = m["camara"]?.takeIf { it == "sigue" || it == "fija" || it == "barrido" } ?: "sigue",
                    escena = n("escena", 100, 50, 100),
                    soloSala = m["sala"] == "sola",
                    captura = m["captura"]?.toIntOrNull()?.coerceIn(100, 150) ?: 0,
                    encuadre = m["encuadre"] == "1",
                    luz = n("luz", 0, 0, 100),
                    ruido = m["ruido"] == "1",
                    cara = m["cara"] == "1",
                    prueba = m["prueba"] == "1",
                )
            }
        }
    }
}

class WebcamService : Service() {
    companion object {
        private const val TAG = "WebcamApp"
        private const val AVISO = 2
        private const val CANAL = "webcam"
        private const val CONFIG = 1L shl 62
        private const val CLAVE = 1L shl 61
        private const val H264 = 0x68323634
    }

    @Volatile private var parar = false
    private var servidor: LocalServerSocket? = null
    private var hilo: Thread? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CANAL, "Webcam del PC", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            startForeground(AVISO, aviso(), ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA)
        } catch (e: Exception) {
            // sin permiso de cámara o arrancado en segundo plano: no hay webcam de la app
            Log.w(TAG, "startForeground: ${e.message}")
            stopSelf()
            return START_NOT_STICKY
        }
        if (hilo == null) {
            parar = false
            hilo = Thread({ escuchar() }, "webcam-enchufe").apply { start() }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        parar = true
        servidor?.let { s ->
            // accept() no se despierta al cerrar el enchufe: una llamada propia lo suelta (y se rechaza por el uid)
            runCatching { LocalSocket().use { it.connect(LocalSocketAddress(WebcamApp.ENCHUFE)) } }
            runCatching { s.close() }
        }
        super.onDestroy()
    }

    private fun aviso(): Notification = Notification.Builder(this, CANAL)
        .setContentTitle(if (WebcamApp.emitiendo) "Webcam del PC en uso" else "Webcam del PC preparada")
        .apply { if (WebcamApp.emitiendo && WebcamApp.detalle.isNotEmpty()) setContentText(WebcamApp.detalle) }
        .setSmallIcon(android.R.drawable.presence_video_online)
        .setOngoing(true)
        .build()

    private fun refrescarAviso() {
        runCatching { getSystemService(NotificationManager::class.java).notify(AVISO, aviso()) }
    }

    private fun escuchar() {
        val s = try { LocalServerSocket(WebcamApp.ENCHUFE) } catch (e: IOException) {
            Log.w(TAG, "no pude abrir el enchufe: ${e.message}"); hilo = null; return
        }
        servidor = s
        while (!parar) {
            val c = try { s.accept() } catch (e: IOException) { if (parar) break else continue }
            val uid = runCatching { c.peerCredentials.uid }.getOrDefault(-1)
            if (parar || (uid != 2000 && uid != 0)) {
                if (!parar) Log.w(TAG, "llamada rechazada (uid $uid)")
                runCatching { c.close() }
                continue
            }
            try { atender(c) } catch (e: Exception) { Log.w(TAG, "cliente: ${e.message}") } finally { runCatching { c.close() } }
        }
        runCatching { s.close() }
        servidor = null
        hilo = null
    }

    private fun leerLinea(ent: InputStream): String {
        val b = StringBuilder()
        while (b.length < 200) {
            val c = ent.read()
            if (c < 0 || c == '\n'.code) break
            b.append(c.toChar())
        }
        return b.toString()
    }

    private fun atender(c: LocalSocket) {
        c.soTimeout = 3000
        val sal = DataOutputStream(BufferedOutputStream(c.outputStream, 1 shl 18))
        sal.write(0); sal.flush()
        val op = WebcamApp.Opciones.de(leerLinea(c.inputStream))
        c.soTimeout = 0
        val despierto = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "note10mando:webcam").apply { acquire(6 * 60 * 60 * 1000L) }
        WebcamApp.emitiendo = true
        try {
            Emision(this, op, c, sal) { WebcamApp.detalle = it; refrescarAviso() }.correr()
        } finally {
            WebcamApp.emitiendo = false
            WebcamApp.detalle = ""
            if (despierto.isHeld) despierto.release()
            refrescarAviso()
            VistaPrevia.webcamAppLibre()
        }
    }

    /** Una conexión del portátil: cámara → codificador H.264 → enchufe, hasta que una de las tres partes se corte. */
    private class Emision(
        val ctx: Context, val op: WebcamApp.Opciones, val c: LocalSocket, val sal: DataOutputStream,
        val enMarcha: (String) -> Unit,
    ) {
        @Volatile private var fallo: String? = null
        private var dispositivo: CameraDevice? = null
        private var sesion: CameraCaptureSession? = null

        fun correr() {
            val man = ctx.getSystemService(CameraManager::class.java)
            val frontal = op.lente == "front"
            val id = Camaras.id(man, if (frontal) "front" else "back")   // 1.0.7: cualquier móvil, no solo el Note
            if (id == null || id !in man.cameraIdList) { Log.w(TAG, "no hay cámara ${op.lente}"); return }
            val car = man.getCameraCharacteristics(id)
            val sensor = car.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: if (frontal) 270 else 90
            val fps = car.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.let { r ->
                r.firstOrNull { it.lower == op.fps && it.upper == op.fps }
                    ?: r.filter { it.upper == op.fps }.maxByOrNull { it.lower }
                    ?: r.filter { it.upper <= op.fps }.maxByOrNull { it.upper * 100 + it.lower }
            }
            val fpsReal = fps?.upper ?: 30
            // El giro sobre la imagen «derecha en vertical» de la textura: el del asistente (sobre la del sensor)
            // menos el montaje del sensor; en automático, la postura del móvil (con signo según la lente).
            val postura = if (op.giro < 0) Postura(ctx, frontal) else null
            val giro = postura?.giroAhora() ?: ((op.giro - sensor + 720) % 360)
            // Tamaño de la cámara: que la imagen, ya girada, cubra la pedida. Apaisada (90/270): como la pedida; en
            // vertical (0/180) se recorta una franja del ancho de la imagen, así que hace falta grabar más grande.
            val vertical = giro == 0 || giro == 180
            // con la sala 3D, la cámara virtual encuadra acercándose: se graba 1,5 veces más grande (si la lente lo da)
            // para que al acercarse no pierda detalle
            val sala3d = op.fondo == "habitacion" && !op.patron
            // con el encuadre, igual: se graba más grande para acercarse sin perder detalle
            val captura = if (op.captura > 0) op.captura else if (sala3d || (op.encuadre && !op.patron)) 150 else 100
            val tamCam = elegirTam(car, op.ancho * captura / 100, op.alto * captura / 100, vertical)
            // cuánto puede acercarse: lo que sobra de resolución (como poco 1,25, aunque entonces amplíe algo)
            val zoomMax = minOf((if (vertical) tamCam.height else tamCam.width).toFloat() / op.ancho,
                (if (vertical) tamCam.width else tamCam.height).toFloat() / op.alto).coerceIn(1.25f, 1.5f)
            val formato = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, op.ancho, op.alto).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                setInteger(MediaFormat.KEY_BIT_RATE, op.kbps * 1000)
                setInteger(MediaFormat.KEY_FRAME_RATE, fpsReal)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 10)                 // como scrcpy
                setLong(MediaFormat.KEY_REPEAT_PREVIOUS_FRAME_AFTER, 100_000)    // µs, como scrcpy
                // lo que espera Windows en NV12 (BT.709, rango limitado): que el portátil no tenga que convertir
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
            val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
            var entrada: Surface? = null
            var lienzo: Lienzo? = null
            // el recorte de la persona solo con un fondo pedido (sin él ni se carga MediaPipe); empieza a cargar el
            // modelo ya, mientras se abre la cámara
            val conFondo = op.fondo != "ninguno" && !op.patron
            var seg: Segmentador? = null
            try {
                // con la persona de mentira no hace falta MediaPipe
                if (op.conMascara && !op.prueba) seg = Segmentador(ctx, op.suave / 100f)
                // Perfil High: el de por defecto de Android (Baseline) no lo decodifica la gráfica del portátil
                // (FFmpeg lo manda a la CPU), y High además comprime mejor. Si el codificador no lo acepta, sin él.
                val alto = MediaFormat(formato).apply {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileHigh)
                    setInteger(MediaFormat.KEY_LEVEL, MediaCodecInfo.CodecProfileLevel.AVCLevel42)
                }
                try { codec.configure(alto, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE) } catch (e: Exception) {
                    Log.w(TAG, "sin perfil High: ${e.message}")
                    codec.reset()
                    codec.configure(formato, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                }
                entrada = codec.createInputSurface()
                codec.start()
                lienzo = Lienzo(entrada, op.ancho, op.alto, frontal, if (conFondo) op.fondo else "ninguno", seg,
                    Lienzo.AjustesFondo(op.desde / 100f, op.hasta / 100f, op.afinar, op.recortes, op.radio,
                        op.eps / 10_000f, op.medir, op.camara, op.escena, zoomMax, op.soloSala),
                    Lienzo.Efectos(op.encuadre && !op.patron, if (op.patron) 0f else op.luz / 100f,
                        op.ruido && !op.patron, op.prueba && !op.patron)).apply {
                    this.giro = giro; espejo = op.espejo; patron = op.patron
                    preparar(tamCam)
                }
                postura?.empezar(lienzo)
                // cabecera de scrcpy: nombre, codec y la «sesión» con el tamaño
                val nombre = ByteArray(64)
                "Note 10+ (app)".toByteArray().copyInto(nombre)
                sal.write(nombre)
                sal.writeInt(H264)
                sal.writeInt(0x80000000.toInt()); sal.writeInt(op.ancho); sal.writeInt(op.alto)
                sal.flush()
                abrirCamara(man, id, car, lienzo.entrada, fps)
                enMarcha("${op.ancho}×${op.alto} a $fpsReal fps")
                Log.i(TAG, "emitiendo ${op.lente} cámara ${tamCam.width}x${tamCam.height} (captura al $captura %) → ${op.ancho}x${op.alto} $fps " +
                    "${op.kbps} kbps, giro $giro° (${if (postura != null) "automático" else "a mano"}), espejo ${op.espejo}" +
                    (if (op.patron) ", PATRÓN" else "") +
                    (if (op.encuadre || op.luz > 0 || op.ruido || op.cara || op.prueba)
                        ", efectos: encuadre ${op.encuadre}, luz ${op.luz}, ruido ${op.ruido}, cara ${op.cara}" +
                            (if (op.prueba) ", PRUEBA" else "") else "") +
                    if (conFondo) ", fondo ${op.fondo} (transición ${op.desde}-${op.hasta} %, suave ${op.suave} %, " +
                        "${if (op.afinar) "filtro guiado radio ${op.radio} eps ${op.eps}" else "sin afinar"}, " +
                        "hasta ${op.recortes} recortes/s" +
                        (if (sala3d) ", cámara virtual ${op.camara}, sala al ${op.escena} %%, zoom hasta %.2f".format(zoomMax) +
                            (if (op.soloSala) ", solo la sala" else "") else "") + ")" else "")
                vaciar(codec)
            } finally {
                postura?.disable()
                cerrarCamara()
                lienzo?.let { Log.i(TAG, "cuadros dibujados: ${it.cuadros}"); it.cerrar() }
                seg?.cerrar()   // después del lienzo: ya no le llegan imágenes
                runCatching { codec.stop() }
                runCatching { codec.release() }
                entrada?.release()
                Log.i(TAG, "fin de la emisión: ${fallo ?: "el portátil cerró"}")
            }
        }

        /**
         * Postura del móvil con su propio sensor (funciona con la pantalla apagada, a diferencia de la que leía el
         * asistente por adb). Como el asistente: la nueva postura tiene que mantenerse 0,8 s, y entre dos posturas
         * (o boca arriba sobre la mesa) se queda la última.
         */
        private class Postura(ctx: Context, val frontal: Boolean) : OrientationEventListener(ctx, SensorManager.SENSOR_DELAY_NORMAL) {
            @Volatile private var actual = -1
            private var candidata = -1
            private var desde = 0L
            @Volatile private var lienzo: Lienzo? = null
            private val primera = CountDownLatch(1)

            /** Espera la primera lectura (como mucho 0,6 s) y devuelve el giro que toca; si no llega, la de antes. */
            fun giroAhora(): Int {
                val t0 = SystemClock.elapsedRealtime()
                val puede = canDetectOrientation()
                if (puede) enable()
                val llego = primera.await(600, TimeUnit.MILLISECONDS)
                if (actual < 0) actual = ultima
                Log.i(TAG, if (llego) "postura del sensor: $actual° (en ${SystemClock.elapsedRealtime() - t0} ms)"
                           else "sin lectura del sensor en 600 ms${if (puede) "" else " (no hay sensor)"}: uso la última, $actual°")
                return giroDe(actual)
            }
            fun empezar(l: Lienzo) { lienzo = l }
            private fun giroDe(d: Int) = if (frontal) (360 - d) % 360 else d

            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                val q = ((o + 45) / 90 % 4) * 90
                if (abs(((o - q + 540) % 360) - 180) > 30) return   // entre dos posturas
                val ahora = SystemClock.elapsedRealtime()
                if (actual < 0) { actual = q; ultima = q; primera.countDown(); return }
                if (q == actual) { candidata = -1; return }
                if (q != candidata) { candidata = q; desde = ahora; return }
                if (ahora - desde >= 800) {
                    actual = q; ultima = q; candidata = -1
                    val g = giroDe(q)
                    lienzo?.giro = g
                    Log.i(TAG, "el móvil cambió de postura ($q°): giro la imagen $g°")
                }
            }

            companion object { @Volatile var ultima = 90 }
        }

        /** Saca del codificador cada paquete y lo manda; acaba si el portátil cierra o la cámara falla. */
        private fun vaciar(codec: MediaCodec) {
            val info = MediaCodec.BufferInfo()
            var pts0 = -1L
            var bytes = ByteArray(1 shl 20)
            var sinNada = 0L
            while (fallo == null) {
                val i = codec.dequeueOutputBuffer(info, 100_000)
                if (i < 0) {
                    sinNada += 100
                    if (sinNada > 8000) { fallo = "8 s sin imagen de la cámara"; return }
                    continue
                }
                sinNada = 0
                val buf = codec.getOutputBuffer(i)
                try {
                    if (buf != null && info.size > 0) {
                        val config = info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0
                        val banderas = if (config) CONFIG else {
                            if (pts0 < 0) pts0 = info.presentationTimeUs
                            (info.presentationTimeUs - pts0) or
                                (if (info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0) CLAVE else 0L)
                        }
                        if (bytes.size < info.size) bytes = ByteArray(info.size * 2)
                        buf.position(info.offset); buf.get(bytes, 0, info.size)
                        sal.writeLong(banderas); sal.writeInt(info.size); sal.write(bytes, 0, info.size)
                        sal.flush()
                    }
                } catch (e: IOException) {
                    return   // el portátil cerró
                } finally {
                    codec.releaseOutputBuffer(i, false)
                }
                if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
            }
        }

        /** En el hilo de la cámara de la vista previa: primero la cierra ella (si la tenía) y luego se abre aquí. */
        private fun abrirCamara(man: CameraManager, id: String, car: CameraCharacteristics, destino: Surface, fps: Range<Int>?) {
            val listo = CountDownLatch(1)
            // 9-12: «cara» = que la cámara mida la luz y el color en la cara (modo de escena «prioridad a la cara», con
            // su propio detector de caras); «ruido» = la reducción de ruido de más calidad de la cámara. Solo si la
            // lente los tiene (las dos del Note, sí).
            val escenas = car.get(CameraCharacteristics.CONTROL_AVAILABLE_SCENE_MODES)?.toSet() ?: emptySet()
            val caras = car.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_FACE_DETECT_MODES)?.toSet() ?: emptySet()
            val nrs = car.get(CameraCharacteristics.NOISE_REDUCTION_AVAILABLE_NOISE_REDUCTION_MODES)?.toSet() ?: emptySet()
            val conCara = op.cara && CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY in escenas &&
                CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE in caras
            val nrBuena = op.ruido && CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY in nrs
            if (op.cara && !conCara) Log.w(TAG, "esta lente no tiene prioridad a la cara")
            fun intentar(h: Handler, ej: Executor, quedan: Int) {
                try {
                    man.openCamera(id, ej, object : CameraDevice.StateCallback() {
                        override fun onOpened(d: CameraDevice) {
                            dispositivo = d
                            try {
                                val pedido = d.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
                                    addTarget(destino)
                                    if (fps != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
                                    if (conCara) {
                                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_USE_SCENE_MODE)
                                        set(CaptureRequest.CONTROL_SCENE_MODE, CaptureRequest.CONTROL_SCENE_MODE_FACE_PRIORITY)
                                        set(CaptureRequest.STATISTICS_FACE_DETECT_MODE, CaptureRequest.STATISTICS_FACE_DETECT_MODE_SIMPLE)
                                    }
                                    if (nrBuena) set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY)
                                }.build()
                                val vigia = if (conCara || nrBuena) Medidas(conCara) else null
                                d.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR,
                                    listOf(OutputConfiguration(destino)), ej, object : CameraCaptureSession.StateCallback() {
                                        override fun onConfigured(s: CameraCaptureSession) {
                                            sesion = s
                                            try { s.setRepeatingRequest(pedido, vigia, h) } catch (e: Exception) { romper("pedido: ${e.message}") }
                                            listo.countDown()
                                        }
                                        override fun onConfigureFailed(s: CameraCaptureSession) { romper("no se pudo configurar"); listo.countDown() }
                                    }))
                            } catch (e: Exception) { romper("sesión: ${e.message}"); listo.countDown() }
                        }
                        override fun onDisconnected(d: CameraDevice) {
                            runCatching { d.close() }   // también si llega antes de onOpened
                            romper("otro se llevó la cámara"); listo.countDown()
                        }
                        override fun onError(d: CameraDevice, error: Int) {
                            runCatching { d.close() }
                            if (dispositivo == null && quedan > 0 && error == ERROR_CAMERA_IN_USE) {
                                h.postDelayed({ intentar(h, ej, quedan - 1) }, 400)   // la vista previa aún la soltaba
                            } else { romper("error de cámara $error"); listo.countDown() }
                        }
                    })
                } catch (e: Exception) { romper("openCamera: ${e.message}"); listo.countDown() }
            }
            VistaPrevia.ceder { h, ej -> intentar(h, ej, 3) }
            if (!listo.await(8, TimeUnit.SECONDS) && fallo == null) romper("la cámara no se abrió en 8 s")
        }

        /**
         * Lo que dice la cámara de cada cuadro, para el registro cada 5 s: cuántos cuadros ven una cara (con
         * «cara»), y la exposición, la sensibilidad y los cuadros por segundo reales (para ver que la prioridad a la
         * cara y la reducción de ruido no bajan el ritmo).
         */
        private class Medidas(val conCara: Boolean) : CameraCaptureSession.CaptureCallback() {
            private var desde = 0L; private var n = 0; private var conCaraN = 0
            private var sumaExp = 0L; private var sumaIso = 0L
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest,
                                            res: android.hardware.camera2.TotalCaptureResult) {
                val ahora = SystemClock.elapsedRealtime()
                if (desde == 0L) desde = ahora
                n++
                if (conCara && (res.get(android.hardware.camera2.CaptureResult.STATISTICS_FACES)?.isNotEmpty() == true)) conCaraN++
                sumaExp += res.get(android.hardware.camera2.CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
                sumaIso += res.get(android.hardware.camera2.CaptureResult.SENSOR_SENSITIVITY) ?: 0
                if (ahora - desde >= 5000) {
                    Log.i(TAG, "cámara: %.1f cuadros/s, exposición %.1f ms, ISO %d%s".format(
                        n * 1000f / (ahora - desde), sumaExp / 1e6 / n, sumaIso / n,
                        if (conCara) ", con cara en $conCaraN de $n" else ""))
                    desde = ahora; n = 0; conCaraN = 0; sumaExp = 0; sumaIso = 0
                }
            }
        }

        /** La cámara falló: se apunta y se cierra el enchufe para que el portátil lo sepa enseguida. */
        private fun romper(por: String) {
            if (fallo == null) fallo = por
            Log.w(TAG, por)
            runCatching { c.shutdownOutput() }
        }

        private fun cerrarCamara() {
            val hecho = CountDownLatch(1)
            VistaPrevia.enSuHilo {
                runCatching { sesion?.close() }
                runCatching { dispositivo?.close() }
                sesion = null; dispositivo = null
                hecho.countDown()
            }
            hecho.await(3, TimeUnit.SECONDS)
        }

        /**
         * Tamaño de la cámara (para la textura): 16:9, lo más pequeño que cubra la imagen pedida ya girada. Apaisado:
         * al menos ancho x alto. En vertical, la franja que se usa mide lo que el alto de la cámara: al menos el
         * ancho pedido (para 1080p, grabar en 4K). Tope 3840x2160 (lo más que dan las lentes del Note a 30 fps).
         */
        private fun elegirTam(car: CameraCharacteristics, ancho: Int, alto: Int, vertical: Boolean): Size {
            val tams = car.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)
                ?.filter { it.width <= 3840 && it.height <= 2160 }
            if (tams.isNullOrEmpty()) return Size(1920, 1080)
            val de169 = tams.filter { abs(it.width.toFloat() / it.height - 16f / 9f) < 0.02f }.ifEmpty { tams }
            val sirven = de169.filter { if (vertical) it.height >= ancho else it.width >= ancho && it.height >= alto }
            return sirven.minByOrNull { it.width * it.height } ?: de169.maxBy { it.width * it.height }
        }
    }
}
