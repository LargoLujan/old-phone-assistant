package es.note10.mando

import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean

/*
 * Lo común de la transcripción, sacado de la medición del 7-12-2026 (Medicion.kt, prueba «escucha») para que la
 * app y la medición usen exactamente el mismo código: modelos, el directo (Oido), el refinado con Parakeet y las
 * huellas de voz, el idioma, juntar frases cortas y la lectura del audio que manda el portátil.
 * Valores elegidos con YouTube el 7-12 (ver LEEME, «Fase 3»): silencio 1 s, juntar hasta 3 s, relleno 2 s.
 */
object Voz {
    const val SR = 16000

    // valores por defecto (los medidos)
    const val UMBRAL_VAD = 0.5f
    const val SILENCIO_MIN = 1.0f
    const val VOZ_MAX = 15f
    const val UMBRAL_VOZ = 0.5f
    const val MIN_HUELLA = 1.0f
    const val RELLENO = 2.0f
    const val MIN_PARAKEET = 3f

    class Rutas(dirModelos: File) {
        val parakeet = File(dirModelos, "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8")
        val krokoEs = File(dirModelos, "sherpa-onnx-streaming-zipformer-es-kroko-2025-08-06")
        val campp = File(dirModelos, "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx")
        val silero = File(dirModelos, "silero_vad.onnx")
        fun completas() = File(parakeet, "tokens.txt").isFile && File(krokoEs, "tokens.txt").isFile && campp.isFile && silero.isFile
    }

