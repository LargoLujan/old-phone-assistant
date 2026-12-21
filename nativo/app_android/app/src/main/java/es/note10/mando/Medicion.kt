package es.note10.mando

import android.app.ActivityManager
import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.mutableStateOf
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OfflineModelConfig
import com.k2fsa.sherpa.onnx.OfflineRecognizer
import com.k2fsa.sherpa.onnx.OfflineRecognizerConfig
import com.k2fsa.sherpa.onnx.OfflineTransducerModelConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizerResult
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractor
import com.k2fsa.sherpa.onnx.SileroVadModelConfig
import com.k2fsa.sherpa.onnx.SpeakerEmbeddingExtractorConfig
import com.k2fsa.sherpa.onnx.Vad
import com.k2fsa.sherpa.onnx.VadModelConfig
import com.k2fsa.sherpa.onnx.VersionInfo
import com.k2fsa.sherpa.onnx.WaveReader
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileWriter
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/*
 * Medición de los modelos de voz en el propio Note (fase 1 de plan_nativo.md, 7-12-2026).
 * Se lanza por adb y escribe una línea JSON por resultado en
 *   /sdcard/Android/data/es.note10.mando/files/medicion/<prueba>-<fecha>.jsonl
 * (cada línea se guarda en cuanto se sabe: si se corta el cable no se pierde lo medido).
 *
 *   am start -n es.note10.mando/.MedicionActivity --es prueba comprobar
 *   am start -n es.note10.mando/.MedicionActivity --es prueba solo  --es hilos 1,2 --es modelos kroko
 *   am start -n es.note10.mando/.MedicionActivity --es prueba ritmo --es motor kroko --ei hilos 1 --ei hilosP 2
 *        --ei maxMin 25 --ei minMin 10 --ez hastaEstable true --ei trozoMs 560
 *
 * «ritmo» es la prueba que decide: el modelo del directo recibe el audio a ritmo real (un trozo cada trozoMs)
 * mientras Parakeet refina cada frase y CAM++ saca su huella de voz, a la vez. Criterio fijado ANTES de medir
 * (7-12, igual para Nemotron y Kroko): en el último minuto, p95 del trozo < la mitad del trozo, máximo < el trozo
 * entero; Parakeet con p95 de RTF < 0,5. Con Kroko, además, cuántas frases acierta de idioma.
 *
 * Las frases se cortan donde empieza cada una (en la app real lo hará el detector de voz Silero).
 * Los modelos van en files/modelos (los sube el portátil con adb push) y se borran con la app.
 */
class Medicion(private val ctx: Context, private val datos: Bundle) {

    companion object {
        private const val TAG = "Medicion"
        private const val SR = 16000
        val estado = mutableStateOf("Preparando la medición…")
        @Volatile var corriendo = false
        @Volatile var reanudada = false
        private val principal = Handler(Looper.getMainLooper())
    }

    private lateinit var registro: FileWriter
    private val dirModelos = File(ctx.getExternalFilesDir(null), "modelos")
    private val dN = File(dirModelos, "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11")
    private val dP = File(dirModelos, "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8")
    private val dKes = File(dirModelos, "sherpa-onnx-streaming-zipformer-es-kroko-2025-08-06")
    private val dKen = File(dirModelos, "sherpa-onnx-streaming-zipformer-en-kroko-2025-08-06")
    private val campp = File(dirModelos, "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx")
    private val silero = File(dirModelos, "silero_vad.onnx")
    private val pyannote = File(dirModelos, "sherpa-onnx-pyannote-segmentation-3-0/model.int8.onnx")

    fun correr() {
        val prueba = datos.getString("prueba") ?: "comprobar"
        try {
            abrirRegistro(prueba)
            linea("inicio", JSONObject().put("prueba", prueba).put("extras", extrasJson(datos)).put("movil", movil()))
            when (prueba) {
                "comprobar" -> comprobar()
                "solo" -> solo(datos.getString("hilos") ?: "1,2", datos.getString("modelos") ?: "nemotron,parakeet,kroko")
                "ritmo" -> ritmo(
                    motor = datos.getString("motor") ?: "kroko",
                    hilosDirecto = datos.getInt("hilos", 1),
                    hilosP = datos.getInt("hilosP", 2),
                    maxMin = datos.getInt("maxMin", 10),
                    minMin = datos.getInt("minMin", 10),
                    hastaEstable = datos.getBoolean("hastaEstable", false),
                    trozoMs = datos.getInt("trozoMs", 560),
                    pausaMs = datos.getInt("pausaMs", 600),
                )
                "escucha" -> escucha(
                    hilos = datos.getInt("hilos", 1), hilosP = datos.getInt("hilosP", 2),
                    // por defecto, lo mejor medido con YouTube el 7-12 (ver LEEME): 1 s de silencio corta la frase,
                    // Parakeet recibe al menos 3 s y el directo se cierra con 2 s de silencio (con 0,66 cortaba la última palabra)
                    umbralVad = datos.getFloat("umbralVad", 0.5f), silencioMin = datos.getFloat("silencioMin", 1.0f),
                    vozMax = datos.getFloat("vozMax", 15f), umbralVoz = datos.getFloat("umbralVoz", 0.5f),
                    minHuella = datos.getFloat("minHuella", 1.0f), relleno = datos.getFloat("relleno", 2.0f),
                    esperaSeg = datos.getInt("esperaSeg", 120), maxMin = datos.getInt("maxMin", 30),
                    minParakeet = datos.getFloat("minParakeet", 3f),
                )
                else -> linea("error", JSONObject().put("mensaje", "prueba desconocida: $prueba"))
            }
            linea("fin", JSONObject().put("movil", movil()))
            pintar("Terminado: $prueba")
        } catch (t: Throwable) {
            Log.e(TAG, "fallo", t)
            runCatching { linea("error", JSONObject().put("mensaje", t.toString())) }
            pintar("Error: $t")
        } finally {
            runCatching { registro.close() }
        }
    }

