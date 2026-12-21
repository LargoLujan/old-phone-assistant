package es.note10.mando

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.translate
import kotlin.math.PI
import kotlin.math.sin

/** Preferencias de la app que no son de una sección (0.4.0). Ajustes las enseña en el paso 5. */
object Pref {
    /** Animaciones reducidas: sin intro, sin fondo en movimiento y sin giroscopio. */
    val animacionesReducidas = mutableStateOf(false)
    /** La versión de la app (se lee del paquete al arrancar). */
    var version = ""

    fun cargar(ctx: Context) {
        animacionesReducidas.value = Perfiles.prefs(ctx, "app").getBoolean("animaciones_reducidas", false)
    }

    fun guardar(ctx: Context) {
        Perfiles.prefs(ctx, "app").edit().putBoolean("animaciones_reducidas", animacionesReducidas.value).apply()
    }
}

/**
 * El giroscopio para el paralaje del menú: x e y entre -1 y 1 respecto a cómo estaba el móvil al empezar, con un
 * filtro suave y una vuelta lenta al centro (el Note suele estar fijo en su soporte). Solo escucha con el menú a la
 * vista, la app delante, sin transcripción en marcha y con las animaciones completas.
 */
object Giro : SensorEventListener {
    val x = mutableFloatStateOf(0f)
    val y = mutableFloatStateOf(0f)
    private var menuVisible = false
    private var appVisible = false
    private var registrado = false
    private var refA = Float.NaN
    private var refB = 0f
    private val m = FloatArray(9)
    private val o = FloatArray(3)

    fun menu(ctx: Context, visible: Boolean) { menuVisible = visible; actualizar(ctx) }
    fun app(ctx: Context, visible: Boolean) { appVisible = visible; actualizar(ctx) }

    fun actualizar(ctx: Context) {
        val quiere = menuVisible && appVisible && !Pref.animacionesReducidas.value && !TranscripcionService.activa
        if (quiere == registrado) return
        val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return
        if (quiere) {
            val s = sm.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR) ?: return
            refA = Float.NaN
            registrado = sm.registerListener(this, s, SensorManager.SENSOR_DELAY_GAME)
        } else {
            sm.unregisterListener(this)
            registrado = false
            x.floatValue = 0f; y.floatValue = 0f
        }
    }

    override fun onSensorChanged(e: SensorEvent) {
        SensorManager.getRotationMatrixFromVector(m, e.values)
        SensorManager.getOrientation(m, o)
        val a = o[1]; val b = o[2]            // cabeceo y alabeo (en horizontal: izquierda-derecha y arriba-abajo)
        if (refA.isNaN()) { refA = a; refB = b }
        refA += (a - refA) * 0.004f; refB += (b - refB) * 0.004f      // vuelve solo al centro en unos segundos
        val nx = ((a - refA) / 0.30f).coerceIn(-1f, 1f)
        val ny = ((b - refB) / 0.30f).coerceIn(-1f, 1f)
        x.floatValue += (nx - x.floatValue) * 0.18f
        y.floatValue += (ny - y.floatValue) * 0.18f
    }

    override fun onAccuracyChanged(s: Sensor?, precision: Int) {}
}

/** Reloj para las animaciones de dibujo: el tiempo se lee solo al dibujar, así no se recompone nada en cada fotograma. */
@Composable
fun relojAnimacion(activo: Boolean): () -> Float {
    val t = remember { mutableFloatStateOf(0f) }
    if (activo) LaunchedEffect(Unit) {
        val t0 = withFrameNanos { it } - (t.floatValue * 1e9f).toLong()
        while (true) withFrameNanos { t.floatValue = (it - t0) / 1e9f }
    }
    return { t.floatValue }
}

/**
 * Fondo: un suelo de malla en perspectiva que avanza hacia un horizonte con brillo cian y violeta, y estrellas.
 * Todo con Canvas (el Note tiene Android 12, sin shaders AGSL) y sin crear objetos en cada fotograma.
 */