    /** Kroko (Zipformer2 en streaming), como en el ejemplo oficial de sherpa-onnx (getModelConfig 21 y 22). */
    fun kroko(dir: File, hilos: Int) = OnlineRecognizer(
        config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(sampleRate = SR, featureDim = 80),
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(dir, "encoder.onnx").absolutePath,
                    decoder = File(dir, "decoder.onnx").absolutePath,
                    joiner = File(dir, "joiner.onnx").absolutePath,
                ),
                tokens = File(dir, "tokens.txt").absolutePath,
                modelType = "zipformer2",
                numThreads = hilos,
            ),
            enableEndpoint = false,
        )
    )

    fun parakeet(dir: File, hilos: Int) = OfflineRecognizer(
        config = OfflineRecognizerConfig(
            featConfig = FeatureConfig(),
            modelConfig = OfflineModelConfig(
                transducer = OfflineTransducerModelConfig(
                    encoder = File(dir, "encoder.int8.onnx").absolutePath,
                    decoder = File(dir, "decoder.int8.onnx").absolutePath,
                    joiner = File(dir, "joiner.int8.onnx").absolutePath,
                ),
                tokens = File(dir, "tokens.txt").absolutePath,
                modelType = "nemo_transducer",
                numThreads = hilos,
            ),
        )
    )

    fun silero(modelo: File, umbral: Float, silencioMin: Float, vozMax: Float) = Vad(config = VadModelConfig(
        sileroVadModelConfig = SileroVadModelConfig(model = modelo.absolutePath, threshold = umbral,
            minSilenceDuration = silencioMin, minSpeechDuration = 0.25f, windowSize = 512, maxSpeechDuration = vozMax),
        sampleRate = SR, numThreads = 1))

    fun huella(modelo: File) =
        SpeakerEmbeddingExtractor(config = SpeakerEmbeddingExtractorConfig(model = modelo.absolutePath, numThreads = 1))

    fun decodificarParakeet(rec: OfflineRecognizer, audio: FloatArray): String {
        val s = rec.createStream()
        s.acceptWaveform(audio, SR)
        rec.decode(s)
        val t = rec.getResult(s).text
        s.release()
        return t
    }

    /**
     * Castellano o inglés según las palabras más frecuentes de cada idioma y los signos propios del castellano.
     * Si empatan (frases muy cortas sin ninguna de esas palabras, como «Good looks?»), el de la frase anterior.
     */
    fun idiomaDeTexto(t: String, anterior: String = "es"): String {
        val es = setOf("de", "la", "que", "el", "en", "y", "los", "se", "del", "las", "por", "un", "para", "con", "una", "su",
            "al", "lo", "como", "más", "pero", "sus", "le", "ya", "este", "sí", "porque", "esta", "entre", "cuando", "muy", "sin",
            "sobre", "también", "me", "hasta", "hay", "donde", "desde", "todo", "nos", "es", "son", "qué", "yo", "tú", "tu", "ti",
            "te", "mi", "pero", "puedes", "puede", "hacer", "pregunta", "preguntes", "país", "está", "estoy", "vamos", "bueno", "eso",
            // las de clase («perdona, no te he entendido»; el 8-12 empataba con el «he» inglés)
            "perdona", "perdón", "bien", "vale", "gracias", "entendido", "entiendo", "repetir", "repite", "otra", "vez", "cómo",
            "dices", "significa", "quiere", "decir", "creo", "pues", "entonces", "ahora", "sé", "tengo", "tienes", "hemos")
        val en = setOf("the", "of", "and", "to", "in", "is", "you", "that", "it", "he", "was", "for", "on", "are", "as", "with",
            "his", "they", "i", "at", "be", "this", "have", "from", "or", "one", "had", "by", "but", "not", "what", "all", "were",
            "we", "when", "your", "can", "said", "there", "an", "which", "she", "do", "how", "their", "if", "will", "up", "about",
            "out", "then", "them", "so", "would", "like", "him", "has", "could", "my", "been", "who", "its", "now", "did", "get",
            "ask", "country", "it's", "i'm", "don't", "yeah", "okay", "think", "know", "going")
        var pe = 0; var pn = 0
        for (c in t) if (c in "áéíóúñ¿¡") pe += 2
        for (w in t.lowercase().split(Regex("[^\\p{L}']+"))) { if (w in es) pe++; if (w in en) pn++ }
        return if (pe > pn) "es" else if (pn > pe) "en" else anterior
    }

    /**
     * Acepta solo conexiones de adb (uid 2000, «shell»): ninguna otra app del móvil puede meter audio ni órdenes.
     * Devuelve null si en esperaMs no llegó nadie o si «sigue» dice que no. Para cancelar la espera: que «sigue» dé
     * false y conectarse uno mismo al socket (cerrar el servidor no despierta a accept()).
     */
    fun aceptarDeAdb(servidor: LocalServerSocket, nombre: String, esperaMs: Long, sigue: () -> Boolean = { true },
                     alRechazar: (Int) -> Unit = {}): LocalSocket? {
        val vencido = AtomicBoolean(false)
        val vigilante = Thread {
            try { Thread.sleep(esperaMs) } catch (_: InterruptedException) { return@Thread }
            vencido.set(true)
            runCatching { LocalSocket().use { it.connect(LocalSocketAddress(nombre)) } }   // desbloquea accept()
        }.apply { isDaemon = true; start() }
        try {
            while (true) {
                val c = try { servidor.accept() } catch (_: java.io.IOException) { return null }
                if (vencido.get() || !sigue()) { c.close(); return null }
                val uid = runCatching { c.peerCredentials.uid }.getOrDefault(-1)
                if (uid == 2000) return c
                alRechazar(uid); c.close()
            }
        } finally { vigilante.interrupt() }
    }

    fun normalizar(v: FloatArray) {
        var s = 0.0; for (x in v) s += x.toDouble() * x
        val n = Math.sqrt(s).toFloat(); if (n > 0f) for (i in v.indices) v[i] /= n
    }

    fun coseno(a: FloatArray, b: FloatArray): Double {
        var d = 0.0; var na = 0.0; var nb = 0.0
        for (i in a.indices) { d += a[i].toDouble() * b[i]; na += a[i].toDouble() * a[i]; nb += b[i].toDouble() * b[i] }
        return if (na > 0 && nb > 0) d / Math.sqrt(na * nb) else 0.0
    }
}

/**
 * Una frase cortada por Silero, con lo que escribió el directo, camino del refinado. «ids»: las frases que lleva
 * dentro; «fin»: muestra en la que acaba en el audio (en las juntadas no es inicio + muestras, por los huecos).
 */
