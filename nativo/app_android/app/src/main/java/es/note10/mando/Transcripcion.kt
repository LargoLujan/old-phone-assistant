package es.note10.mando

import android.content.Context
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Lo que enseña la pestaña Transcripción. Lo cambia TranscripcionService, siempre desde el hilo principal.
 * Cada frase sale primero como la escribe el directo (provisional) y luego se cambia por la buena (Parakeet), con
 * quién habla y en qué idioma.
 */
object Transcripcion {
    enum class Fase { PARADA, CARGANDO, ESPERANDO, ESCUCHANDO, TERMINANDO }

    class Linea(val ids: List<Int>, val inicio: Double, val fin: Double, val texto: String, val directo: String,
                val hablante: Int, val idioma: String, val refinada: Boolean)

    val ORIGENES = listOf("navegador" to "Navegador", "teams" to "Teams", "sistema" to "Todo")
    fun nombreOrigen(id: String) = ORIGENES.firstOrNull { it.first == id }?.second ?: id

    val fase = mutableStateOf(Fase.PARADA)
    val origen = mutableStateOf("navegador")
    val lineas = mutableStateListOf<Linea>()
    val parcial = mutableStateOf("")
    val segundos = mutableDoubleStateOf(0.0)
    val hablantes = mutableIntStateOf(0)
    /** Por qué paró, si no fue porque el usuario pulsó Parar (o por qué no pudo empezar). */
    val mensaje = mutableStateOf<String?>(null)
    /** Fichero de la última sesión guardada. */
    val guardada = mutableStateOf<String?>(null)
    /** Sube cada vez que se guarda algo, para que el historial se vuelva a leer. */
    val cambiosHistorial = mutableIntStateOf(0)
    /** Medidores en directo (dBFS, medio de los últimos 0,25 s) y si llega el canal del micrófono («Yo»). */
    val nivelResto = mutableFloatStateOf(-120f)
    val nivelYo = mutableFloatStateOf(-120f)
    val conMicro = mutableStateOf(false)
    /** El micrófono que usa el portátil para «Yo» (lo dice el puente al empezar). */
    val microNombre = mutableStateOf("")
    /** El micrófono de «Yo» no da nada de sonido (ni el ruido de fondo): Windows lo tiene silenciado o es el que no es. */
    val microMudo = mutableStateOf(false)
    /** La prueba de turnos pedida por adb (solo depuración): empieza en cuanto el portátil esté conectado. */
    val pruebaPendiente = mutableStateOf(false)
    /** Una prueba por adb cambió grabar/guardar solo en memoria; al acabar la sesión se vuelven a leer los guardados. */
    var ajustesDePrueba = false

    /** Ajustes (se guardan en el móvil). Grabar está apagado de serie: cuál usar en cada clase lo decide el usuario. */
    val grabarYo = mutableStateOf(false)
    val grabarTodo = mutableStateOf(false)
    /** Al parar, se guarda en la carpeta del PC sin preguntar (si no, se envía con «Enviar al PC» desde Guardadas). */
    val guardarSolo = mutableStateOf(false)

    fun cargar(ctx: Context) {
        val p = Perfiles.prefs(ctx, "transcripcion")
        grabarYo.value = p.getBoolean("grabar_yo", false); grabarTodo.value = p.getBoolean("grabar_todo", false)
        guardarSolo.value = p.getBoolean("guardar_solo", false)
    }

    fun guardarAjustes(ctx: Context) {
        Perfiles.prefs(ctx, "transcripcion").edit().putBoolean("grabar_yo", grabarYo.value)
            .putBoolean("grabar_todo", grabarTodo.value).putBoolean("guardar_solo", guardarSolo.value).apply()
    }

    fun dir(ctx: Context): File = ctx.getExternalFilesDir("transcripciones") ?: File(ctx.filesDir, "transcripciones")

