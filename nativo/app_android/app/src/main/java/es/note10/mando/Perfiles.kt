package es.note10.mando

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Perfiles (0.6.0, el usuario 8-12): se tocan en la «M» del menú. Cada uno tiene nombre, foto o icono, el color del anillo y
 * sus propios ajustes (idioma, animaciones reducidas y los de transcripción). Todo se queda en el móvil: nada va al
 * portátil ni a los registros.
 *
 * Cómo se guardan: el perfil de siempre (id «0», «Yo» si no se le ha puesto nombre) sigue usando los ficheros de antes («app» y «transcripcion»),
 * así sus ajustes no se tocan; los demás usan «app_<id>» y «transcripcion_<id>». Un perfil nuevo empieza con los
 * ajustes de fábrica, con la grabación apagada, sin copiar nada del perfil en uso. La foto es una copia pequeña
 * (256×256) en la carpeta privada de la app.
 */
data class Perfil(val id: String, val nombre: String, val icono: String = "letra", val anillo: Int = 0, val fotoVer: Long = 0L) {
    val conFoto: Boolean get() = icono == "foto" && fotoVer > 0
    val inicial: String get() = nombre.trim().firstOrNull()?.uppercase() ?: "?"
}

object Perfiles {
    const val MAXIMO = 6
    const val POR_DEFECTO = "0"
    val lista = mutableStateListOf<Perfil>()
    val activoId = mutableStateOf(POR_DEFECTO)
    @Volatile private var cargado = false

    /** Los iconos que se pueden elegir, además de la inicial y la foto. */
    val glifos = listOf("estrella", "rayo", "corazon", "luna", "hoja", "nota", "cohete", "codigo")
    /** Los colores del anillo (el primero, el de siempre: cian y violeta). Sin rojo: es el de grabar y en vivo. */
    val anillos = listOf(
        Tema.acento to Tema.violeta,
        Color(0xFF2DD4BF) to Color(0xFF38BDF8),
        Color(0xFFFBBF24) to Color(0xFFF472B6),
        Color(0xFF4ADE80) to Color(0xFF2DD4BF),
        Color(0xFFF472B6) to Color(0xFF8B5CF6),
        Color(0xFF38BDF8) to Color(0xFF6366F1),
    )

    private fun meta(ctx: Context) = ctx.applicationContext.getSharedPreferences("perfiles", Context.MODE_PRIVATE)

    fun cargar(ctx: Context) {
        val m = meta(ctx)
        val leidos = runCatching {
            val a = JSONArray(m.getString("lista", "[]"))
            (0 until a.length()).map { i ->
                a.getJSONObject(i).let { o -> Perfil(o.getString("id"), o.getString("nombre"), o.optString("icono", "letra"), o.optInt("anillo", 0), o.optLong("foto", 0L)) }
            }
        }.getOrDefault(emptyList()).ifEmpty { listOf(Perfil(POR_DEFECTO, "Yo")) }
        lista.clear(); lista.addAll(leidos)
        activoId.value = m.getString("activo", POR_DEFECTO)?.takeIf { id -> leidos.any { it.id == id } } ?: leidos.first().id
        cargado = true
    }

    private fun guardar(ctx: Context) {
        val a = JSONArray()
        lista.forEach { p -> a.put(JSONObject().put("id", p.id).put("nombre", p.nombre).put("icono", p.icono).put("anillo", p.anillo).put("foto", p.fotoVer)) }
        meta(ctx).edit().putString("lista", a.toString()).putString("activo", activoId.value).apply()
    }

    fun activo(): Perfil = lista.firstOrNull { it.id == activoId.value } ?: lista.firstOrNull() ?: Perfil(POR_DEFECTO, "Yo")
    fun de(id: String): Perfil? = lista.firstOrNull { it.id == id }

    private fun fichero(base: String, id: String) = if (id == POR_DEFECTO) base else "${base}_$id"

    /** Los ajustes de un perfil: «app» (idioma, animaciones) o «transcripcion». Sin id, los del perfil en uso. */
    fun prefs(ctx: Context, base: String, id: String? = null): SharedPreferences {
        if (!cargado) synchronized(this) { if (!cargado) cargar(ctx) }
        return ctx.applicationContext.getSharedPreferences(fichero(base, id ?: activoId.value), Context.MODE_PRIVATE)
    }