class Frase(val inicio: Long, val muestras: FloatArray, val directo: String, val cierreMs: Long, val ids: List<Int> = emptyList(),
            val fin: Long = inicio + muestras.size, val lado: Int = Lados.NADIE)

/**
 * Quién habla, por canales (desde la 0.3.0, 8-12-2026). El portátil manda dos canales: el micrófono, que es siempre
 * El usuario («Yo»), y el resto (el navegador, Teams o todo el sonido). Por cada ventana de 512 muestras (32 ms) se mira
 * qué canal suena por encima de su propio ruido de fondo; si suenan los dos (el eco del profesor por los altavoces
 * entra en el micro, pero más bajo), manda el más fuerte. Cada frase de Silero se parte donde cambia el canal que
 * manda: así «How was your weekend?» / «Good.» salen como dos frases aunque no haya 1 s de silencio entre ellas.
 */
class Lados {
    companion object {
        const val NADIE = -1; const val RESTO = 0; const val YO = 1
        private const val V = 512
        private const val N = 4096                 // ventanas guardadas: unos 131 s (una frase dura 15 s como mucho)
        private const val SOBRE_FONDO = 10f        // dB por encima del ruido de fondo de su canal para contar
        private const val MIN_YO = -65f            // dBFS: un micro apagado da -120 y uno con ruido, unos -62
        private const val MIN_RESTO = -70f
        private const val SUBE_FONDO = 0.05f       // dB por ventana (1,5 dB/s): el fondo baja de golpe y sube despacio
        private const val MIN_TRAMO = 8            // tramos de menos de 8 ventanas (0,26 s) no parten la frase
        fun db(e: Float) = if (e > 1e-12f) (10 * Math.log10(e.toDouble())).toFloat() else -120f
    }
    private val dbR = FloatArray(N); private val dbY = FloatArray(N); private val lado = IntArray(N)
    private var aR = 0.0; private var aY = 0.0; private var k = 0
    private var fondoR = -70f; private var fondoY = -70f
    var ventanas = 0L; private set
    /** Llegó el canal del micrófono (cabecera v2): si no, todo es «el resto», como antes de la 0.3.0. */
    @Volatile var conMicro = false

    fun meter(r: FloatArray, y: FloatArray) {
        for (i in r.indices) {
            aR += r[i].toDouble() * r[i]; aY += y[i].toDouble() * y[i]
            if (++k == V) { cerrarVentana((aR / V).toFloat(), (aY / V).toFloat()); aR = 0.0; aY = 0.0; k = 0 }
        }
    }

    private fun cerrarVentana(eR: Float, eY: Float) {
        val dR = db(eR); val dY = db(eY)
        fondoR = if (dR < fondoR) dR else fondoR + SUBE_FONDO
        fondoY = if (dY < fondoY) dY else fondoY + SUBE_FONDO
        val suenaR = dR > maxOf(fondoR + SOBRE_FONDO, MIN_RESTO)
        val suenaY = dY > maxOf(fondoY + SOBRE_FONDO, MIN_YO)
        val j = (ventanas % N).toInt()
        dbR[j] = dR; dbY[j] = dY
        lado[j] = when {
            suenaR && suenaY -> if (dY > dR) YO else RESTO
            suenaY -> YO
            suenaR -> RESTO
            else -> NADIE
        }
        ventanas++
    }

    /** Nivel medio (dBFS) del resto y del micro en las últimas n ventanas, para los medidores. */
    fun niveles(n: Int): Pair<Float, Float> {
        val m = minOf(n.toLong(), ventanas, N.toLong()).toInt()
        if (m == 0) return -120f to -120f
        var sR = 0.0; var sY = 0.0
        for (i in 1..m) { val j = ((ventanas - i) % N).toInt(); sR += Math.pow(10.0, dbR[j] / 10.0); sY += Math.pow(10.0, dbY[j] / 10.0) }
        return db((sR / m).toFloat()) to db((sY / m).toFloat())
    }

    private fun ladoDe(w: Long) = if (w < 0 || w >= ventanas || ventanas - w > N) NADIE else lado[(w % N).toInt()]

