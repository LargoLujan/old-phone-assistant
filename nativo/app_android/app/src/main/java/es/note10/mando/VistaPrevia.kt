package es.note10.mando

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Matrix
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import org.json.JSONObject
import java.util.Collections
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.max

/**
 * Vista previa de la cámara del móvil (0.5.0, el usuario 8-12): dentro de la lente de la tarjeta Cámara y, más grande, en la
 * sección Cámara. La cámara del móvil la usa también la webcam del PC (el servidor de scrcpy que arranca el asistente),
 * y aquí manda SIEMPRE la webcam:
 *  - solo se abre con el portátil conectado, la webcam «lista» o «apagada» y TODAS las cámaras del móvil libres
 *    (AvailabilityCallback: el asistente mantiene la cámara abierta hasta 8 s después de usarla, aunque diga «lista»).
 *    Lo que no se sabe cuenta como «no»;
 *  - se cierra en cuanto llega «arrancando», «en_uso» o «error», en el hilo del enlace, sin esperar a la pantalla: el
 *    asistente tarda ~2 s desde que una app del PC pide la cámara hasta abrir la del móvil, y con la vista previa en
 *    pantalla el puente le pregunta cada 300 ms («vista si»);
 *  - si otro cliente la echa o hay un error, no se reabre sola hasta un cambio de estado de la webcam;
 *  - apagada mientras transcribe (la transcripción va justa de tiempo) y con la app en segundo plano;
 *  - si se pide cerrar mientras se está abriendo, se cierra en cuanto se abre (onOpened).
 * Android enseña el punto verde de cámara mientras está abierta.
 */
object VistaPrevia {
    private const val TAG = "VistaPrevia"
    private val hilo = HandlerThread("camara").apply { start() }
    private val manejador = Handler(hilo.looper)
    private val principal = Handler(Looper.getMainLooper())
    private val enHilo = Executor { manejador.post(it) }

    /** La vista previa está mandando imagen (la pantalla enseña la textura en vez del dibujo). */
    val abierta = mutableStateOf(false)
    /** La superficie que está recibiendo imagen ahora (cada vista enseña la suya solo si es ella). */
    val enCurso = mutableStateOf<SurfaceTexture?>(null)
    /** Tamaño del búfer abierto (para encajar la imagen en su vista). */
    val tamano = mutableStateOf(Size(640, 480))
    /** Sube cuando vale la pena volver a intentar abrir (cámaras libres, webcam libre...). */
    val oportunidad = mutableIntStateOf(0)
    /** En el menú se duerme tras 2 min sin tocar la pantalla (para no tener la cámara encendida horas en el soporte). */
    val dormida = mutableStateOf(false)
    @Volatile private var ultimoToque = SystemClock.elapsedRealtime()
    const val DORMIR_TRAS_MS = 120_000L

    private val ocupadas = Collections.synchronizedSet(HashSet<String>())
    @Volatile var webcam = ""; private set     // último estado de la webcam que mandó el puente («» = no se sabe)
    @Volatile private var vetada = false
    @Volatile var motivo = ""; private set     // por qué se cerró la última vez (para la sección)

    // solo en el hilo «camara»
    private var manager: CameraManager? = null
    private var dispositivo: CameraDevice? = null
    private var superficieAbierta: SurfaceTexture? = null
    private var idAbierto = ""
    private var abriendo = false
    private var cerrarAlAbrir = false
    private var vigilando = false
    @Volatile private var anfitriones = 0          // vistas en pantalla (se cambia en el hilo principal)
    @Volatile private var ultimoAnfitrion = 0      // la vista más nueva: solo ella abre (al pasar del menú a la sección conviven)
    private var siguienteAnfitrion = 0

    private val disponibilidad = object : CameraManager.AvailabilityCallback() {
        override fun onCameraAvailable(id: String) { ocupadas.remove(id); avisar() }
        override fun onCameraUnavailable(id: String) { ocupadas.add(id); avisar() }
    }

    private fun avisar() = principal.post { oportunidad.intValue++ }

    fun permiso(ctx: Context) = ctx.checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    /** Al verse la app (MainActivity.onStart) / al irse (onStop). */
    fun vigilar(ctx: Context) {
        val app = ctx.applicationContext
        manejador.post {
            if (vigilando) return@post
            manager = app.getSystemService(CameraManager::class.java)
            ocupadas.clear()
            manager?.registerAvailabilityCallback(disponibilidad, manejador)   // al registrarse, avisa del estado de todas
            vigilando = true
        }
    }
    fun dejarDeVigilar() {
        cerrar("la app pasó a segundo plano")
        manejador.post { if (vigilando) { manager?.unregisterAvailabilityCallback(disponibilidad); vigilando = false } }
    }