    /** Vuelve a leer los ajustes del perfil en uso en toda la app. */
    fun aplicar(ctx: Context) { Pref.cargar(ctx); Idioma.cargar(ctx); Transcripcion.cargar(ctx) }

    fun nuevo(ctx: Context): Perfil? {
        if (lista.size >= MAXIMO) return null
        val id = System.currentTimeMillis().toString(36)
        var n = lista.size + 1
        while (lista.any { it.nombre == "Perfil $n" }) n++
        val p = Perfil(id, "Perfil $n", "letra", lista.size % anillos.size)
        lista.add(p); guardar(ctx)
        return p
    }

    fun cambiar(ctx: Context, p: Perfil) {
        val i = lista.indexOfFirst { it.id == p.id }
        if (i < 0) return
        lista[i] = p; guardar(ctx)
    }

    /** Pasa a usar otro perfil. No se deja con una transcripción en marcha (cambiaría lo que se graba a mitad). */
    fun usar(ctx: Context, id: String): Boolean {
        // la misma condición que la pantalla: también mientras carga o termina (el servicio aún no tiene su trabajo)
        if (TranscripcionService.activa || Transcripcion.fase.value != Transcripcion.Fase.PARADA || de(id) == null) return false
        activoId.value = id; guardar(ctx); aplicar(ctx)
        return true
    }

    /** Borra un perfil que no está en uso (el de siempre no se borra): su lista, sus ajustes y su foto. */
    fun borrar(ctx: Context, id: String): Boolean {
        if (id == POR_DEFECTO || id == activoId.value) return false
        if (!lista.removeAll { it.id == id }) return false
        guardar(ctx)
        ctx.deleteSharedPreferences(fichero("app", id)); ctx.deleteSharedPreferences(fichero("transcripcion", id))
        fotoFichero(ctx, id).delete()
        return true
    }

    fun fotoFichero(ctx: Context, id: String) = File(File(ctx.filesDir, "perfiles"), "$id.jpg")

    /**
     * Copia una imagen como foto del perfil: la lee reducida (sin cargarla entera), la gira según su EXIF, recorta el
     * centro en cuadrado y la guarda a 256×256. Bloquea: llamar fuera del hilo principal. Devuelve si salió bien.
     */
    fun importarFoto(ctx: Context, id: String, abrir: () -> java.io.InputStream?): Boolean = runCatching {
        val lim = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        // con inJustDecodeBounds, decodeStream devuelve null siempre: el tamaño queda en lim
        (abrir() ?: return false).use { BitmapFactory.decodeStream(it, null, lim) }
        if (lim.outWidth <= 0 || lim.outHeight <= 0) return false
        var muestra = 1
        while (min(lim.outWidth, lim.outHeight) / (muestra * 2) >= 256) muestra *= 2
        val bmp = abrir()?.use { BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = muestra }) } ?: return false
        val giro = runCatching {
            abrir()?.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                    ExifInterface.ORIENTATION_ROTATE_90, ExifInterface.ORIENTATION_TRANSPOSE -> 90f
                    ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                    ExifInterface.ORIENTATION_ROTATE_270, ExifInterface.ORIENTATION_TRANSVERSE -> 270f
                    else -> 0f
                }
            } ?: 0f
        }.getOrDefault(0f)
        val lado = min(bmp.width, bmp.height)
        val m = Matrix().apply { postRotate(giro); val e = 256f / lado; postScale(e, e) }
        val cuadrada = Bitmap.createBitmap(bmp, (bmp.width - lado) / 2, (bmp.height - lado) / 2, lado, lado, m, true)
        val destino = fotoFichero(ctx, id)
        destino.parentFile?.mkdirs()
        val tmp = File(destino.parentFile, "$id.tmp")
        tmp.outputStream().use { cuadrada.compress(Bitmap.CompressFormat.JPEG, 90, it) }
        if (cuadrada !== bmp) cuadrada.recycle()
        bmp.recycle()
        tmp.renameTo(destino)
    }.getOrDefault(false)

    fun quitarFoto(ctx: Context, id: String) {
        fotoFichero(ctx, id).delete()
        de(id)?.let { cambiar(ctx, it.copy(icono = "letra", fotoVer = 0L)) }
    }
}