    /**
     * Parte una frase de Silero en tramos de un solo lado. El primero se queda los ids de la frase (así sustituye a la
     * línea provisional); los demás llevan ids nuevos. Los tramos partidos no llevan el texto del directo, que era de
     * la frase entera.
     */
    fun partir(f: Frase, nuevoId: () -> Int): List<Frase> {
        if (!conMicro) return listOf(f)
        val w0 = f.inicio / V
        val nv = ((f.inicio + f.muestras.size + V - 1) / V - w0).toInt()
        if (nv <= 0) return listOf(f)
        val l = IntArray(nv) { ladoDe(w0 + it) }
        val original = l.copyOf()
        // las ventanas sin nadie, al lado de antes (o al de después si están al principio)
        var ultimo = NADIE
        for (i in l.indices) if (l[i] == NADIE) l[i] = ultimo else ultimo = l[i]
        ultimo = NADIE
        for (i in l.indices.reversed()) if (l[i] == NADIE) l[i] = ultimo else ultimo = l[i]
        if (l[0] == NADIE) return listOf(Frase(f.inicio, f.muestras, f.directo, f.cierreMs, f.ids, f.fin, RESTO))
        // tramos; los cortos se juntan con el vecino más largo hasta que no quede ninguno
        val tramos = ArrayList<IntArray>()      // [desde, hasta) en ventanas, lado
        var d = 0
        for (i in 1..nv) if (i == nv || l[i] != l[d]) { tramos.add(intArrayOf(d, i, l[d])); d = i }
        while (tramos.size > 1) {
            val c = tramos.indices.filter { tramos[it][1] - tramos[it][0] < MIN_TRAMO }.minByOrNull { tramos[it][1] - tramos[it][0] } ?: break
            val izq = if (c > 0) tramos[c - 1] else null; val der = if (c + 1 < tramos.size) tramos[c + 1] else null
            val dest = if (izq == null) c + 1 else if (der == null) c - 1 else if (izq[1] - izq[0] >= der[1] - der[0]) c - 1 else c + 1
            val a = minOf(c, dest); val b = maxOf(c, dest)
            tramos[a] = intArrayOf(tramos[a][0], tramos[b][1], tramos[dest][2]); tramos.removeAt(b)
            // si quedan dos seguidos del mismo lado, uno solo
            var i = 1
            while (i < tramos.size) { if (tramos[i][2] == tramos[i - 1][2]) { tramos[i - 1] = intArrayOf(tramos[i - 1][0], tramos[i][1], tramos[i][2]); tramos.removeAt(i) } else i++ }
        }
        if (tramos.size == 1) return listOf(Frase(f.inicio, f.muestras, f.directo, f.cierreMs, f.ids, f.fin, tramos[0][2]))
        return tramos.mapIndexed { i, t ->
            val desde = if (i == 0) 0 else ((w0 + t[0]) * V - f.inicio).toInt().coerceIn(0, f.muestras.size)
            val hasta = if (i == tramos.size - 1) f.muestras.size else ((w0 + t[1]) * V - f.inicio).toInt().coerceIn(desde, f.muestras.size)
            // el audio llega hasta el corte (para no comerse finales de palabra), pero la hora de fin es la de la última
            // ventana en la que sonó este lado: si no, cada turno duraría hasta que empieza el siguiente
            var ultima = t[1] - 1
            while (ultima > t[0] && original[ultima] != t[2]) ultima--
            val fin = if (i == tramos.size - 1) f.fin else minOf(f.inicio + hasta, (w0 + ultima + 1) * V)
            Frase(f.inicio + desde, f.muestras.copyOfRange(desde, hasta), "", f.cierreMs, if (i == 0) f.ids else listOf(nuevoId()),
                maxOf(fin, f.inicio + desde), t[2])
        }.filter { it.muestras.isNotEmpty() }
    }
}