    /** Cada toque en el menú la despierta. */
    fun toque() {
        ultimoToque = SystemClock.elapsedRealtime()
        if (dormida.value) dormida.value = false
    }
    fun mirarSueno() { if (!dormida.value && SystemClock.elapsedRealtime() - ultimoToque > DORMIR_TRAS_MS) dormida.value = true }

    /** Del hilo del enlace, con cada estado de la cámara que manda el puente. */
    fun estadoWebcam(d: JSONObject?) {
        val e = d?.optJSONObject("webcam")?.optString("estado") ?: ""
        val antes = webcam
        webcam = e
        if (e != "lista" && e != "apagada") cerrar(if (e.isEmpty()) "sin asistente" else "webcam: $e")
        else if (e != antes) { vetada = false; avisar() }
    }

    /** Se cayó el enlace: no se sabe qué hace la webcam, así que se cierra. */
    fun sinPortatil() { webcam = ""; cerrar("sin portátil") }

    /**
     * Una vista entra en la pantalla (devuelve su número) o sale (con su número). El puente pregunta más a menudo
     * mientras haya alguna. Durante la transición del menú a la sección conviven dos: abre solo la más nueva, para
     * que no se quiten la cámara la una a la otra.
     */
    fun entra(): Int {
        anfitriones++
        if (anfitriones == 1) Enlace.enviar("vista si")
        ultimoAnfitrion = ++siguienteAnfitrion
        avisar()
        return ultimoAnfitrion
    }
    fun sale(n: Int) {
        anfitriones--
        if (anfitriones == 0) Enlace.enviar("vista no")
        if (ultimoAnfitrion == n) { ultimoAnfitrion = 0; avisar() }   // la que quede (si queda) puede abrir
    }
    fun hayAnfitriones() = anfitriones > 0

    private fun libreParaSeguir() = (webcam == "lista" || webcam == "apagada") && !vetada && !TranscripcionService.activa &&
        !WebcamApp.emitiendo && MainActivity.visible && Enlace.estado.value == Enlace.Estado.CONECTADO

    /**
     * La webcam de la app (WebcamApp) se lleva la cámara: en este mismo hilo se cierra antes la vista previa (si la
     * tenía) y después se llama a [luego] con el hilo de la cámara, para que no se la quiten la una a la otra.
     * WebcamApp.emitiendo ya está a true: si la vista previa se estaba abriendo, se cierra al abrirse.
     */
    fun ceder(luego: (Handler, Executor) -> Unit) {
        manejador.post {
            val teniaLa = dispositivo != null || abriendo
            cerrarYa("webcam de la app")
            if (teniaLa) manejador.postDelayed({ luego(manejador, enHilo) }, 300) else luego(manejador, enHilo)
        }
    }
    fun enSuHilo(r: () -> Unit) { manejador.post(r) }
    /** La webcam de la app soltó la cámara: la vista previa puede volver a intentarlo. */
    fun webcamAppLibre() = avisar()

    /** ¿Se puede abrir ahora? (además, todas las cámaras libres). */
    fun puede(ctx: Context) = permiso(ctx) && libreParaSeguir() && ocupadas.isEmpty()

    fun idDe(lente: String): String? = Camaras.id(manager, lente)   // 1.0.7: por lo que es cada cámara, no por su número

