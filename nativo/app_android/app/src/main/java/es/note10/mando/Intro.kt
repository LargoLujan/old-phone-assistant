package es.note10.mando

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.cos
import kotlin.math.sin

/**
 * El arranque de la 0.4.0, solo al abrir la app en frío: la intro (una gráfica que crece hasta su singularidad, unos
 * 3,5 s, se salta tocando) y la pantalla de carga con los pasos reales. Mientras, el enlace con el portátil ya se está
 * haciendo (empieza en onStart). No sale si hay una transcripción en marcha, si el PC está grabando o con la prueba
 * de adb: entonces se entra directo, para que «Parar» esté a mano.
 */
object Arranque {
    /** Ya se vio en este proceso: al volver a la app o al girarla no se repite. */
    var hecho = false
    /** El menú aún no ha hecho su entrada escalonada. */
    var entradaMenu = true

    fun saltar(): Boolean = hecho || TranscripcionService.activa || Transcripcion.pruebaPendiente.value || Enlace.grabandoPc.value
}

private const val DURACION_INTRO = 3500f

@Composable
fun Intro(alAcabar: () -> Unit) {
    val ms = remember { mutableFloatStateOf(0f) }
    val acabada = remember { booleanArrayOf(false) }
    val acabar = { if (!acabada[0]) { acabada[0] = true; alAcabar() } }
    LaunchedEffect(Unit) {
        val t0 = withFrameNanos { it }
        while (ms.floatValue < DURACION_INTRO) {
            withFrameNanos { ms.floatValue = (it - t0) / 1e6f }
            if (Enlace.grabandoPc.value) break      // el PC está grabando: se entra ya
        }
        acabar()
    }
    val medidor = rememberTextMeasurer()
    val particulas = remember { Particulas(120) }
    val curva = remember { Path() }
    val estrellas = remember { Estrellas(70) }
    val estiloEje = TextStyle(color = Tema.suave, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
    val estiloInf = TextStyle(color = Color.White, fontSize = 20.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Bold)
    val ejeT = S.ejeTiempo.t; val ejeC = S.ejeCapacidad.t
    Box(Modifier.fillMaxSize().background(Tema.fondoProfundo).pointerInput(Unit) { detectTapGestures { acabar() } }) {
        Box(Modifier.fillMaxSize().drawWithCache {
            val r1 = size.width * 0.5f; val r2 = size.width * 0.38f
            val bC = Brush.radialGradient(listOf(Tema.acento.copy(alpha = 0.20f), Color.Transparent), Offset.Zero, r1)
            val bV = Brush.radialGradient(listOf(Tema.violeta.copy(alpha = 0.16f), Color.Transparent), Offset.Zero, r2)
            val cielo = Brush.verticalGradient(listOf(Tema.fondoProfundo, Tema.fondo, Color(0xFF0F1A33)))
            val trazo = Brush.horizontalGradient(listOf(Tema.turquesa, Tema.acento, Tema.violeta, Color.White), size.width * 0.08f, size.width * 0.76f)
            val textoT = medidor.measure(ejeT, estiloEje); val textoC = medidor.measure(ejeC, estiloEje); val textoInf = medidor.measure("∞", estiloInf)
            onDrawBehind {
                val t = ms.floatValue
                drawRect(cielo)
                // el suelo aparece y avanza deprisa, como una cámara que entra
                dibujarMalla(t / 1000f, 0f, 0f, tramo(t, 0f, 700f), bC, r1, bV, r2, estrellas, velocidad = 1.1f - 0.8f * tramo(t, 1800f, 3200f))
                dibujarGrafica(t, curva, trazo, particulas, textoT, textoC, textoInf)
            }
        })
        // título, tras el destello (lee el tiempo en la capa: no recompone)
        Column(Modifier.align(Alignment.Center).graphicsLayer {
            val a = tramo(ms.floatValue, 2550f, 3150f)
            alpha = a; scaleX = 0.9f + 0.1f * a; scaleY = scaleX; translationY = (1 - a) * 24.dp.toPx()
        }, horizontalAlignment = Alignment.CenterHorizontally) {
            Text("NOTE 10+", color = Tema.suave, fontSize = 15.sp, letterSpacing = 10.sp, fontFamily = FontFamily.Monospace)
            Text("MANDO", fontSize = 64.sp, fontWeight = FontWeight.Black, letterSpacing = 18.sp,
                style = TextStyle(brush = Brush.linearGradient(listOf(Tema.acento, Color.White, Tema.violeta))))
            Spacer(Modifier.height(6.dp))
            Text(S.lema.t, color = Tema.texto.copy(alpha = 0.8f), fontSize = 16.sp)
        }
        Text(S.saltar.t, color = Tema.suave.copy(alpha = 0.6f), fontSize = 12.sp,
            modifier = Modifier.align(Alignment.BottomEnd).padding(24.dp).graphicsLayer { alpha = 1f - tramo(ms.floatValue, 2400f, 2800f) })
    }
}

/** Las partículas que caen en la singularidad: ángulo, distancia, retraso y giro de cada una (fijos). */
private class Particulas(val n: Int) {
    val ang = FloatArray(n); val dist = FloatArray(n); val retraso = FloatArray(n); val giro = FloatArray(n); val color = IntArray(n)
    init {
        val r = java.util.Random(42)
        for (i in 0 until n) {
            ang[i] = r.nextFloat() * DOS_PI; dist[i] = 0.25f + r.nextFloat() * 0.75f
            retraso[i] = r.nextFloat() * 320f; giro[i] = 0.6f + r.nextFloat() * 1.2f; color[i] = r.nextInt(3)
        }
    }
}

/** La gráfica: ejes, la curva que se dispara (1/(1−u)) contra su asíntota, las partículas y el destello. */
private fun DrawScope.dibujarGrafica(t: Float, curva: Path, trazo: Brush, p: Particulas,
                                     textoT: androidx.compose.ui.text.TextLayoutResult, textoC: androidx.compose.ui.text.TextLayoutResult,
                                     textoInf: androidx.compose.ui.text.TextLayoutResult) {
    val w = size.width; val h = size.height
    val izq = w * 0.10f; val der = w * 0.86f; val abajo = h * 0.84f; val arriba = h * 0.10f
    val xs = w * 0.74f                                         // la asíntota: la singularidad
    val sx = xs; val sy = arriba + (abajo - arriba) * 0.10f      // donde convergen las partículas
    val salida = 1f - tramo(t, 2450f, 2950f)                   // la gráfica se apaga tras el destello
    if (salida > 0f) {
        val aEjes = tramo(t, 0f, 500f) * salida
        val eje = Tema.suave.copy(alpha = 0.55f * aEjes)
        drawLine(eje, Offset(izq, abajo), Offset(der, abajo), 1.2f * density)
        drawLine(eje, Offset(izq, abajo), Offset(izq, arriba), 1.2f * density)
        for (i in 1..8) { val x = izq + (der - izq) * i / 9f; drawLine(eje, Offset(x, abajo), Offset(x, abajo + 5 * density), 1f * density) }
        for (i in 1..5) { val y = abajo - (abajo - arriba) * i / 6f; drawLine(eje, Offset(izq - 5 * density, y), Offset(izq, y), 1f * density) }
        drawText(textoT, topLeft = Offset(der - textoT.size.width, abajo + 8 * density), alpha = aEjes)
        drawText(textoC, topLeft = Offset(izq + 8 * density, arriba - textoC.size.height - 2 * density), alpha = aEjes)
        // asíntota discontinua
        val aAsin = tramo(t, 1200f, 1800f) * salida
        if (aAsin > 0f) {
            drawLine(Tema.violeta.copy(alpha = 0.7f * aAsin), Offset(xs, abajo), Offset(xs, arriba), 1.4f * density,
                pathEffect = PathEffect.dashPathEffect(floatArrayOf(8 * density, 7 * density), -t / 25f))
            drawText(textoInf, topLeft = Offset(xs - textoInf.size.width / 2f, arriba - textoInf.size.height - 4 * density), alpha = aAsin)
        }
        // la curva: g(u) = 0,02·(1/(1−0,99u) − 1), dibujada hasta donde vaya el tiempo
        val uMax = (tramoLineal(t, 300f, 2000f) * 0.995f)
        if (uMax > 0f) {
            curva.reset()
            var ultX = izq; var ultY = abajo
            val muestras = 150
            for (i in 0..muestras) {
                val s = i / muestras.toFloat()
                val u = uMax * (1f - (1f - s) * (1f - s) * (1f - s))     // más puntos al final, donde se dispara
                val g = 0.02f * (1f / (1f - 0.99f * u) - 1f)
                val x = izq + (xs - izq) * u
                val y = (abajo - (abajo - arriba) * g).coerceAtLeast(arriba - 40 * density)
                if (i == 0) curva.moveTo(x, y) else curva.lineTo(x, y)
                ultX = x; ultY = y
            }
            // brillo: tres pasadas, de ancha y tenue a fina y viva
            drawPath(curva, trazo, alpha = 0.10f * salida, style = Stroke(16 * density, cap = StrokeCap.Round))
            drawPath(curva, trazo, alpha = 0.25f * salida, style = Stroke(7 * density, cap = StrokeCap.Round))
            drawPath(curva, trazo, alpha = salida, style = Stroke(2.6f * density, cap = StrokeCap.Round))
            // la cabeza de la curva
            drawCircle(Color.White.copy(alpha = 0.25f * salida), 14 * density, Offset(ultX, ultY))
            drawCircle(Color.White.copy(alpha = salida), 4 * density, Offset(ultX, ultY))
        }
    }
    // partículas que caen girando en la singularidad
    val radio = maxOf(w, h)
    for (i in 0 until p.n) {
        val dur = 760f - p.retraso[i] * 0.5f
        val k = (t - 1650f - p.retraso[i]) / dur
        if (k <= 0f || k >= 1f) continue
        val e = k * k
        val e0 = ((k - 0.07f).coerceAtLeast(0f)).let { it * it }
        fun pos(e: Float): Offset {
            val r = radio * p.dist[i] * (1f - e); val a = p.ang[i] + p.giro[i] * e * 3f
            return Offset(sx + cos(a) * r, sy + sin(a) * r * 0.75f)
        }
        val c = when (p.color[i]) { 0 -> Tema.acento; 1 -> Tema.violeta; else -> Color.White }
        drawLine(c.copy(alpha = 0.25f + 0.65f * k), pos(e0), pos(e), (1.2f + 1.6f * k) * density, cap = StrokeCap.Round)
    }
    // destello
    val kd = (t - 2380f) / 560f
    if (kd > 0f && kd < 1f) {
        val r = (0.05f + kotlin.math.sqrt(kd)) * radio * 1.1f
        drawCircle(Brush.radialGradient(listOf(Color.White.copy(alpha = 1f - kd), Tema.acento.copy(alpha = 0.5f * (1f - kd)), Color.Transparent),
            Offset(sx, sy), r), r, Offset(sx, sy))
        val velo = if (kd < 0.12f) kd / 0.12f else (1f - kd) / 0.88f
        drawRect(Color.White.copy(alpha = 0.5f * velo * velo))
    }
}

private fun tramoLineal(v: Float, a: Float, b: Float) = ((v - a) / (b - a)).coerceIn(0f, 1f)

// ------------------------------------------------------------------------------------------------ pantalla de carga

private enum class EstadoPaso { ESPERA, EN_CURSO, OK, AVISO, NO_APLICA }
private class Paso(val titulo: String, val estado: EstadoPaso, val detalle: String)

/**
 * Los pasos de verdad, cada uno con su estado: nada de barras falsas. Si el puente no está abierto en el portátil
 * (no arranca solo al encender), a los 3 s lo dice y deja entrar igual.
 */
@Composable
fun PantallaCarga(alEntrar: () -> Unit) {
    val ctx = LocalContext.current
    val inicio = remember { System.currentTimeMillis() }
    val ahora = remember { mutableLongStateOf(inicio) }
    val conectadoEn = remember { longArrayOf(0L) }
    LaunchedEffect(Unit) { while (true) { delay(100); ahora.longValue = System.currentTimeMillis() } }
    val modelos by produceState<Boolean?>(null) {
        value = withContext(Dispatchers.IO) { Voz.Rutas(File(ctx.getExternalFilesDir(null), "modelos")).completas() }
    }
    val estado = Enlace.estado.value
    val transcurrido = ahora.longValue - inicio
    if (estado == Enlace.Estado.CONECTADO && conectadoEn[0] == 0L) conectadoEn[0] = ahora.longValue
    val trasConectar = if (conectadoEn[0] == 0L) 0L else ahora.longValue - conectadoEn[0]
    val sinPuente = estado == Enlace.Estado.SIN_PORTATIL && transcurrido > 3000
    val atascado = estado == Enlace.Estado.COMPROBANDO && transcurrido > 4500
    val conectado = estado == Enlace.Estado.CONECTADO
    val tarde = conectado && trasConectar > 2500           // el puente manda apps y cámara al momento; si no, se sigue

    val pasos = listOf(
        Paso(S.pasoEnlace.t, when { conectado || estado == Enlace.Estado.COMPROBANDO -> EstadoPaso.OK; sinPuente -> EstadoPaso.AVISO; else -> EstadoPaso.EN_CURSO },
            when { conectado || estado == Enlace.Estado.COMPROBANDO -> S.conectadoA.f(Enlace.equipo.value.ifEmpty { "PC" }); sinPuente -> S.sinPuente.t; else -> S.buscandoPuente.t }),
        Paso(S.pasoClave.t, when { conectado -> EstadoPaso.OK; atascado -> EstadoPaso.AVISO; estado == Enlace.Estado.COMPROBANDO -> EstadoPaso.EN_CURSO; sinPuente -> EstadoPaso.NO_APLICA; else -> EstadoPaso.ESPERA },
            when { conectado -> S.comprobada.t; atascado -> S.sinRespuesta.t; estado == Enlace.Estado.COMPROBANDO -> S.comprobando.t; else -> "—" }),
        Paso(S.pasoApps.t, when { Enlace.appsRecibidas.value -> EstadoPaso.OK; tarde -> EstadoPaso.AVISO; conectado -> EstadoPaso.EN_CURSO; sinPuente || atascado -> EstadoPaso.NO_APLICA; else -> EstadoPaso.ESPERA },
            when { Enlace.appsRecibidas.value -> S.nApps.f(Enlace.apps.size); tarde -> S.sinRespuesta.t; conectado -> S.esperando.t; else -> "—" }),
        Paso(S.pasoWebcam.t, when { Enlace.camaraRecibida.value -> if (Enlace.camara.value == null) EstadoPaso.AVISO else EstadoPaso.OK; tarde -> EstadoPaso.AVISO; conectado -> EstadoPaso.EN_CURSO; sinPuente || atascado -> EstadoPaso.NO_APLICA; else -> EstadoPaso.ESPERA },
            when {
                Enlace.camaraRecibida.value -> Enlace.camara.value?.let { if (it.optJSONObject("webcam")?.optString("estado") == "en_uso") S.webcamEnUso.t else S.webcamLista.t } ?: S.asistenteApagado.t
                tarde -> S.sinRespuesta.t; conectado -> S.esperando.t; else -> "—"
            }),
        Paso(S.pasoModelos.t, when (modelos) { null -> EstadoPaso.EN_CURSO; true -> EstadoPaso.OK; false -> EstadoPaso.AVISO },
            when (modelos) { null -> S.comprobando.t; true -> S.modelosListos.t; false -> S.modelosFaltan.t }),
    )
    // Sin prisa (8-12: «que se tome su tiempo aunque ya esté cargado»): cada paso enseña su resultado de verdad,
    // pero no antes de su turno (0,8 s el primero y 0,55 s más cada uno). Mientras, sale «en curso» con su texto.
    val enCurso = listOf(S.buscandoPuente.t, S.comprobando.t, S.leyendo.t, S.comprobando.t, S.comprobando.t)
    val vistos = pasos.mapIndexed { i, p ->
        val turno = 800L + 550L * i
        val resuelto = p.estado == EstadoPaso.OK || p.estado == EstadoPaso.AVISO || p.estado == EstadoPaso.NO_APLICA
        if (resuelto && transcurrido < turno) Paso(p.titulo, if (i == 0 || transcurrido >= turno - 550L) EstadoPaso.EN_CURSO else EstadoPaso.ESPERA,
            if (i == 0 || transcurrido >= turno - 550L) enCurso[i] else "—") else p
    }
    val resueltos = vistos.count { it.estado == EstadoPaso.OK || it.estado == EstadoPaso.AVISO || it.estado == EstadoPaso.NO_APLICA }
    val todos = resueltos == vistos.size
    val conAviso = vistos.any { it.estado == EstadoPaso.AVISO }
    // entra solo: con todo resuelto, 1,1 s para verlo completo; si algo avisa, 2 s para leerlo
    LaunchedEffect(todos) { if (todos) { delay(if (conAviso) 2000 else 1100); alEntrar() } }
    LaunchedEffect(Enlace.grabandoPc.value) { if (Enlace.grabandoPc.value) alEntrar() }
    val progreso = remember { Animatable(0f) }
    LaunchedEffect(resueltos) { progreso.animateTo(resueltos / pasos.size.toFloat(), tween(450, easing = FastOutSlowInEasing)) }

    Box(Modifier.fillMaxSize()) {
        FondoMalla(animado = !Pref.animacionesReducidas.value)
        Row(Modifier.fillMaxSize().padding(horizontal = 56.dp, vertical = 32.dp), verticalAlignment = Alignment.CenterVertically) {
            // el anillo con lo que va resuelto
            Box(Modifier.size(210.dp), contentAlignment = Alignment.Center) {
                val giro = relojAnimacion(!todos)
                Canvas(Modifier.fillMaxSize()) {
                    val g = 10.dp.toPx()
                    drawCircle(Tema.tarjetaClara, size.minDimension / 2 - g / 2, style = Stroke(g))
                    drawArc(Brush.sweepGradient(listOf(Tema.acento, Tema.violeta, Tema.acento)), -90f, 360f * progreso.value, false,
                        topLeft = Offset(g / 2, g / 2), size = androidx.compose.ui.geometry.Size(size.width - g, size.height - g), style = Stroke(g, cap = StrokeCap.Round))
                    if (!todos) {
                        val a = giro() * 240f
                        drawArc(Color.White.copy(alpha = 0.5f), a, 26f, false, topLeft = Offset(g * 1.9f, g * 1.9f),
                            size = androidx.compose.ui.geometry.Size(size.width - g * 3.8f, size.height - g * 3.8f), style = Stroke(2.dp.toPx(), cap = StrokeCap.Round))
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("${(progreso.value * 100).toInt()}%", color = Tema.texto, fontSize = 40.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                    Text(S.preparando.t.uppercase(), color = Tema.suave, fontSize = 12.sp, letterSpacing = 3.sp)
                }
            }
            Spacer(Modifier.width(56.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                vistos.forEachIndexed { i, p -> FilaPaso(i, p) }
            }
        }
        Text(S.entrar.t + "  ›", color = Tema.texto, fontSize = 15.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.align(Alignment.BottomEnd).padding(24.dp).clip(RoundedCornerShape(22.dp))
                .border(1.dp, Tema.borde, RoundedCornerShape(22.dp)).background(Tema.tarjeta.copy(alpha = 0.7f))
                .clickable { alEntrar() }.padding(horizontal = 22.dp, vertical = 10.dp))
    }
}

@Composable
private fun FilaPaso(i: Int, p: Paso) {
    // entrada escalonada: cada fila llega un poco después que la anterior
    val entrada = remember { Animatable(0f) }
    LaunchedEffect(Unit) { delay(90L * i); entrada.animateTo(1f, tween(380, easing = FastOutSlowInEasing)) }
    val color = when (p.estado) {
        EstadoPaso.OK -> Tema.acento; EstadoPaso.AVISO -> Tema.ambar; EstadoPaso.EN_CURSO -> Tema.texto
        EstadoPaso.ESPERA, EstadoPaso.NO_APLICA -> Tema.gris
    }
    Row(Modifier.graphicsLayer { alpha = entrada.value; translationX = (1 - entrada.value) * 40.dp.toPx() }
        .clip(RoundedCornerShape(14.dp)).background(Tema.tarjeta.copy(alpha = 0.72f)).border(1.dp, Tema.borde, RoundedCornerShape(14.dp))
        .padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        IconoPaso(p.estado, color)
        Spacer(Modifier.width(14.dp))
        Text(p.titulo, color = Tema.texto, fontSize = 16.sp, fontWeight = FontWeight.Medium, modifier = Modifier.width(210.dp))
        Text(p.detalle, color = if (p.estado == EstadoPaso.AVISO) Tema.ambar else Tema.suave, fontSize = 14.sp, maxLines = 1)
    }
}

@Composable
private fun IconoPaso(e: EstadoPaso, color: Color) {
    val giro = relojAnimacion(e == EstadoPaso.EN_CURSO)
    Canvas(Modifier.size(22.dp)) {
        val g = 2.2.dp.toPx(); val c = center; val r = size.minDimension / 2 - g
        when (e) {
            EstadoPaso.OK -> {
                drawCircle(color.copy(alpha = 0.18f), r + g / 2)
                val p = Path().apply { moveTo(c.x - r * 0.45f, c.y); lineTo(c.x - r * 0.1f, c.y + r * 0.38f); lineTo(c.x + r * 0.5f, c.y - r * 0.35f) }
                drawPath(p, color, style = Stroke(g, cap = StrokeCap.Round))
            }
            EstadoPaso.AVISO -> {
                drawCircle(color.copy(alpha = 0.18f), r + g / 2)
                drawLine(color, Offset(c.x, c.y - r * 0.5f), Offset(c.x, c.y + r * 0.1f), g, StrokeCap.Round)
                drawCircle(color, g * 0.7f, Offset(c.x, c.y + r * 0.45f))
            }
            EstadoPaso.EN_CURSO -> drawArc(color, giro() * 360f, 260f, false, topLeft = Offset(g, g),
                size = androidx.compose.ui.geometry.Size(size.width - 2 * g, size.height - 2 * g), style = Stroke(g, cap = StrokeCap.Round))
            EstadoPaso.ESPERA -> drawCircle(color, r, style = Stroke(g * 0.7f))
            EstadoPaso.NO_APLICA -> drawLine(color, Offset(c.x - r * 0.5f, c.y), Offset(c.x + r * 0.5f, c.y), g, StrokeCap.Round)
        }
    }
}