/**
 * El directo: Silero corta las frases y el Kroko-es las escribe mientras suenan, con un stream nuevo por frase (con
 * reset() se estropeaba). Al abrir el stream le da hasta 0,6 s de audio previo, porque Silero avisa de la voz con algo
 * de retraso. Al cerrar, «relleno» segundos de silencio y inputFinished() para que no corte la última palabra (cuánto
 * cuesta queda en cierres).
 */
class Oido(private val rec: OnlineRecognizer, private val vad: Vad, private val relleno: Float,
           private val alFrase: (Frase) -> Unit) {
    private val SR = Voz.SR
    private val anillo = FloatArray(SR * 6 / 10); private var anilloPos = 0
    private val ventana = FloatArray(512); private var nVentana = 0
    private var s: OnlineStream? = null
    private var finUltimo = 0L               // muestra en la que se cerró el último stream (para no repetir audio)
    private var siguienteId = 0
    var procesadas = 0L; private set
    val msVentanas = ArrayList<Double>(); val cierres = ArrayList<Double>(); var calculoNs = 0L

    fun meter(x: FloatArray) {
        var i = 0
        while (i < x.size) {
            val n = minOf(512 - nVentana, x.size - i)
            System.arraycopy(x, i, ventana, nVentana, n); nVentana += n; i += n
            if (nVentana == 512) { procesarVentana(ventana.copyOf()); nVentana = 0 }
        }
    }

    private fun procesarVentana(w: FloatArray) {
        val a = System.nanoTime()
        for (v in w) { anillo[anilloPos] = v; anilloPos = (anilloPos + 1) % anillo.size }
        vad.acceptWaveform(w)
        val st = s
        if (st != null) { st.acceptWaveform(w, SR); while (rec.isReady(st)) rec.decode(st) }
        else if (vad.isSpeechDetected()) abrir(previo(minOf(anillo.size.toLong(), procesadas + w.size - finUltimo).toInt()))
        procesadas += w.size
        while (!vad.empty()) {
            val seg = vad.front(); vad.pop()
            val (texto, msC) = cerrar()
            alFrase(Frase(seg.start.toLong(), seg.samples, texto, msC, listOf(siguienteId++)))
            if (vad.isSpeechDetected()) abrir(FloatArray(0))   // frase partida por vozMax: sigue sin perder audio
        }
        val ns = System.nanoTime() - a
        calculoNs += ns; msVentanas.add(ns / 1e6)
    }

    /** Las últimas n muestras del anillo (incluida la ventana actual). */
    private fun previo(n: Int): FloatArray {
        val r = FloatArray(maxOf(n, 0))
        val desde = ((anilloPos - r.size) % anillo.size + anillo.size) % anillo.size
        for (k in r.indices) r[k] = anillo[(desde + k) % anillo.size]
        return r
    }

    private fun abrir(pre: FloatArray) {
        val st = rec.createStream(); s = st
        if (pre.isNotEmpty()) { st.acceptWaveform(pre, SR); while (rec.isReady(st)) rec.decode(st) }
    }

    private fun cerrar(): Pair<String, Long> {
        val st = s ?: return "" to 0L
        val a = System.nanoTime()
        if (relleno > 0f) {
            st.acceptWaveform(FloatArray((SR * relleno).toInt()), SR); st.inputFinished()
            while (rec.isReady(st)) rec.decode(st)
        }
        val t = rec.getResult(st).text
        st.release(); s = null; finUltimo = procesadas
        val ms = (System.nanoTime() - a) / 1_000_000
        cierres.add(ms.toDouble())
        return t to ms
    }

    /** Lo que lleva escrito el directo de la frase que está sonando. */
    fun parcial(): String = s?.let { rec.getResult(it).text } ?: ""
    fun hayVoz() = vad.isSpeechDetected()

    /** Fin del audio: la última ventana (con ceros) y lo que quede en Silero y en el directo. */
    fun acabar() {
        if (nVentana > 0) { java.util.Arrays.fill(ventana, nVentana, 512, 0f); procesarVentana(ventana.copyOf()); nVentana = 0 }
        vad.flush()
        while (!vad.empty()) {
            val seg = vad.front(); vad.pop()
            val (texto, msC) = cerrar()
            alFrase(Frase(seg.start.toLong(), seg.samples, texto, msC, listOf(siguienteId++)))
        }
        cerrar()
    }
}