    // ---------------------------------------------------------------- pruebas

    /** Que estén todos los ficheros y se puedan leer enteros, sin medir nada aún. */
    private fun comprobar() {
        val ficheros = mutableListOf<Pair<String, File>>()
        for ((n, d) in listOf("nemotron" to dN, "parakeet" to dP, "kroko-es" to dKes, "kroko-en" to dKen)) {
            d.listFiles()?.filter { it.isFile }?.forEach { ficheros.add("$n/${it.name}" to it) }
        }
        ficheros += listOf("parakeet/es.wav" to File(dP, "test_wavs/es.wav"), "parakeet/en.wav" to File(dP, "test_wavs/en.wav"),
            "campp" to campp, "silero" to silero, "pyannote" to pyannote)
        val lista = JSONArray()
        for ((nombre, f) in ficheros) {
            pintar("Leyendo $nombre…")
            val o = JSONObject().put("nombre", nombre).put("existe", f.exists()).put("bytes", f.length())
            if (f.exists()) {
                val t0 = SystemClock.elapsedRealtime()
                var leidos = 0L
                f.inputStream().buffered(1 shl 20).use { s -> val b = ByteArray(1 shl 20); while (true) { val n = s.read(b); if (n < 0) break; leidos += n } }
                o.put("leidos", leidos).put("ms", SystemClock.elapsedRealtime() - t0)
            }
            lista.put(o)
        }
        linea("ficheros", JSONObject().put("lista", lista))
        linea("versiones", JSONObject().put("sherpa", VersionInfo.version).put("git", VersionInfo.gitSha1)
            .put("onnxruntime", VersionInfo.onnxruntimeVersion))
    }

    /** Cada modelo solo, a tope: contexto para la prueba de ritmo. */
    private fun solo(hilosTexto: String, modelosTexto: String) {
        val hilos = hilosTexto.split(',').mapNotNull { it.trim().toIntOrNull() }
        val modelos = modelosTexto.split(',').map { it.trim() }
        val audios = audiosPrueba()
        for (h in hilos) {
            if ("nemotron" in modelos) {
                pintar("Nemotron con $h hilos…")
                val rssAntes = rssMb()
                val (carga, rec) = cronometro { nemotron(h) }
                decodificarStreaming(rec, audios.getValue("es"), "auto")   // calentamiento, no cuenta
                for ((nombre, a) in audios) {
                    val (ms, res) = cronometro { decodificarStreaming(rec, a, "auto") }
                    linea("solo", base("nemotron", h, nombre, a, ms).put("texto", res.text).put("tokens", primeros(res.tokens, 12))
                        .put("confianza", confianza(res)).put("carga_ms", carga).put("rss_modelo_mb", rssMb() - rssAntes).put("movil", movil()))
                }
                rec.release(); System.gc()
            }
            if ("parakeet" in modelos) {
                pintar("Parakeet con $h hilos…")
                val rssAntes = rssMb()
                val (carga, rec) = cronometro { parakeet(h) }
                decodificarParakeet(rec, audios.getValue("es"))
                for ((nombre, a) in audios) {
                    val (ms, texto) = cronometro { decodificarParakeet(rec, a) }
                    linea("solo", base("parakeet", h, nombre, a, ms).put("texto", texto).put("carga_ms", carga)
                        .put("rss_modelo_mb", rssMb() - rssAntes).put("movil", movil()))
                }
                rec.release(); System.gc()
            }
            if ("kroko" in modelos) {
                for ((id, dir) in listOf("kroko-es" to dKes, "kroko-en" to dKen)) {
                    pintar("$id con $h hilos…")
                    val rssAntes = rssMb()
                    val (carga, rec) = cronometro { kroko(dir, h) }
                    decodificarStreaming(rec, audios.getValue("es"), null)
                    for ((nombre, a) in audios) {
                        val (ms, res) = cronometro { decodificarStreaming(rec, a, null) }
                        linea("solo", base(id, h, nombre, a, ms).put("texto", res.text).put("confianza", confianza(res))
                            .put("ntokens", res.tokens.size).put("carga_ms", carga).put("rss_modelo_mb", rssMb() - rssAntes).put("movil", movil()))
                    }
                    rec.release(); System.gc()
                }
            }
        }
    }