/** La foto del perfil (se lee fuera del hilo principal y se vuelve a leer cuando cambia). */
@Composable
private fun fotoDe(p: Perfil): ImageBitmap? {
    if (!p.conFoto) return null
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val foto by produceState<ImageBitmap?>(null, p.id, p.fotoVer) {
        value = withContext(Dispatchers.IO) {
            runCatching { BitmapFactory.decodeFile(Perfiles.fotoFichero(ctx, p.id).path)?.asImageBitmap() }.getOrNull()
        }
    }
    return foto
}

/**
 * El avatar de un perfil: esfera de cristal con anillo de luz (su color), un brillo arriba a la izquierda que le da
 * volumen, y dentro la foto, el icono o la inicial.
 */
@Composable
fun Avatar(p: Perfil, tam: Dp, modifier: Modifier = Modifier) {
    val (c1, c2) = Perfiles.anillos[p.anillo.coerceIn(0, Perfiles.anillos.lastIndex)]
    val foto = fotoDe(p)
    Box(modifier.size(tam).drawWithCache {
        val r = size.minDimension / 2
        val fondo = Brush.radialGradient(listOf(Tema.tarjetaClara, Tema.tarjeta, Tema.fondoProfundo), Offset(r * 0.7f, r * 0.6f), r * 1.5f)
        val anillo = Brush.sweepGradient(listOf(c1, c2, c1), Offset(r, r))
        val grosor = (r * 0.1f).coerceIn(1.5f, 6f)
        onDrawWithContent {
            drawCircle(fondo, r)
            drawContent()
            drawCircle(anillo, r - grosor / 2, style = Stroke(grosor))
            // brillo de cristal: un arco claro arriba a la izquierda
            drawArc(Color.White.copy(alpha = 0.22f), 200f, 70f, false, Offset(r * 0.28f, r * 0.28f), Size(r * 1.44f, r * 1.44f),
                style = Stroke(grosor * 0.9f, cap = StrokeCap.Round))
        }
    }, contentAlignment = Alignment.Center) {
        when {
            foto != null -> Image(foto, null, Modifier.size(tam * 0.86f).clip(CircleShape), contentScale = ContentScale.Crop)
            p.icono in Perfiles.glifos -> Glifo(p.icono, c1, Modifier.size(tam * 0.5f))
            else -> Text(p.inicial, color = Tema.texto, fontSize = (tam.value * 0.46f).sp, fontWeight = FontWeight.Black)
        }
    }
}

@Composable
fun Glifo(nombre: String, color: Color, modifier: Modifier) { Canvas(modifier) { dibujarGlifo(nombre, color) } }