/**
 * Parakeet pierde frases muy cortas (visto el 7-12 con YouTube): se juntan las seguidas hasta minParakeet segundos,
 * con 0,2 s de silencio entre ellas. Si pasa 1,5 s sin voz, va lo que haya.
 */
class Juntador(private val minParakeet: Float, private val salida: (Frase) -> Unit) {
    private val SR = Voz.SR
    private val pendiente = ArrayList<Frase>()
    private fun fin() = pendiente.last().let { it.inicio + it.muestras.size }

    fun anadir(f: Frase) {
        if (minParakeet <= 0f) { salida(f); return }
        // nunca junta al usuario con los demás: si no, una pregunta y su respuesta saldrían como una sola frase
        if (pendiente.isNotEmpty() && (f.lado != pendiente.last().lado || f.inicio - fin() > SR * 3 / 2)) vaciar()
        pendiente.add(f)
        if (pendiente.sumOf { it.muestras.size } >= minParakeet * SR) vaciar()
    }

    /** Sin voz en curso y 1,5 s desde la última frase guardada: va lo que haya (si alguien habla, se espera). */
    fun tick(procesadas: Long, hayVoz: Boolean) {
        if (pendiente.isNotEmpty() && !hayVoz && procesadas - fin() > SR * 3 / 2) vaciar()
    }

    fun vaciar() {
        if (pendiente.isEmpty()) return
        if (pendiente.size == 1) {
            val f = pendiente[0]; pendiente.clear()
            // una frase corta sola («Yes.»): Parakeet las pierde menos con algo de silencio alrededor
            val falta = SR * 3 / 2 - f.muestras.size
            if (falta <= 0) { salida(f); return }
            val con = FloatArray(f.muestras.size + falta); f.muestras.copyInto(con, falta / 2)
            salida(Frase(f.inicio, con, f.directo, f.cierreMs, f.ids, f.fin, f.lado)); return
        }
        val hueco = FloatArray(SR / 5)
        val todo = FloatArray(pendiente.sumOf { it.muestras.size } + hueco.size * (pendiente.size - 1))
        var k = 0
        pendiente.forEachIndexed { i, f -> if (i > 0) k += hueco.size; f.muestras.copyInto(todo, k); k += f.muestras.size }
        salida(Frase(pendiente[0].inicio, todo, pendiente.joinToString(" ") { it.directo }.trim(), pendiente.maxOf { it.cierreMs },
            pendiente.flatMap { it.ids }, pendiente.last().fin, pendiente[0].lado))
        pendiente.clear()
    }
}

/** El texto bueno de una frase: Parakeet, quién habla (huellas CAM++) y el idioma. */
class Refinador(private val recP: OfflineRecognizer, private val huella: SpeakerEmbeddingExtractor,
                private val umbralVoz: Float, private val minHuella: Float) {
    companion object { const val YO = -2 }
    class Resultado(val texto: String, val hablante: Int, val cosenos: List<Double>, val idioma: String, val ms: Long, val msHuella: Long)

    private val voces = ArrayList<FloatArray>()     // suma de las huellas normalizadas de cada hablante
    private var idiomaAnterior = "es"
    val hablantes get() = voces.size

    fun refinar(f: Frase): Resultado {
        val dur = f.muestras.size / Voz.SR.toDouble()
        val t0 = System.nanoTime()
        val texto = Voz.decodificarParakeet(recP, f.muestras)
        val ms = (System.nanoTime() - t0) / 1_000_000
        var hablante = if (f.lado == Lados.YO) YO else -1; var msH = 0L; var cosenos = emptyList<Double>()
        if (f.lado != Lados.YO && dur >= minHuella) {
            val t1 = System.nanoTime()
            val s = huella.createStream(); s.acceptWaveform(f.muestras, Voz.SR); s.inputFinished()
            val v = if (huella.isReady(s)) huella.compute(s) else FloatArray(0); s.release()
            msH = (System.nanoTime() - t1) / 1_000_000
            if (v.isNotEmpty()) {
                Voz.normalizar(v)
                val cs = voces.map { Voz.coseno(it, v) }
                cosenos = cs
                val mejor = cs.indices.maxByOrNull { cs[it] }
                if (mejor != null && cs[mejor] >= umbralVoz) { hablante = mejor; for (i in v.indices) voces[mejor][i] += v[i] }
                else { voces.add(v.copyOf()); hablante = voces.size - 1 }
            }
        }
        val idioma = Voz.idiomaDeTexto(texto, idiomaAnterior).also { idiomaAnterior = it }
        return Resultado(texto, hablante, cosenos, idioma, ms, msH)
    }
}