    /** El directo: recibe trozos de audio; al cerrar cada frase dice qué texto (e idioma) le ha salido. */
    private interface Directo {
        fun meter(a: FloatArray)
        fun cerrarFrase(verdad: String): JSONObject
        fun soltar()
    }

    private inner class DirectoNemotron(hilos: Int) : Directo {
        private val rec = nemotron(hilos)
        private val s = rec.createStream().also { it.setOption("language", "auto") }
        override fun meter(a: FloatArray) { s.acceptWaveform(a, SR); while (rec.isReady(s)) rec.decode(s) }
        override fun cerrarFrase(verdad: String): JSONObject {
            val r = rec.getResult(s); rec.reset(s)
            return JSONObject().put("verdad", verdad).put("texto", r.text).put("tokens", primeros(r.tokens, 3))
        }
        override fun soltar() { s.release(); rec.release() }
    }

    /**
     * Kroko: los dos idiomas a la vez sobre el mismo audio; en cada frase gana el que tenga más confianza.
     * paralelo = true: el de inglés decodifica en su propio hilo (con prioridad de audio) mientras el de castellano
     * lo hace en este, así cada trozo cuesta lo del más lento y no la suma de los dos.
     */
    private inner class DirectoKroko(hilos: Int, paralelo: Boolean = false) : Directo {
        private val otro = if (paralelo) java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread({ Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO); r.run() }, "directo-en")
        } else null
        private val es = kroko(dKes, hilos); private val en = kroko(dKen, hilos)
        private val sEs = es.createStream(); private val sEn = en.createStream()
        override fun meter(a: FloatArray) {
            val f = otro?.submit { sEn.acceptWaveform(a, SR); while (en.isReady(sEn)) en.decode(sEn) }
            sEs.acceptWaveform(a, SR); while (es.isReady(sEs)) es.decode(sEs)
            if (f != null) f.get() else { sEn.acceptWaveform(a, SR); while (en.isReady(sEn)) en.decode(sEn) }
        }
        override fun cerrarFrase(verdad: String): JSONObject {
            val rEs = es.getResult(sEs); val rEn = en.getResult(sEn)
            es.reset(sEs); en.reset(sEn)
            val cEs = confianza(rEs); val cEn = confianza(rEn)
            val elegido = if (cEs >= cEn) "es" else "en"
            return JSONObject().put("verdad", verdad).put("elegido", elegido).put("acierta", elegido == verdad)
                .put("conf_es", cEs).put("conf_en", cEn).put("ntok_es", rEs.tokens.size).put("ntok_en", rEn.tokens.size)
                .put("texto", if (elegido == "es") rEs.text else rEn.text)
                .put("texto_es", rEs.text).put("texto_en", rEn.text)
        }
        override fun soltar() { otro?.shutdown(); sEs.release(); sEn.release(); es.release(); en.release() }
    }

    /** Solo el Kroko de castellano (también transcribe inglés): el idioma lo decide luego el texto de Parakeet. */
    private inner class DirectoKrokoEs(hilos: Int, private val nuevo: Boolean = false) : Directo {
        private val rec = kroko(dKes, hilos)
        private var s = rec.createStream()
        override fun meter(a: FloatArray) { s.acceptWaveform(a, SR); while (rec.isReady(s)) rec.decode(s) }
        override fun cerrarFrase(verdad: String): JSONObject {
            val r = rec.getResult(s)
            // nuevo = true: un stream limpio por frase en vez de reset() (comprobar si reset() es lo que lo estropea)
            if (nuevo) { s.release(); s = rec.createStream() } else rec.reset(s)
            return JSONObject().put("verdad", verdad).put("texto", r.text).put("confianza", confianza(r))
        }
        override fun soltar() { s.release(); rec.release() }
    }

    /** La prueba que decide: directo a ritmo real + refinado + huella de voz, a la vez. */
    private fun ritmo(motor: String, hilosDirecto: Int, hilosP: Int, maxMin: Int, minMin: Int, hastaEstable: Boolean, trozoMs: Int, pausaMs: Int) {
        val trozo = SR * trozoMs / 1000
        val trozoNs = trozoMs * 1_000_000L
        val audios = audiosPrueba()
        val silencio = FloatArray(SR * pausaMs / 1000)   // pausa entre frases (los modelos en streaming van algo retrasados)
        // Bucle de audio: castellano, pausa, inglés, pausa.
        val frases = listOf(audios.getValue("es"), audios.getValue("en"))
        val idiomas = listOf("es", "en")
        val inicios = IntArray(frases.size); val fines = IntArray(frases.size)
        var largo = 0
        for (i in frases.indices) { inicios[i] = largo; largo += frases[i].size; fines[i] = largo; largo += silencio.size }
        val bucle = FloatArray(largo).also { b -> for (i in frases.indices) frases[i].copyInto(b, inicios[i]) }
        val cortes = (inicios.toList() + fines.toList()).sorted()

        pintar("Cargando los modelos…")
        val rss0 = rssMb()
        val cola = LinkedBlockingQueue<Pair<FloatArray, String>>()   // frase y su idioma de verdad
        val seguir = AtomicBoolean(true)
        val rtfP = ArrayList<Double>()     // RTF de Parakeet por frase del minuto en curso (synchronized)
        val idiomaP = IntArray(2)          // [aciertos, frases] del idioma sacado del texto de Parakeet (synchronized con rtfP)

        val recP = parakeet(hilosP)
        val huella = SpeakerEmbeddingExtractor(config = SpeakerEmbeddingExtractorConfig(model = campp.absolutePath, numThreads = 1))
        val hiloP = Thread({
            while (seguir.get() || cola.isNotEmpty()) {
                val (seg, verdad) = cola.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val dur = seg.size / SR.toDouble()
                val (ms, texto) = cronometro { decodificarParakeet(recP, seg) }
                val (msH, _) = cronometro {
                    val s = huella.createStream(); s.acceptWaveform(seg, SR); s.inputFinished()
                    val v = if (huella.isReady(s)) huella.compute(s) else FloatArray(0); s.release(); v
                }
                val idioma = idiomaDeTexto(texto)
                synchronized(rtfP) { rtfP.add(ms / 1000.0 / dur); idiomaP[1]++; if (idioma == verdad) idiomaP[0]++ }
                linea("frase", JSONObject().put("segundos", dur).put("parakeet_ms", ms).put("rtf", ms / 1000.0 / dur)
                    .put("huella_ms", msH).put("cola", cola.size).put("verdad", verdad).put("idioma", idioma).put("texto", texto))
            }
        }, "refinado")

        var fallo: Throwable? = null
        val hiloD = Thread({
            try {
                // los hilos de ONNX Runtime heredan la prioridad del que crea el modelo: se crea aquí dentro
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val directo: Directo = when (motor) {
                    "nemotron" -> DirectoNemotron(hilosDirecto)
                    "kroko-es" -> DirectoKrokoEs(hilosDirecto)
                    "kroko-es-nuevo" -> DirectoKrokoEs(hilosDirecto, nuevo = true)
                    "kroko2" -> DirectoKroko(hilosDirecto, paralelo = true)
                    else -> DirectoKroko(hilosDirecto)
                }
                linea("cargado", JSONObject().put("motor", motor).put("rss_modelos_mb", rssMb() - rss0).put("movil", movil()))
                hiloP.start()
                val ventana = ArrayList<Double>(); val porMinuto = ArrayList<Double>()
                val temperaturas = ArrayList<Double>()
                val idiomaTotal = IntArray(2)
                var aciertos = 0; var frasesDirecto = 0; var aciertosMin = 0; var frasesMin = 0
                var pos = 0; var k = 0L; var tarde = 0; var alimentado = false; var textoUltimo = ""
                val inicio = System.nanoTime()
                var siguienteResumen = inicio + 10_000_000_000L; var minutoActual = 0
                while (true) {
                    val a = System.nanoTime()
                    var restante = trozo
                    while (restante > 0) {
                        // ¿estamos justo en un corte? empieza frase → se cierra la anterior; acaba frase → al refinado
                        val i0 = inicios.indexOf(pos)
                        if (i0 >= 0 && alimentado) {
                            val i = (i0 - 1 + frases.size) % frases.size
                            val r = directo.cerrarFrase(idiomas[i])
                            frasesDirecto++; frasesMin++
                            if (r.optBoolean("acierta", false)) { aciertos++; aciertosMin++ }
                            textoUltimo = r.optString("texto") + (if (r.has("elegido")) "  [${r.getString("elegido")}]" else "")
                            linea("directo", r)
                        }
                        val f0 = fines.indexOf(pos)
                        if (f0 >= 0 && alimentado) cola.put(frases[f0] to idiomas[f0])
                        val siguiente = cortes.firstOrNull { it > pos } ?: largo
                        val n = minOf(restante, siguiente - pos)
                        directo.meter(bucle.copyOfRange(pos, pos + n))
                        alimentado = true
                        pos = (pos + n) % largo; restante -= n
                    }
                    val msTrozo = (System.nanoTime() - a) / 1e6
                    ventana.add(msTrozo); porMinuto.add(msTrozo)
                    k++
                    val espera = inicio + k * trozoNs - System.nanoTime()
                    if (espera > 0) Thread.sleep(espera / 1_000_000, (espera % 1_000_000).toInt()) else tarde++
                    val ahora = System.nanoTime()
                    if (ahora >= siguienteResumen) {
                        linea("resumen", JSONObject().put("seg", (ahora - inicio) / 1e9)
                            .put("trozo_p50", pct(ventana, 50.0)).put("trozo_p95", pct(ventana, 95.0)).put("trozo_max", ventana.maxOrNull() ?: 0.0)
                            .put("tarde", tarde).put("cola", cola.size).put("texto", textoUltimo).put("movil", movil()))
                        pintar("Ritmo ($motor): ${fmt((ahora - inicio) / 60e9, 1)} min · trozo p95 ${fmt(pct(ventana, 95.0), 0)} ms · máx ${fmt(ventana.maxOrNull() ?: 0.0, 0)} ms\n$textoUltimo")
                        ventana.clear(); siguienteResumen += 10_000_000_000L
                    }
                    val minuto = ((ahora - inicio) / 60_000_000_000L).toInt()
                    if (minuto > minutoActual) {
                        val m = movil()
                        temperaturas.add(m.getDouble("bateria_c"))
                        val (rtf, idP) = synchronized(rtfP) { (rtfP.toList() to idiomaP.copyOf()).also { rtfP.clear(); idiomaP.fill(0) } }
                        idiomaTotal[0] += idP[0]; idiomaTotal[1] += idP[1]
                        val p95 = pct(porMinuto, 95.0); val max = porMinuto.maxOrNull() ?: 0.0; val p95P = pct(rtf, 95.0)
                        linea("minuto", JSONObject().put("minuto", minuto).put("trozos", porMinuto.size)
                            .put("trozo_p50", pct(porMinuto, 50.0)).put("trozo_p95", p95).put("trozo_max", max)
                            .put("frases_refinadas", rtf.size).put("parakeet_rtf_p95", p95P).put("parakeet_rtf_max", rtf.maxOrNull() ?: 0.0)
                            .put("idioma_aciertos", aciertosMin).put("idioma_frases", frasesMin)
                            .put("idioma_parakeet_aciertos", idP[0]).put("idioma_parakeet_frases", idP[1])
                            .put("cola", cola.size).put("tarde", tarde).put("movil", m))
                        val estable = temperaturas.size >= 4 && temperaturas.last() - temperaturas[temperaturas.size - 4] <= 0.3
                        val acabar = minuto >= maxMin || (hastaEstable && minuto >= minMin && estable)
                        if (acabar) {
                            val pasa = p95 < trozoMs / 2.0 && max < trozoMs && p95P < 0.5
                            linea("veredicto", JSONObject().put("pasa", pasa).put("minuto", minuto).put("temperatura_estable", estable)
                                .put("idioma_aciertos", aciertos).put("idioma_frases", frasesDirecto)
                                .put("idioma_parakeet_aciertos", idiomaTotal[0]).put("idioma_parakeet_frases", idiomaTotal[1])
                                .put("criterio", "último minuto: trozo p95 < ${trozoMs / 2} ms, máx < $trozoMs ms, Parakeet RTF p95 < 0,5"))
                            break
                        }
                        porMinuto.clear(); aciertosMin = 0; frasesMin = 0; minutoActual = minuto
                    }
                }
                directo.soltar()
            } catch (t: Throwable) { fallo = t }
        }, "directo")
        hiloD.start(); hiloD.join()
        seguir.set(false)
        hiloP.join(30_000)   // si no llegó a arrancar, vuelve al momento
        recP.release(); huella.release()
        fallo?.let { throw it }
    }

    // ---------------------------------------------------------------- escucha (audio del portátil, fase 3)

    /**
     * Escucha (fase 3): el audio llega del portátil (enviar_audio.exe, por «adb forward» a un socket local que solo
     * acepta a adb) y se transcribe como lo hace la app: Silero corta las frases, el Kroko-es las escribe en directo,
     * Parakeet las refina, CAM++ dice quién habla y el idioma sale del texto de Parakeet. El código es el de Voz.kt,
     * el mismo que usa la pestaña Transcripción (desde el 7-12, antes estaba aquí).
     * El tiempo es el del audio (muestras recibidas), no el reloj del móvil.
     * Criterio (fijado antes de probar, 7-12): carga del directo (cálculo / audio) < 0,5 cada minuto; retraso sobre el
     * mínimo con p95 < 0,5 s y sin crecer; Parakeet RTF p95 < 0,5.
     *
     *   adb forward tcp:28650 localabstract:note10mando_audio
     *   am start -n es.note10.mando/.MedicionActivity          (la pantalla delante, para no ir a núcleos pequeños)
     *   am start-foreground-service -n es.note10.mando/.MedicionService --es prueba escucha [--ef silencioMin 1.0 ...]
     *   enviar_audio.exe 28650 proceso <pid> 600 grabacion.wav   (o: sistema 600 / ficheros 0 grabacion.wav)
     */
    private fun escucha(hilos: Int, hilosP: Int, umbralVad: Float, silencioMin: Float, vozMax: Float, umbralVoz: Float,
                        minHuella: Float, relleno: Float, esperaSeg: Int, maxMin: Int, minParakeet: Float) {
        pintar("Cargando los modelos…")
        val rss0 = rssMb()
        val cola = LinkedBlockingQueue<Frase>()
        val seguir = AtomicBoolean(true)
        val rtfP = ArrayList<Double>()                     // RTF de Parakeet del minuto en curso (synchronized)
        val t0 = AtomicLong(0)                             // nanoTime de la muestra 0
        val ultimoRefinado = AtomicReference("")
        val recP = parakeet(hilosP)
        val huella = Voz.huella(campp)
        val refinador = Refinador(recP, huella, umbralVoz, minHuella)
        val hiloP = Thread({
            while (seguir.get() || cola.isNotEmpty()) {
                val f = cola.poll(200, TimeUnit.MILLISECONDS) ?: continue
                val dur = f.muestras.size / SR.toDouble()
                val r = refinador.refinar(f)
                val cosenos = JSONArray().also { a -> r.cosenos.forEach { a.put(Math.round(it * 1000) / 1000.0) } }
                val inicioS = f.inicio / SR.toDouble()
                val retraso = (System.nanoTime() - t0.get()) / 1e9 - (inicioS + dur)
                synchronized(rtfP) { rtfP.add(r.ms / 1000.0 / dur) }
                linea("frase", JSONObject().put("inicio", inicioS).put("segundos", dur).put("parakeet_ms", r.ms)
                    .put("rtf", r.ms / 1000.0 / dur).put("huella_ms", r.msHuella).put("hablante", r.hablante).put("cosenos", cosenos)
                    .put("idioma", r.idioma).put("retraso_texto", retraso).put("cola", cola.size).put("cierre_ms", f.cierreMs)
                    .put("directo", f.directo).put("texto", r.texto))
                ultimoRefinado.set("[${if (r.hablante >= 0) "H${r.hablante + 1}" else "?"} · ${r.idioma}] ${r.texto}")
            }
        }, "refinado")

        var fallo: Throwable? = null
        val hiloD = Thread({
            var servidor: LocalServerSocket? = null
            var conexion: LocalSocket? = null
            try {
                // los hilos de ONNX Runtime heredan la prioridad del que crea el modelo: se crea aquí dentro
                Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
                val rec = kroko(dKes, hilos)
                val vad = Voz.silero(silero, umbralVad, silencioMin, vozMax)
                linea("cargado", JSONObject().put("rss_modelos_mb", rssMb() - rss0).put("movil", movil()))
                hiloP.start()
                servidor = LocalServerSocket("note10mando_audio")
                pintar("Esperando el audio del portátil…")
                conexion = Voz.aceptarDeAdb(servidor, "note10mando_audio", esperaSeg * 1000L, alRechazar = {
                    linea("rechazado", JSONObject().put("uid", it))
                }) ?: throw IllegalStateException("no llegó audio del portátil en $esperaSeg s")
                linea("conectado", JSONObject().put("uid", conexion.peerCredentials.uid))
                val lector = LectorAudio(DataInputStream(BufferedInputStream(conexion.inputStream, 1 shl 16)))
                lector.leerCabecera()
                var frasesMin = 0
                // minParakeet > 0: se juntan las frases cortas seguidas hasta minParakeet segundos (ver Juntador)
                val juntador = Juntador(minParakeet) { cola.put(it) }
                val oido = Oido(rec, vad, relleno) { f -> frasesMin++; juntador.anadir(f) }
                val retrasos = ArrayList<Double>(); var retrasoBase = Double.MAX_VALUE
                var minuto = 0; var siguienteMinuto = 60L * SR; var siguientePintado = 0L
                val limite = maxMin * 60L * SR
                fun minutoLinea(parcial: Boolean) {
                    val rtf = synchronized(rtfP) { rtfP.toList().also { rtfP.clear() } }
                    val audioS = if (parcial) (lector.recibidas - minuto * 60L * SR) / SR.toDouble() else 60.0
                    linea("minuto", JSONObject().put("minuto", minuto + 1).put("parcial", parcial).put("audio_s", audioS)
                        .put("carga", if (audioS > 0) oido.calculoNs / 1e9 / audioS else 0.0)
                        .put("ventana_p95", pct(oido.msVentanas, 95.0)).put("ventana_max", oido.msVentanas.maxOrNull() ?: 0.0)
                        .put("cierre_p95", pct(oido.cierres, 95.0)).put("cierre_max", oido.cierres.maxOrNull() ?: 0.0)
                        .put("retraso_p50", pct(retrasos, 50.0) - retrasoBase).put("retraso_p95", pct(retrasos, 95.0) - retrasoBase)
                        .put("retraso_max", (retrasos.maxOrNull() ?: 0.0) - retrasoBase).put("retraso_base", retrasoBase)
                        .put("frases", frasesMin).put("parakeet_rtf_p95", pct(rtf, 95.0)).put("parakeet_rtf_max", rtf.maxOrNull() ?: 0.0)
                        .put("cola", cola.size).put("huecos", lector.huecos).put("movil", movil()))
                    oido.msVentanas.clear(); oido.cierres.clear(); oido.calculoNs = 0; retrasos.clear(); frasesMin = 0
                }
                while (true) {
                    val r = lector.siguiente({ oido.meter(it) })
                    if (r < 0) break
                    if (t0.get() == 0L) t0.set(lector.t0)
                    if (r == 0) continue
                    // sin voz en curso y 1,5 s desde la última frase guardada: va lo que haya (si alguien habla, se espera)
                    juntador.tick(oido.procesadas, oido.hayVoz())
                    val retraso = (System.nanoTime() - t0.get()) / 1e9 - oido.procesadas / SR.toDouble()
                    retrasos.add(retraso); if (retraso < retrasoBase) retrasoBase = retraso
                    val ahora = System.nanoTime()
                    if (ahora >= siguientePintado) {
                        pintar("Escuchando · ${fmt(lector.recibidas / SR / 60.0, 1)} min · retraso ${fmt(retraso - retrasoBase, 2)} s\n\n" +
                            "En directo: ${oido.parcial()}\n\n${ultimoRefinado.get()}")
                        siguientePintado = ahora + 300_000_000L
                    }
                    if (lector.recibidas >= siguienteMinuto) { minutoLinea(false); minuto++; siguienteMinuto += 60L * SR }
                    if (lector.recibidas >= limite) break
                }
                oido.acabar()
                juntador.vaciar()
                if (lector.recibidas > minuto * 60L * SR) minutoLinea(true)
                linea("audio_fin", JSONObject().put("segundos", lector.recibidas / SR.toDouble()).put("huecos", lector.huecos)
                    .put("hueco_s", lector.huecoMuestras / SR.toDouble()).put("solapes", lector.solapes))
                vad.release(); rec.release()
            } catch (t: Throwable) { fallo = t } finally {
                runCatching { conexion?.close() }; runCatching { servidor?.close() }
            }
        }, "directo")
        hiloD.start(); hiloD.join()
        seguir.set(false)
        pintar("Terminando el refinado…")
        hiloP.join(300_000)
        linea("resumen", JSONObject().put("hablantes", refinador.hablantes).put("cola_restante", cola.size))
        recP.release(); huella.release()
        fallo?.let { throw it }
    }

    // ---------------------------------------------------------------- modelos

    private fun nemotron(hilos: Int) = OnlineRecognizer(
        config = OnlineRecognizerConfig(
            featConfig = FeatureConfig(),   // los modelos NeMo traen su tamaño de rasgos en los metadatos (como el ejemplo oficial)
            modelConfig = OnlineModelConfig(
                transducer = OnlineTransducerModelConfig(
                    encoder = File(dN, "encoder.int8.onnx").absolutePath,
                    decoder = File(dN, "decoder.int8.onnx").absolutePath,
                    joiner = File(dN, "joiner.int8.onnx").absolutePath,
                ),
                tokens = File(dN, "tokens.txt").absolutePath,
                numThreads = hilos,
            ),
            enableEndpoint = false,
        )
    )

    // Kroko, Parakeet y el idioma: los mismos de la app (Voz.kt)
    private fun kroko(dir: File, hilos: Int) = Voz.kroko(dir, hilos)
    private fun parakeet(hilos: Int) = Voz.parakeet(dP, hilos)
    private fun decodificarParakeet(rec: OfflineRecognizer, audio: FloatArray) = Voz.decodificarParakeet(rec, audio)
    private fun idiomaDeTexto(t: String, anterior: String = "es") = Voz.idiomaDeTexto(t, anterior)

    private fun decodificarStreaming(rec: OnlineRecognizer, audio: FloatArray, idioma: String?): OnlineRecognizerResult {
        val s: OnlineStream = rec.createStream()
        if (idioma != null) s.setOption("language", idioma)
        s.acceptWaveform(audio, SR)
        s.acceptWaveform(FloatArray(SR), SR)   // 1 s de silencio para vaciar el último trozo
        s.inputFinished()
        while (rec.isReady(s)) rec.decode(s)
        val r = rec.getResult(s)
        s.release()
        return r
    }

    /** Media de la probabilidad (logarítmica) de los tokens: más alta = el modelo está más seguro. */
    private fun confianza(r: OnlineRecognizerResult): Double =
        if (r.ysProbs.isEmpty()) -99.0 else r.ysProbs.average()

    /** es y en de los paquetes, y los dos seguidos (cambio de idioma a mitad). */
    private fun audiosPrueba(): LinkedHashMap<String, FloatArray> {
        // vienen a 22 050 y 24 000 Hz: se pasan a 16 kHz una vez, para que los tiempos cuadren con el directo
        val es = WaveReader.readWave(File(dP, "test_wavs/es.wav").absolutePath).let { a16k(it.samples, it.sampleRate) }
        val en = WaveReader.readWave(File(dP, "test_wavs/en.wav").absolutePath).let { a16k(it.samples, it.sampleRate) }
        val mezcla = FloatArray(es.size + SR / 2 + en.size)
        es.copyInto(mezcla, 0); en.copyInto(mezcla, es.size + SR / 2)
        return linkedMapOf("es" to es, "en" to en, "es+en" to mezcla)
    }

    /** Cambio de frecuencia con sinc enventanada (Hann, 16 cruces por cero), filtrada al 90 % del Nyquist de 16 kHz. */
    private fun a16k(x: FloatArray, de: Int): FloatArray {
        if (de == SR) return x
        val razon = SR.toDouble() / de
        val corte = 0.9 * minOf(1.0, razon)
        val ancho = (16 / corte).toInt()
        val n = (x.size * razon).toInt()
        return FloatArray(n) { i ->
            val t = i / razon
            val c = t.toInt()
            var acc = 0.0
            for (j in (c - ancho)..(c + ancho)) {
                if (j < 0 || j >= x.size) continue
                val d = t - j
                val arg = Math.PI * corte * d
                val sinc = if (kotlin.math.abs(d) < 1e-9) 1.0 else kotlin.math.sin(arg) / arg
                val w = 0.5 + 0.5 * kotlin.math.cos(Math.PI * d / (ancho + 1))
                acc += x[j] * corte * sinc * w
            }
            acc.toFloat()
        }
    }

    // ---------------------------------------------------------------- estado del móvil y registro

    private fun movil(): JSONObject {
        val pm = ctx.getSystemService(PowerManager::class.java)
        val km = ctx.getSystemService(KeyguardManager::class.java)
        val am = ctx.getSystemService(ActivityManager::class.java)
        val mi = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val bat = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val mhz = JSONArray()
        for (c in 0..7) mhz.put(leer("/sys/devices/system/cpu/cpu$c/cpufreq/scaling_cur_freq")?.trim()?.toLongOrNull()?.div(1000) ?: -1)
        return JSONObject()
            .put("cpuset", leer("/proc/self/cpuset")?.trim() ?: "?")
            .put("pantalla", pm.isInteractive).put("bloqueado", km.isKeyguardLocked).put("seguro", km.isDeviceSecure)
            .put("reanudada", reanudada)
            .put("bateria_c", (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0) / 10.0)
            .put("bateria_pct", bat?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1)
            .put("termico", pm.currentThermalStatus)
            .put("margen_termico", pm.getThermalHeadroom(0).let { if (it.isNaN()) -1.0 else it.toDouble() })
            .put("rss_mb", rssMb()).put("ram_libre_mb", mi.availMem / 1048576).put("cpu_mhz", mhz)
    }

    private fun rssMb(): Long = leer("/proc/self/status")?.lineSequence()?.firstOrNull { it.startsWith("VmRSS:") }
        ?.filter { it.isDigit() }?.toLongOrNull()?.div(1024) ?: -1

    private fun leer(ruta: String): String? = runCatching { File(ruta).readText() }.getOrNull()

    private fun abrirRegistro(prueba: String) {
        val dir = File(ctx.getExternalFilesDir(null), "medicion").apply { mkdirs() }
        val fecha = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date())
        registro = FileWriter(File(dir, "$prueba-$fecha.jsonl"), true)
    }

    private fun linea(tipo: String, o: JSONObject) {
        o.put("tipo", tipo).put("hora", SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date()))
        val texto = o.toString()
        synchronized(this) { registro.write(texto); registro.write("\n"); registro.flush() }
        Log.i(TAG, texto)
    }

    private fun pintar(t: String) { principal.post { estado.value = t } }

    private fun extrasJson(b: Bundle): JSONObject {
        val o = JSONObject()
        b.keySet().forEach { k -> @Suppress("DEPRECATION") o.put(k, b.get(k).toString()) }
        return o
    }

    private fun base(modelo: String, hilos: Int, audio: String, a: FloatArray, ms: Long) = JSONObject()
        .put("modelo", modelo).put("hilos", hilos).put("audio", audio).put("segundos", a.size / SR.toDouble())
        .put("ms", ms).put("rtf", ms / 1000.0 / (a.size / SR.toDouble())).put("rss_mb", rssMb())

    private inline fun <T> cronometro(f: () -> T): Pair<Long, T> {
        val a = SystemClock.elapsedRealtimeNanos()
        val r = f()
        return ((SystemClock.elapsedRealtimeNanos() - a) / 1_000_000) to r
    }

    private fun pct(v: List<Double>, p: Double): Double {
        if (v.isEmpty()) return 0.0
        val s = v.sorted()
        return s[((p / 100.0) * (s.size - 1)).toInt().coerceIn(0, s.size - 1)]
    }

    private fun primeros(t: Array<String>, n: Int) = t.take(n).joinToString(" ")
    private fun fmt(x: Double, d: Int) = String.format(Locale.ROOT, "%.${d}f", x)
}