/** Los iconos de perfil, dibujados en código en una rejilla de 24×24 (como los de Iconos.kt). */
private fun DrawScope.dibujarGlifo(nombre: String, color: Color) {
    val k = size.minDimension / 24f
    val ox = (size.width - 24f * k) / 2f
    val oy = (size.height - 24f * k) / 2f
    fun p(x: Float, y: Float) = Offset(ox + x * k, oy + y * k)
    fun Path.m(x: Float, y: Float) = p(x, y).let { moveTo(it.x, it.y) }
    fun Path.l(x: Float, y: Float) = p(x, y).let { lineTo(it.x, it.y) }
    fun Path.c(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) {
        val a = p(x1, y1); val b = p(x2, y2); val d = p(x3, y3); cubicTo(a.x, a.y, b.x, b.y, d.x, d.y)
    }
    val trazo = Stroke(width = 2.4f * k, cap = StrokeCap.Round, join = StrokeJoin.Round)
    val hueco = Tema.tarjeta
    when (nombre) {
        "estrella" -> drawPath(Path().apply {
            for (i in 0 until 10) {
                val ang = Math.toRadians(-90.0 + i * 36.0); val rr = if (i % 2 == 0) 10.5f else 4.4f
                val x = 12f + rr * cos(ang).toFloat(); val y = 12.8f + rr * sin(ang).toFloat()
                if (i == 0) m(x, y) else l(x, y)
            }
            close()
        }, color)
        "rayo" -> drawPath(Path().apply { m(13.5f, 1.5f); l(4.5f, 13.5f); l(11f, 13.5f); l(9.5f, 22.5f); l(19.5f, 9.5f); l(13f, 9.5f); close() }, color)
        "corazon" -> drawPath(Path().apply {
            m(12f, 21f); c(5f, 16f, 2f, 12f, 2f, 8.3f); c(2f, 5.4f, 4.4f, 3f, 7.2f, 3f); c(9.2f, 3f, 11f, 4.2f, 12f, 6f)
            c(13f, 4.2f, 14.8f, 3f, 16.8f, 3f); c(19.6f, 3f, 22f, 5.4f, 22f, 8.3f); c(22f, 12f, 19f, 16f, 12f, 21f); close()
        }, color)
        "luna" -> {
            val a = Path().apply { addOval(Rect(p(2.5f, 2.5f), Size(19f * k, 19f * k))) }
            val b = Path().apply { addOval(Rect(p(8.5f, -0.5f), Size(17f * k, 17f * k))) }
            drawPath(Path.combine(PathOperation.Difference, a, b), color)
        }
        "hoja" -> {
            drawPath(Path().apply { m(4f, 20f); c(4f, 10f, 10f, 4f, 21f, 3f); c(20f, 14f, 14f, 20f, 4f, 20f); close() }, color)
            drawLine(hueco, p(4.5f, 19.5f), p(15f, 9f), strokeWidth = 1.8f * k, cap = StrokeCap.Round)
        }
        "nota" -> {
            drawCircle(color, 3.4f * k, p(7.5f, 17.5f))
            drawCircle(color, 3.4f * k, p(17f, 15.5f))
            drawLine(color, p(10.6f, 17.5f), p(10.6f, 5f), strokeWidth = 2.4f * k)
            drawLine(color, p(20.1f, 15.5f), p(20.1f, 3f), strokeWidth = 2.4f * k)
            drawPath(Path().apply { m(9.4f, 4.5f); l(21.3f, 1.8f); l(21.3f, 5.8f); l(9.4f, 8.5f); close() }, color)
        }
        "cohete" -> {
            drawPath(Path().apply { m(12f, 1.5f); c(16.5f, 4.5f, 17f, 10f, 15.8f, 16f); l(8.2f, 16f); c(7f, 10f, 7.5f, 4.5f, 12f, 1.5f); close() }, color)
            drawPath(Path().apply { m(8.6f, 11.5f); l(4.5f, 17f); l(8.8f, 16.5f); close() }, color)
            drawPath(Path().apply { m(15.4f, 11.5f); l(19.5f, 17f); l(15.2f, 16.5f); close() }, color)
            drawCircle(hueco, 2f * k, p(12f, 8.5f))
            drawPath(Path().apply { m(10f, 17.3f); l(12f, 22.5f); l(14f, 17.3f); close() }, Tema.ambar)
        }
        "codigo" -> {
            drawPath(Path().apply { m(8f, 6.5f); l(2.5f, 12f); l(8f, 17.5f) }, color, style = trazo)
            drawPath(Path().apply { m(16f, 6.5f); l(21.5f, 12f); l(16f, 17.5f) }, color, style = trazo)
            drawLine(color, p(13.8f, 4.5f), p(10.2f, 19.5f), strokeWidth = 2.4f * k, cap = StrokeCap.Round)
        }
    }
}

/** Lápiz pequeño (para la chapita de «se puede editar» del avatar del menú). */
fun DrawScope.dibujarLapiz(color: Color) {
    val k = size.minDimension / 24f
    fun p(x: Float, y: Float) = Offset(x * k, y * k)
    drawLine(color, p(7f, 17f), p(16.5f, 7.5f), strokeWidth = 3.4f * k, cap = StrokeCap.Round)
    drawPath(Path().apply { val a = p(5.2f, 18.8f); moveTo(a.x, a.y); p(5.8f, 15.2f).let { lineTo(it.x, it.y) }; p(8.8f, 18.2f).let { lineTo(it.x, it.y) }; close() }, color)
}