/**
 * El audio que manda el portátil (enviar_audio.exe): cabecera «N10A», versión, 16 kHz y canales; luego bloques de
 * posición (8 bytes) + muestras (4 bytes) + PCM de 16 bits. Versión 1: un canal. Versión 2 (modo conversación,
 * 0.3.0): dos canales intercalados, 0 = el resto y 1 = el micrófono («Yo»); a «alAudio» va la mezcla y a «alCanales»
 * cada uno. Si el portátil descartó audio, se rellena con silencio para no encoger el tiempo.
 */
class LectorAudio(private val ent: DataInputStream) {
    private val SR = Voz.SR
    private val cab = ByteArray(12); private val bb = ByteBuffer.wrap(cab).order(ByteOrder.LITTLE_ENDIAN)
    private val datos = ByteArray(SR * 4)
    var canales = 1; private set
    var recibidas = 0L; private set
    var huecos = 0; private set
    var huecoMuestras = 0L; private set
    var solapes = 0; private set
    /** nanoTime de la muestra 0 (0 hasta el primer bloque). */
    @Volatile var t0 = 0L; private set

    fun leerCabecera() {
        val c = ByteArray(16); ent.readFully(c)
        val b = ByteBuffer.wrap(c).order(ByteOrder.LITTLE_ENDIAN)
        val v = b.getInt(4); val ch = b.getInt(12)
        require(String(c, 0, 4, Charsets.US_ASCII) == "N10A" && b.getInt(8) == SR && ((v == 1 && ch == 1) || (v == 2 && ch == 2))) {
            "cabecera de audio no válida"
        }
        canales = ch
    }

    /** Lee un bloque: -1 si acabó, 0 si era repetido (se ignora), 1 si dio audio (antes, el silencio de un hueco). */
    fun siguiente(alAudio: (FloatArray) -> Unit, alCanales: ((FloatArray, FloatArray) -> Unit)? = null): Int {
        try { ent.readFully(cab) } catch (_: EOFException) { return -1 }
        val pos = bb.getLong(0); val n = bb.getInt(8)
        require(n in 1..SR) { "bloque de audio no válido ($n)" }
        ent.readFully(datos, 0, n * 2 * canales)
        val sb = ByteBuffer.wrap(datos, 0, n * 2 * canales).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        var r: FloatArray? = null; var y: FloatArray? = null
        val x = if (canales == 1) FloatArray(n) { sb.get(it) / 32768f } else {
            val rr = FloatArray(n) { sb.get(2 * it) / 32768f }; val yy = FloatArray(n) { sb.get(2 * it + 1) / 32768f }
            r = rr; y = yy
            FloatArray(n) { (rr[it] + yy[it]).coerceIn(-1f, 1f) }
        }
        if (t0 == 0L) t0 = System.nanoTime() - pos * 1_000_000_000L / SR
        if (pos < recibidas) { solapes++; return 0 }
        if (pos > recibidas) {
            huecos++; huecoMuestras += pos - recibidas
            val z = FloatArray((pos - recibidas).toInt().coerceAtMost(SR * 60))
            if (canales == 2) alCanales?.invoke(z, z)
            alAudio(z); recibidas = pos
        }
        // primero los canales: así Lados ya tiene las ventanas cuando Oido corta la frase
        if (r != null && y != null) alCanales?.invoke(r, y)
        alAudio(x); recibidas += n
        return 1
    }
}