    /** Pone la línea buena en lugar de las provisionales que lleva dentro, en su sitio por tiempo. */
    fun reemplazar(l: Linea) {
        val ids = l.ids.toSet()
        lineas.removeAll { v -> v.ids.any { it in ids } }
        var i = lineas.size
        while (i > 0 && lineas[i - 1].inicio > l.inicio) i--
        lineas.add(i, l)
    }

    fun quitar(ids: List<Int>) { val s = ids.toSet(); lineas.removeAll { v -> v.ids.any { it in s } } }
}

/**
 * Una sesión: JSON en files/transcripciones/aaaammdd-hhmmss.json, con la fecha y hora de inicio y fin, la duración
 * (del audio recibido), de dónde salió el sonido y las frases (inicio y fin en segundos desde el principio, quién
 * habla, idioma, el texto bueno y el del directo). Se guarda cada minuto y al terminar.
 */
class Sesion(val origen: String, val inicioMs: Long) {
    private val frases = JSONArray()
    private val voces = HashSet<Int>()
    /** El micrófono que fue «Yo» (vacío si no llegó el canal del micro). */
    @Volatile var micro = ""
    val nombre: String = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(Date(inicioMs)) + ".json"
    val vacia get() = frases.length() == 0

    fun anadir(inicio: Double, fin: Double, hablante: Int, idioma: String, texto: String, directo: String) {
        frases.put(JSONObject().put("inicio", r2(inicio)).put("fin", r2(fin)).put("hablante", hablante).put("idioma", idioma)
            .put("texto", texto).put("directo", directo))
        if (hablante >= 0) voces.add(hablante)
    }

    fun guardar(dir: File, audioS: Double) {
        dir.mkdirs()
        val o = JSONObject().put("version", 1).put("inicio", iso(inicioMs)).put("fin", iso(System.currentTimeMillis()))
            .put("duracion_s", r2(audioS)).put("origen", origen).put("hablantes", voces.size).put("frases", frases)
        if (micro.isNotEmpty()) o.put("micro", micro)
        val tmp = File(dir, "$nombre.tmp")
        tmp.writeText(o.toString(1))
        if (!tmp.renameTo(File(dir, nombre))) { File(dir, nombre).delete(); tmp.renameTo(File(dir, nombre)) }
    }

    companion object {
        fun iso(ms: Long): String = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).format(Date(ms))
        private fun r2(x: Double) = Math.round(x * 100) / 100.0
    }
}

/** Las sesiones guardadas, de la más nueva a la más vieja. */
object Historial {
    class Resumen(val fichero: File, val inicio: Date?, val duracionS: Double, val origen: String, val frases: Int,
                  val hablantes: Int, val primeras: String, val conYo: Boolean = false)

    private val formato = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT)

    fun listar(dir: File): List<Resumen> =
        (dir.listFiles { f -> f.isFile && f.name.endsWith(".json") } ?: emptyArray())
            .sortedByDescending { it.name }
            .mapNotNull { f ->
                runCatching {
                    val o = JSONObject(f.readText())
                    val fr = o.optJSONArray("frases") ?: JSONArray()
                    val primeras = buildString {
                        for (i in 0 until fr.length()) { if (length > 140) break; append(fr.getJSONObject(i).optString("texto")).append(' ') }
                    }.trim()
                    Resumen(f, runCatching { formato.parse(o.optString("inicio")) }.getOrNull(), o.optDouble("duracion_s", 0.0),
                        o.optString("origen"), fr.length(), o.optInt("hablantes"), primeras,
                        (0 until fr.length()).any { fr.getJSONObject(it).optInt("hablante", -1) == Refinador.YO })
                }.getOrNull()
            }

    fun lineas(f: File): Pair<JSONObject, List<Transcripcion.Linea>>? = runCatching {
        val o = JSONObject(f.readText())
        val fr = o.optJSONArray("frases") ?: JSONArray()
        o to (0 until fr.length()).map { i ->
            val x = fr.getJSONObject(i)
            Transcripcion.Linea(listOf(i), x.optDouble("inicio"), x.optDouble("fin"), x.optString("texto"), x.optString("directo"),
                x.optInt("hablante", -1), x.optString("idioma"), true)
        }
    }.getOrNull()
}