    /** Abre la cámara de [lente] («back», «wide» o «front») en [superficie]. Si ya está abierta en otra, cambia. */
    fun abrir(ctx: Context, superficie: SurfaceTexture, lente: String, grande: Boolean, anfitrion: Int) {
        manejador.post {
            if (ultimoAnfitrion != 0 && ultimoAnfitrion != anfitrion) return@post
            val m = manager ?: return@post
            val id = idDe(lente) ?: run { motivo = "lente"; return@post }
            if (abriendo) return@post
            if (dispositivo != null) {
                if (superficieAbierta === superficie && idAbierto == id) return@post
                cerrarYa("cambio de vista")   // otra vista u otra lente: se cierra y se vuelve a abrir cuando quede libre
                return@post
            }
            if (!puede(ctx)) return@post
            val car = runCatching { m.getCameraCharacteristics(id) }.getOrNull() ?: return@post
            val tam = elegirTam(car, if (grande) Size(1280, 720) else Size(640, 480))
            val fps = car.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.let { r ->
                val tope = if (grande) 30 else 15
                r.filter { it.upper == tope }.maxByOrNull { it.lower } ?: r.filter { it.upper >= tope }.minByOrNull { it.upper }
            }
            abriendo = true; cerrarAlAbrir = false
            try {
                m.openCamera(id, enHilo, object : CameraDevice.StateCallback() {
                    override fun onOpened(c: CameraDevice) {
                        abriendo = false
                        if (cerrarAlAbrir || !libreParaSeguir()) { c.close(); avisar(); return }   // se pidió cerrar mientras se abría
                        dispositivo = c; superficieAbierta = superficie; idAbierto = id
                        sesion(c, superficie, tam, fps)
                    }
                    override fun onDisconnected(c: CameraDevice) { abriendo = false; vetada = true; soltar(c, "otro se llevó la cámara") }
                    override fun onError(c: CameraDevice, error: Int) { abriendo = false; vetada = true; soltar(c, "error $error") }
                })
            } catch (e: Exception) {
                abriendo = false; vetada = true; motivo = "no se pudo abrir"
                Log.w(TAG, "openCamera: ${e.message}")
            }
        }
    }

    private fun sesion(c: CameraDevice, superficie: SurfaceTexture, tam: Size, fps: android.util.Range<Int>?) {
        try {
            superficie.setDefaultBufferSize(tam.width, tam.height)
            val s = Surface(superficie)
            val pedido = c.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(s)
                if (fps != null) set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fps)
            }.build()
            c.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, listOf(OutputConfiguration(s)), enHilo,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(ses: CameraCaptureSession) {
                        if (dispositivo !== c) { ses.close(); return }
                        try {
                            ses.setRepeatingRequest(pedido, null, manejador)
                            motivo = ""
                            principal.post { tamano.value = tam; enCurso.value = superficie; abierta.value = true }
                        } catch (e: Exception) { vetada = true; cerrarYa("sesión: ${e.message}") }
                    }
                    override fun onConfigureFailed(ses: CameraCaptureSession) { vetada = true; cerrarYa("no se pudo configurar") }
                }))
        } catch (e: Exception) { vetada = true; cerrarYa("sesión: ${e.message}") }
    }

    private fun soltar(c: CameraDevice, por: String) {
        Log.i(TAG, "cerrada: $por")
        runCatching { c.close() }
        if (dispositivo === c) { dispositivo = null; superficieAbierta = null; idAbierto = "" }
        motivo = por
        principal.post { abierta.value = false; enCurso.value = null }
    }

    /** Alguna cámara del móvil la tiene otro (o nosotros mismos, un instante después de cerrar). */
    fun ocupada() = ocupadas.isNotEmpty()

    /** Desde cualquier hilo. */
    fun cerrar(por: String) { manejador.post { cerrarYa(por) } }

    /**
     * La vista de [superficie] sale de la pantalla: si la cámara está abierta en ella, se cierra, y después se suelta la
     * superficie (no antes, para que la cámara no escriba en una superficie ya liberada).
     */
    fun cerrarSi(superficie: SurfaceTexture, por: String) {
        manejador.post {
            if (abriendo) cerrarAlAbrir = true
            if (dispositivo != null && superficieAbierta === superficie) cerrarYa(por)
            superficie.release()
        }
    }

    private fun cerrarYa(por: String) {
        if (abriendo) cerrarAlAbrir = true
        val d = dispositivo ?: return
        soltar(d, por)
        avisar()
    }

    private fun elegirTam(car: CameraCharacteristics, quiero: Size): Size {
        val tams = car.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)?.getOutputSizes(SurfaceTexture::class.java)
        if (tams.isNullOrEmpty()) return quiero
        val ar = quiero.width.toFloat() / quiero.height
        return tams.filter { abs(it.width.toFloat() / it.height - ar) < 0.02f && it.width >= quiero.width }.minByOrNull { it.width * it.height }
            ?: tams.filter { it.width >= quiero.width }.minByOrNull { it.width * it.height }
            ?: tams.maxBy { it.width * it.height }
    }

    /**
     * Encaja la imagen en la vista recortando lo que sobre (como «center crop»), derecha en las dos posturas, y en espejo
     * si la webcam lo está. El SurfaceTexture ya trae girada la imagen para la postura natural del móvil (vertical).
     */
    fun encajar(tv: TextureView, buf: Size, rotacion: Int, espejo: Boolean) {
        val vw = tv.width.toFloat(); val vh = tv.height.toFloat()
        if (vw <= 0 || vh <= 0) return
        val cx = vw / 2; val cy = vh / 2
        val m = Matrix()
        if (rotacion == Surface.ROTATION_90 || rotacion == Surface.ROTATION_270) {
            val vista = RectF(0f, 0f, vw, vh)
            val bufer = RectF(0f, 0f, buf.height.toFloat(), buf.width.toFloat()).apply { offset(cx - centerX(), cy - centerY()) }
            m.setRectToRect(vista, bufer, Matrix.ScaleToFit.FILL)
            val k = max(vh / buf.height, vw / buf.width)
            m.postScale(k, k, cx, cy)
            m.postRotate(90f * (rotacion - 2), cx, cy)
        } else {
            // en vertical la imagen llega derecha (búfer apaisado girado: ancho = buf.height) pero estirada a la vista
            val arImagen = buf.height.toFloat() / buf.width
            val arVista = vw / vh
            if (arImagen > arVista) m.setScale(arImagen / arVista, 1f, cx, cy) else m.setScale(1f, arVista / arImagen, cx, cy)
            if (rotacion == Surface.ROTATION_180) m.postRotate(180f, cx, cy)
        }
        if (espejo) m.postScale(-1f, 1f, cx, cy)
        tv.setTransform(m)
        tv.tag = firma(tv, buf, rotacion, espejo)
    }

    /** Lo que dio el último encaje de una vista: si algo cambia sin que se repinte, se nota en el fotograma siguiente. */
    fun firma(tv: TextureView, buf: Size, rotacion: Int, espejo: Boolean) = "${tv.width}x${tv.height} $buf $rotacion $espejo"
}