@Composable
fun FondoMalla(modifier: Modifier = Modifier, animado: Boolean, paralaje: Boolean = false) {
    val reloj = relojAnimacion(animado)
    val estrellas = remember { Estrellas(70) }
    Spacer(modifier.fillMaxSize().drawWithCache {
        val cielo = Brush.verticalGradient(listOf(Tema.fondoProfundo, Tema.fondo, Color(0xFF0F1A33)))
        val r1 = size.width * 0.5f
        val brilloCian = Brush.radialGradient(listOf(Tema.acento.copy(alpha = 0.20f), Color.Transparent), Offset.Zero, r1)
        val r2 = size.width * 0.38f
        val brilloVioleta = Brush.radialGradient(listOf(Tema.violeta.copy(alpha = 0.16f), Color.Transparent), Offset.Zero, r2)
        onDrawBehind {
            val gx = if (paralaje) Giro.x.floatValue else 0f
            val gy = if (paralaje) Giro.y.floatValue else 0f
            drawRect(cielo)
            dibujarMalla(reloj(), gx, gy, 1f, brilloCian, r1, brilloVioleta, r2, estrellas)
        }
    })
}

/** Posiciones fijas de las estrellas (0..1) y su fase de parpadeo. */
class Estrellas(n: Int) {
    val x = FloatArray(n); val y = FloatArray(n); val fase = FloatArray(n); val tam = FloatArray(n)
    init {
        val r = java.util.Random(7)
        for (i in 0 until n) { x[i] = r.nextFloat(); y[i] = r.nextFloat() * 0.5f; fase[i] = r.nextFloat() * 6.28f; tam[i] = 0.6f + r.nextFloat() * 1.4f }
    }
}

fun DrawScope.dibujarMalla(t: Float, gx: Float, gy: Float, alfa: Float, brilloCian: Brush, r1: Float, brilloVioleta: Brush, r2: Float,
                           estrellas: Estrellas, velocidad: Float = 0.25f) {
    val w = size.width; val h = size.height
    val horizonte = h * (0.58f + gy * 0.025f)
    val fx = w * (0.5f - gx * 0.05f)                 // punto de fuga: se mueve al revés que el móvil
    // estrellas: se desplazan menos que el suelo (están más lejos)
    for (i in estrellas.x.indices) {
        val px = (estrellas.x[i] * w - gx * w * 0.015f)
        val py = estrellas.y[i] * horizonte - gy * h * 0.01f
        val a = (0.35f + 0.35f * sin(t * 1.3f + estrellas.fase[i])) * alfa
        drawCircle(Color.White.copy(alpha = a), estrellas.tam[i] * density * 0.7f, Offset(px, py))
    }
    translate(fx, horizonte) {
        drawCircle(brilloCian, r1, Offset.Zero, alpha = alfa)
        translate(w * 0.16f, -h * 0.10f) { drawCircle(brilloVioleta, r2, Offset.Zero, alpha = alfa) }
    }
    // línea del horizonte
    drawLine(Tema.acento.copy(alpha = 0.35f * alfa), Offset(0f, horizonte), Offset(w, horizonte), strokeWidth = 1.2f * density)
    val alto = h - horizonte
    // líneas hacia el punto de fuga
    val n = 16
    for (i in -n..n) {
        val abajo = fx + i * w * 0.11f
        val a = (0.20f - kotlin.math.abs(i) * 0.008f).coerceAtLeast(0.04f) * alfa
        drawLine(Tema.acento.copy(alpha = a), Offset(fx + i * w * 0.004f, horizonte), Offset(abajo, h), strokeWidth = 1f * density)
    }
    // líneas de profundidad: avanzan hacia quien mira
    val filas = 14
    val avance = (t * velocidad) % 1f
    for (k in 0 until filas) {
        val d = k + 1f - avance                    // profundidad
        val yy = horizonte + alto / (d * 0.55f + 0.45f)
        if (yy > h) continue
        val a = ((1f - d / filas) * 0.30f).coerceIn(0f, 0.30f) * alfa
        drawLine(lerp(Tema.acento, Tema.violeta, d / filas).copy(alpha = a), Offset(0f, yy), Offset(w, yy), strokeWidth = 1f * density)
    }
}

/** 0 antes de a, 1 después de b, suave en medio. */
fun tramo(v: Float, a: Float, b: Float): Float {
    val x = ((v - a) / (b - a)).coerceIn(0f, 1f)
    return x * x * (3 - 2 * x)
}

internal const val DOS_PI = (2 * PI).toFloat()