/**
 * La transcripción en texto (.md) para el PC (0.3.0): «Yo»/«Voz N», hora e idioma en cada frase, que es lo que mejor
 * sirve para analizarla después (por ejemplo, el inglés hablado). La cabecera de la orden lleva el idioma que más se habló, la hora de
 * inicio y la duración: con eso y el contexto el puente pone el nombre del fichero.
 */
object Exportar {
    private val VACIAS = setOf(
        // castellano
        "que", "para", "como", "pero", "porque", "cuando", "donde", "desde", "hasta", "sobre", "entre", "también", "este",
        "esta", "estos", "estas", "esto", "ese", "esa", "eso", "aquí", "ahora", "entonces", "bueno", "vale", "pues", "tiene",
        "tienes", "tengo", "puedes", "puede", "hacer", "estoy", "está", "están", "vamos", "muy", "más", "menos", "todo",
        "todos", "nada", "algo", "creo", "decir", "dice", "sabes", "claro", "mucho", "mucha", "otra", "otro", "bien",
        // inglés
        "the", "that", "this", "with", "have", "from", "they", "what", "about", "would", "there", "their", "which", "could",
        "should", "really", "think", "know", "going", "because", "yeah", "okay", "right", "well", "like", "just", "very",
        "some", "something", "maybe", "been", "were", "your", "when", "then", "them", "these", "those", "into", "than",
        "only", "also", "more", "much", "other", "where", "here", "thank", "thanks", "sorry", "great", "good", "doing")

    private fun frases(o: JSONObject): List<JSONObject> {
        val a = o.optJSONArray("frases") ?: return emptyList()
        return (0 until a.length()).map { a.getJSONObject(it) }
    }

    private fun dur(f: JSONObject) = (f.optDouble("fin") - f.optDouble("inicio")).coerceAtLeast(0.0)

    /** «en», «es» o «en_es» (los dos, el que más primero) según el tiempo hablado en cada idioma. */
    fun idioma(o: JSONObject): String {
        val t = HashMap<String, Double>()
        for (f in frases(o)) { val i = f.optString("idioma"); if (i.length == 2) t[i] = (t[i] ?: 0.0) + dur(f) }
        val orden = t.entries.sortedByDescending { it.value }
        val total = t.values.sum()
        if (orden.isEmpty() || total <= 0) return "es"
        return if (orden.size == 1 || orden[0].value / total >= 0.8) orden[0].key else "${orden[0].key}_${orden[1].key}"
    }

    fun palabrasClave(o: JSONObject): List<String> {
        val c = HashMap<String, Int>()
        for (f in frases(o)) for (w in f.optString("texto").lowercase().split(Regex("[^\\p{L}]+")))
            if (w.length >= 5 && w !in VACIAS) c[w] = (c[w] ?: 0) + 1
        return c.entries.filter { it.value >= 2 }.sortedByDescending { it.value }.take(3).map { it.key }
    }

    private fun reloj(s: Double): String {
        val t = s.toLong(); return String.format(Locale.ROOT, "%02d:%02d:%02d", t / 3600, (t % 3600) / 60, t % 60)
    }

    private fun quien(h: Int) = if (h == Refinador.YO) "Yo" else if (h >= 0) "Voz ${h + 1}" else "Voz ?"

    private fun duracion(s: Double): String {
        val min = Math.round(s / 60.0)
        return if (s < 60) "${s.toInt()} s" else if (min < 60) "$min min" else "${min / 60} h ${min % 60} min"
    }

