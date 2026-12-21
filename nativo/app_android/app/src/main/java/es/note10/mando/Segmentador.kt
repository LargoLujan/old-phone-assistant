package es.note10.mando

import android.content.Context
import android.os.SystemClock
import android.util.Log
import com.google.mediapipe.framework.image.ByteBufferExtractor
import com.google.mediapipe.framework.image.ByteBufferImageBuilder
import com.google.mediapipe.framework.image.MPImage
import com.google.mediapipe.tasks.core.BaseOptions
import com.google.mediapipe.tasks.core.Delegate
import com.google.mediapipe.tasks.vision.core.RunningMode
import com.google.mediapipe.tasks.vision.imagesegmenter.ImageSegmenter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Recorte de la persona en el móvil (0.9.4, 8-12-2026): MediaPipe con el modelo «selfie» apaisado (256x144), en su
 * propio hilo para no frenar el dibujo. El hilo de la GPU ([Lienzo]) deja una imagen pequeña en [entrada] cuando
 * [tomar] le deja, y recoge la máscara con [conMascara]. Si el recorte va lento se salta cuadros (la máscara de antes
 * sigue valiendo); si no se pudo crear, no llega ninguna y el fondo se queda entero desenfocado (no sale la
 * habitación sin querer).
 *
 * Solo se crea con un fondo pedido: sin fondo no se carga ni la biblioteca.
 */
class Segmentador(ctx: Context, private val peso: Float = PESO) {
    companion object {
        private const val TAG = "Segmentador"
        const val ANCHO = 256
        const val ALTO = 144
        private const val MODELO = "selfie_segmenter_landscape.tflite"
        /** Peso de la máscara nueva en la media con la anterior: poco suavizado, que ya llega con un cuadro o dos de retraso. */
        private const val PESO = 0.7f
    }

    private val app = ctx.applicationContext
    private val hilo = Executors.newSingleThreadExecutor { r -> Thread(r, "webcam-recorte") }
    private var seg: ImageSegmenter? = null
    /** «preparando», «CPU» o «falló». */
    @Volatile var estado = "preparando"; private set

    /** RGBA de ANCHO x ALTO con la fila 0 arriba. Lo escribe el hilo de la GPU solo después de [tomar]. */
    val entrada: ByteBuffer = ByteBuffer.allocateDirect(ANCHO * ALTO * 4).order(ByteOrder.nativeOrder())
    private val ocupado = AtomicBoolean(true)   // hasta que el modelo esté cargado

    private val suave = FloatArray(ANCHO * ALTO)
    private val nuevaF = FloatArray(ANCHO * ALTO)
    private val bytes = ByteArray(ANCHO * ALTO)
    private var primera = true
    private val cerrojo = Any()
    private val mascara = ByteBuffer.allocateDirect(ANCHO * ALTO)   // 0-255, fila 0 arriba
    private var nueva = false

    // cuentas para el registro (cada 5 s)
    private var tramoDesde = SystemClock.elapsedRealtime()
    private var tramoN = 0; private var tramoMs = 0L; private var tramoMax = 0L; private var tramoInf = 0L
    private var total = 0L; private var errores = 0
    private var avisoTam = false

    init { hilo.execute { crear() } }

    /**
     * Solo con la CPU del móvil (XNNPACK). Con la GPU (Delegate.GPU) y máscaras de confianza, MediaPipe 0.10.35 se
     * crea bien pero al leer la primera máscara aborta en su código nativo («image_frame.cc:298 Invalid format:
     * UNKNOWN», probado el 8-12-2026 a las 13:33): tumba la app entera y no se puede capturar, así que no se ofrece.
     * La máscara de categorías con la GPU no se probó.
     */
    private fun crear() {
        val t0 = SystemClock.elapsedRealtime()
        val s = try { abrir(Delegate.CPU).also { estado = "CPU" } } catch (e: Throwable) {
            Log.w(TAG, "no se pudo crear el recorte: ${e.message}"); null
        }
        seg = s
        if (s == null) { estado = "falló"; return }
        Log.i(TAG, "recorte listo con $estado en ${SystemClock.elapsedRealtime() - t0} ms")
        tramoDesde = SystemClock.elapsedRealtime()
        ocupado.set(false)
    }

    private fun abrir(d: Delegate): ImageSegmenter {
        val base = BaseOptions.builder().setModelAssetPath(MODELO).setDelegate(d).build()
        val op = ImageSegmenter.ImageSegmenterOptions.builder()
            .setBaseOptions(base)
            .setRunningMode(RunningMode.IMAGE)
            .setOutputConfidenceMasks(true)
            .setOutputCategoryMask(false)
            .build()
        return ImageSegmenter.createFromOptions(app, op)
    }

    /** ¿Se puede llenar [entrada] ahora? Si devuelve true, hay que llamar después a [segmentar]. */
    fun tomar(): Boolean = ocupado.compareAndSet(false, true)

    /** Devuelve el turno sin recortar (si algo falló entre [tomar] y [segmentar]). */
    fun soltar() = ocupado.set(false)

    /** Manda a recortar lo que hay en [entrada] (después de un [tomar] que devolvió true). */
    fun segmentar() {
        try { hilo.execute { correr() } } catch (e: Exception) { ocupado.set(false) }
    }