/**
 * La imagen de la cámara del móvil en una TextureView (sigue la inclinación, el recorte redondo y la transparencia de
 * la tarjeta, cosa que una SurfaceView no hace). Mientras no hay imagen es transparente: se ve lo que haya detrás.
 */
@Composable
fun VistaCamara(lente: String, espejo: Boolean, grande: Boolean, modifier: Modifier) {
    val ctx = LocalContext.current
    val oportunidad by VistaPrevia.oportunidad
    val tam by VistaPrevia.tamano
    val enCurso by VistaPrevia.enCurso
    val conectado = Enlace.estado.value == Enlace.Estado.CONECTADO
    LocalConfiguration.current   // al girar el móvil, se vuelve a encajar
    val rotacion = ctx.display?.rotation ?: Surface.ROTATION_0
    var textura by remember { mutableStateOf<SurfaceTexture?>(null) }
    val espejoAhora by rememberUpdatedState(espejo)
    var yo by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) { val n = VistaPrevia.entra(); yo = n; onDispose { VistaPrevia.sale(n) } }
    LaunchedEffect(textura, lente, oportunidad, conectado, yo) { if (yo != 0) textura?.let { VistaPrevia.abrir(ctx, it, lente, grande, yo) } }
    AndroidView(
        factory = { c ->
            TextureView(c).apply {
                isClickable = false
                surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                    override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                        textura = st
                        VistaPrevia.encajar(this@apply, VistaPrevia.tamano.value, c.display?.rotation ?: Surface.ROTATION_0, espejoAhora)
                    }
                    override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                        VistaPrevia.encajar(this@apply, VistaPrevia.tamano.value, c.display?.rotation ?: Surface.ROTATION_0, espejoAhora)
                    }
                    override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                        textura = null
                        VistaPrevia.cerrarSi(st, "la vista salió de la pantalla")   // la suelta después de cerrar la cámara
                        return false
                    }
                    override fun onSurfaceTextureUpdated(st: SurfaceTexture) {
                        // 0.8.3: con la app recién abierta, la imagen de la tarjeta salía girada 90°. La tarjeta pide 640x480,
                        // que es también el valor inicial de `tamano`: no cambiaba nada, no se repintaba y el encaje hecho
                        // cuando la vista aún no tenía tamaño se perdía. Si el encaje no corresponde a lo de ahora, se rehace.
                        val rot = c.display?.rotation ?: Surface.ROTATION_0
                        val buf = VistaPrevia.tamano.value
                        if (tag != VistaPrevia.firma(this@apply, buf, rot, espejoAhora)) VistaPrevia.encajar(this@apply, buf, rot, espejoAhora)
                    }
                }
            }
        },
        update = { tv -> VistaPrevia.encajar(tv, tam, rotacion, espejo) },
        modifier = modifier.alpha(if (enCurso != null && enCurso === textura) 1f else 0f),
    )
}