    fun md(o: JSONObject): String {
        val fr = frases(o)
        val ini = runCatching { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).parse(o.optString("inicio")) }.getOrNull()
        val fin = o.optString("fin").substringAfter('T').take(5)
        val es = Locale.forLanguageTag("es-ES")
        val sb = StringBuilder()
        sb.append("# Transcripción · ")
        sb.append(ini?.let { SimpleDateFormat("EEEE d 'de' MMMM 'de' yyyy · HH:mm", es).format(it) } ?: o.optString("inicio"))
        if (fin.isNotEmpty()) sb.append("–").append(fin)
        sb.append("\n\n")
        sb.append("- Duración: ").append(duracion(o.optDouble("duracion_s", 0.0))).append('\n')
        val micro = o.optString("micro")
        sb.append("- Sonido: ").append(Transcripcion.nombreOrigen(o.optString("origen")))
        if (micro.isNotEmpty()) sb.append(" · «Yo» = ").append(if (micro == "sí") "el micrófono del portátil" else micro)
        sb.append('\n')
        val porIdioma = fr.groupBy { it.optString("idioma") }.filterKeys { it.isNotEmpty() }.mapValues { e -> e.value.sumOf { dur(it) } }
        val totalI = porIdioma.values.sum()
        if (totalI > 0) sb.append("- Idiomas (por tiempo hablado): ").append(porIdioma.entries.sortedByDescending { it.value }
            .joinToString(", ") { "${it.key.uppercase()} ${Math.round(it.value * 100 / totalI)} %" }).append('\n')
        sb.append("- Quién habla: ")
        sb.append(if (micro.isNotEmpty()) "«Yo» es quien usa el portátil (su micrófono, seguro); «Voz 1», «Voz 2»… son los demás, separados por la voz (puede equivocarse)."
                  else "«Voz 1», «Voz 2»… separadas por la voz (puede equivocarse); sin micrófono no se sabe cuál es quien usa el portátil.")
        sb.append('\n')
        val porQuien = fr.groupBy { it.optInt("hablante", -1) }.mapValues { e -> e.value.sumOf { dur(it) } }
        if (porQuien.isNotEmpty()) sb.append("- Tiempo hablado: ").append(porQuien.entries.sortedWith(compareBy({ it.key != Refinador.YO }, { it.key }))
            .joinToString(" · ") { "${quien(it.key)} ${duracion(it.value)}" }).append('\n')
        val pc = palabrasClave(o)
        if (pc.isNotEmpty()) sb.append("- Palabras clave: ").append(pc.joinToString(", ")).append('\n')
        sb.append('\n')
        for (f in fr) {
            val i = f.optString("idioma")
            sb.append('[').append(reloj(f.optDouble("inicio"))).append("] ").append(quien(f.optInt("hablante", -1)))
            if (i.isNotEmpty()) sb.append(" (").append(i.uppercase()).append(')')
            sb.append(": ").append(f.optString("texto").trim()).append('\n')
        }
        return sb.toString()
    }

    /** La orden para el puente: «transcripcion <idioma> <aaaammddhhmmss> <segundos> <auto|preguntar>». */
    fun cabecera(o: JSONObject, auto: Boolean): String? {
        val ini = o.optString("inicio").filter { it.isDigit() }
        if (ini.length != 14) return null
        return "transcripcion ${idioma(o)} $ini ${Math.round(o.optDouble("duracion_s", 0.0))} ${if (auto) "auto" else "preguntar"}"
    }

    /** Manda una transcripción guardada al PC. Devuelve por qué no pudo, o null si salió. */
    fun alPc(f: File, auto: Boolean): String? {
        val o = runCatching { JSONObject(f.readText()) }.getOrNull() ?: return "No pude leer la transcripción"
        val c = cabecera(o, auto) ?: return "La transcripción no tiene fecha"
        return if (Enlace.enviar(c + "\n" + md(o))) null else "El portátil no está conectado"
    }
}