    private fun correr() {
        val s = seg ?: return
        val t0 = SystemClock.elapsedRealtime()
        var img: MPImage? = null
        var mascaras: List<MPImage>? = null
        try {
            entrada.rewind()
            img = ByteBufferImageBuilder(entrada, ANCHO, ALTO, MPImage.IMAGE_FORMAT_RGBA).build()
            mascaras = s.segment(img).confidenceMasks().orElse(null)
            tramoInf += SystemClock.elapsedRealtime() - t0
            if (mascaras.isNullOrEmpty()) { errores++; return }
            if (total == 0L) describir(mascaras)
            // con dos máscaras, la 1 es la persona (la 0, el fondo); con una sola, esa es la persona
            val m = mascaras[if (mascaras.size >= 2) 1 else 0]
            if (m.width != ANCHO || m.height != ALTO) {
                if (!avisoTam) { Log.w(TAG, "máscara de ${m.width}x${m.height}, esperaba ${ANCHO}x$ALTO"); avisoTam = true }
                errores++; return
            }
            // de una vez a arrays (leer elemento a elemento de un ByteBuffer costaba ~25 ms por máscara)
            val f = ByteBufferExtractor.extract(m).order(ByteOrder.nativeOrder()).asFloatBuffer()
            f.rewind(); f.get(nuevaF)
            var suma = 0f; var arriba = 0f; var dentro = 0
            val mitad = ANCHO * ALTO / 2
            for (i in 0 until ANCHO * ALTO) {
                val v = nuevaF[i]
                val x = if (primera) v else suave[i] + peso * (v - suave[i])
                suave[i] = x
                val b = (x * 255f + 0.5f).toInt()
                bytes[i] = (if (b < 0) 0 else if (b > 255) 255 else b).toByte()
                suma += x; if (i < mitad) arriba += x; if (x > 0.5f) dentro++
            }
            primera = false
            synchronized(cerrojo) {
                mascara.rewind(); mascara.put(bytes); mascara.rewind()
                nueva = true
            }
            total++
            val ms = SystemClock.elapsedRealtime() - t0
            tramoN++; tramoMs += ms; if (ms > tramoMax) tramoMax = ms
            val ahora = SystemClock.elapsedRealtime()
            if (ahora - tramoDesde >= 5000) {
                val n = ANCHO * ALTO
                Log.i(TAG, ("recorte ($estado): %.1f/s, %.1f ms de media (máx %d; MediaPipe %.1f), persona %.1f %% · " +
                    "media arriba %.2f, abajo %.2f · lo que ve: %s").format(tramoN * 1000f / (ahora - tramoDesde), tramoMs.toFloat() / tramoN,
                        tramoMax, tramoInf.toFloat() / tramoN, dentro * 100f / n, arriba / mitad, (suma - arriba) / (n - mitad),
                        brillos()))
                tramoDesde = ahora; tramoN = 0; tramoMs = 0; tramoMax = 0; tramoInf = 0
            }
        } catch (e: Throwable) {
            errores++
            if (errores <= 3) Log.w(TAG, "recorte: ${e.message}")
        } finally {
            mascaras?.forEach { runCatching { it.close() } }
            runCatching { img?.close() }
            ocupado.set(false)
        }
    }

    /**
     * Brillo medio (0-255) de las mitades de la imagen que recibe MediaPipe: arriba/abajo e izquierda/derecha. Para
     * comprobar sin guardar ninguna imagen que no le llega boca abajo ni en espejo: tiene que coincidir con lo mismo
     * medido en lo que llega al portátil (`webcam_app.py --fondo`).
     */
    private fun brillos(): String {
        val b = ByteArray(ANCHO * ALTO * 4)
        entrada.rewind(); entrada.get(b); entrada.rewind()
        val s = DoubleArray(4); val c = IntArray(4)   // arriba, abajo, izquierda, derecha
        for (y in 0 until ALTO step 4) for (x in 0 until ANCHO step 4) {
            val i = (y * ANCHO + x) * 4
            val l = ((b[i].toInt() and 255) * 77 + (b[i + 1].toInt() and 255) * 150 + (b[i + 2].toInt() and 255) * 29) shr 8
            val v = if (y < ALTO / 2) 0 else 1; val h = if (x < ANCHO / 2) 2 else 3
            s[v] += l; c[v]++; s[h] += l; c[h]++
        }
        return "arriba %.0f, abajo %.0f, izquierda %.0f, derecha %.0f".format(s[0] / c[0], s[1] / c[1], s[2] / c[2], s[3] / c[3])
    }

    /** La primera vez: cuántas máscaras salen y qué valores traen (para saber cuál es la persona). */
    private fun describir(ms: List<MPImage>) {
        val partes = ms.mapIndexed { k, m ->
            val f = ByteBufferExtractor.extract(m).order(ByteOrder.nativeOrder()).asFloatBuffer()
            var mn = Float.MAX_VALUE; var mx = -Float.MAX_VALUE; var s = 0.0
            val n = f.limit()
            for (i in 0 until n) { val v = f.get(i); if (v < mn) mn = v; if (v > mx) mx = v; s += v }
            "#$k ${m.width}x${m.height} mín %.3f máx %.3f media %.3f".format(mn, mx, s / n)
        }
        Log.i(TAG, "${ms.size} máscara(s): ${partes.joinToString(" · ")}")
    }

    /** En el hilo de la GPU: si hay una máscara nueva, [usar] la recibe (0-255, ANCHO x ALTO, fila 0 arriba). */
    fun conMascara(usar: (ByteBuffer) -> Unit) {
        synchronized(cerrojo) {
            if (!nueva) return
            mascara.rewind()
            usar(mascara)
            nueva = false
        }
    }

    /** Suelta MediaPipe en su hilo (después de lo que esté recortando) y acaba el hilo. */
    fun cerrar() {
        runCatching {
            hilo.execute {
                runCatching { seg?.close() }
                seg = null
                Log.i(TAG, "recorte cerrado: $total máscaras, $errores fallos ($estado)")
            }
        }
        hilo.shutdown()
        if (!hilo.awaitTermination(3, TimeUnit.SECONDS)) Log.w(TAG, "el recorte tardó en cerrar")
    }
}
