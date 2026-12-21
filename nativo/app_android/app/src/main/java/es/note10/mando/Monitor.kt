package es.note10.mando

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import org.json.JSONObject
import java.util.Locale
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * Monitor del PC (0.5.0, puente 1.4.0): al tocar el nombre del portátil en la barra (8-12). El puente manda la
 * ficha del equipo una vez y una muestra cada segundo, solo mientras esta pantalla está abierta y a la vista
 * («monitor empezar» / «monitor parar»). Aquí se guarda el último minuto para las gráficas.
 */
object Monitor {
    /** Los últimos 60 valores (uno por segundo); NaN = sin dato. */
    class Serie(val n: Int = 60) {
        private val v = FloatArray(n) { Float.NaN }
        private var i = 0
        fun poner(x: Float) { v[i] = x; i = (i + 1) % n }
        /** k = 0 es el más antiguo. */
        fun en(k: Int): Float = v[(i + k) % n]
        fun max(): Float { var m = 0f; for (x in v) if (!x.isNaN() && x > m) m = x; return m }
        fun limpiar() { v.fill(Float.NaN); i = 0 }
    }

    val ficha = mutableStateOf<JSONObject?>(null)
    val muestra = mutableStateOf<JSONObject?>(null)
    /** Sube con cada muestra: las gráficas lo leen al dibujar y así solo se repintan, sin recomponer. */
    val version = mutableIntStateOf(0)
    val cpu = Serie(); val baja = Serie(); val sube = Serie(); val lee = Serie(); val escribe = Serie(); val vatios = Serie()
    private val todas = listOf(cpu, baja, sube, lee, escribe, vatios)

    fun empezar() { todas.forEach { it.limpiar() }; muestra.value = null; version.intValue++ }

    /** En el hilo principal. */
    fun recibir(m: JSONObject) {
        cpu.poner(m.optDouble("cpu").toFloat())
        baja.poner(m.optDouble("baja").toFloat()); sube.poner(m.optDouble("sube").toFloat())
        lee.poner(m.optDouble("lee").toFloat()); escribe.poner(m.optDouble("escribe").toFloat())
        vatios.poner(m.optDouble("w_cpu").toFloat())
        muestra.value = m
        version.intValue++
    }
}

// ------------------------------------------------------------------ formatos (coma decimal en español)

private fun loc(): Locale = if (Idioma.actual.value == Lengua.ES) Locale("es", "ES") else Locale.US
private fun dec(x: Double, d: Int) = String.format(loc(), "%.${d}f", x)
private fun tamano(b: Double): String {
    if (b.isNaN()) return "–"
    val u = arrayOf("B", "KB", "MB", "GB", "TB")
    var v = b; var i = 0
    while (v >= 1024 && i < 4) { v /= 1024; i++ }
    return if (i == 0) "${dec(v, 0)} B" else "${dec(v, if (v >= 100) 0 else 1)} ${u[i]}"
}
private fun velocidad(b: Double) = tamano(b) + "/s"
private fun gbEnteros(b: Double) = if (b.isNaN() || b <= 0) "–" else "${dec(b / (1L shl 30), 0)} GB"
private fun enlace(bps: Long) = when { bps <= 0 -> ""; bps >= 1_000_000_000 -> "${dec(bps / 1e9, 1)} Gb/s"; else -> "${dec(bps / 1e6, 0)} Mb/s" }
private fun duracion(s: Long): String {
    val d = s / 86400; val h = (s % 86400) / 3600; val m = (s % 3600) / 60
    return when { d > 0 -> "$d d $h h"; h > 0 -> "$h h $m min"; else -> "$m min" }
}
private fun pct(x: Double) = if (x.isNaN()) "–" else "${dec(x, 0)} %"
private fun JSONObject.num(k: String): Double = optDouble(k)

/** Color de una temperatura: turquesa en frío, ámbar a partir de 65 °C, rojo a partir de 85 °C. */
private fun colorTemp(c: Double): Color = when {
    c.isNaN() -> Tema.gris
    c < 65 -> lerp(Tema.turquesa, Tema.ambar, ((c - 45) / 20).toFloat().coerceIn(0f, 1f))
    else -> lerp(Tema.ambar, Tema.rojo, ((c - 65) / 20).toFloat().coerceIn(0f, 1f))
}

/** Las zonas térmicas ACPI de su HP llevan nombres cortos; las que se saben qué son, se traducen. */
private fun zona(n: String) = when (n.uppercase(Locale.ROOT)) {
    "CPUZ" -> "CPU"; "GFXZ" -> S.grafica.t; "BATZ" -> S.bateria.t; "CHGZ" -> S.cargador.t; else -> n
}

// ------------------------------------------------------------------ la pantalla

@Composable
fun PantallaMonitor(alVolver: () -> Unit) {
    val estado by Enlace.estado
    val vida = LocalLifecycleOwner.current
    // pide las muestras solo con la pantalla abierta y a la vista; al irse, el puente deja de medir
    DisposableEffect(estado, vida) {
        val obs = LifecycleEventObserver { _, e ->
            when (e) {
                Lifecycle.Event.ON_START -> if (estado == Enlace.Estado.CONECTADO) { Monitor.empezar(); Enlace.enviar("monitor empezar") }
                Lifecycle.Event.ON_STOP -> Enlace.enviar("monitor parar")
                else -> {}
            }
        }
        vida.lifecycle.addObserver(obs)
        onDispose { vida.lifecycle.removeObserver(obs); Enlace.enviar("monitor parar") }
    }
    val f = Monitor.ficha.value
    val m = Monitor.muestra.value
    Column(Modifier.fillMaxSize()) {   // el fondo (malla quieta) lo pone App()
        CabeceraSeccion(Seccion.MONITOR, alVolver)
        if (estado != Enlace.Estado.CONECTADO || m == null) {
            Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                Text(if (estado != Enlace.Estado.CONECTADO) S.monitorSinPortatil.t else S.esperandoDatos.t, color = Tema.suave, fontSize = 16.sp)
            }
            return@Column
        }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (maxWidth > maxHeight) {
                Row(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, bottom = 18.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                    PanelEquipo(f, m, Modifier.weight(0.92f).fillMaxHeight())
                    Column(Modifier.weight(1.75f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        Row(Modifier.fillMaxWidth().weight(0.34f), horizontalArrangement = Arrangement.spacedBy(12.dp)) { Indicadores(f, m) }
                        Row(Modifier.fillMaxWidth().weight(0.33f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            PanelNucleos(f, m, Modifier.weight(1f).fillMaxHeight())
                            PanelRed(m, Modifier.weight(1f).fillMaxHeight())
                        }
                        Row(Modifier.fillMaxWidth().weight(0.33f), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            PanelDisco(m, Modifier.weight(1f).fillMaxHeight())
                            PanelConsumo(m, Modifier.weight(1f).fillMaxHeight())
                        }
                    }
                    PanelProcesos(m, Modifier.weight(0.95f).fillMaxHeight())
                }
            } else {
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(Modifier.fillMaxWidth().height(132.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) { Indicadores(f, m) }
                    PanelNucleos(f, m, Modifier.fillMaxWidth().height(150.dp))
                    PanelRed(m, Modifier.fillMaxWidth().height(150.dp))
                    PanelDisco(m, Modifier.fillMaxWidth().height(150.dp))
                    PanelConsumo(m, Modifier.fillMaxWidth().height(150.dp))
                    PanelProcesos(m, Modifier.fillMaxWidth().height(260.dp))
                    PanelEquipo(f, m, Modifier.fillMaxWidth().height(420.dp))
                }
            }
        }
    }
}

/** Los cuatro indicadores redondos: CPU, GPU, RAM y temperatura. */
@Composable
private fun RowScope.Indicadores(f: JSONObject?, m: JSONObject) {
    val ram = m.num("ram"); val ramTotal = m.num("ram_total")
    val temp = m.num("temp")
    Indicador("CPU", m.num("cpu"), pct(m.num("cpu")), m.num("ghz").let { if (it.isNaN() || it <= 0) "" else "${dec(it, 2)} GHz" }, Tema.acento, Tema.azul, Modifier.weight(1f).fillMaxHeight())
    Indicador("GPU", m.num("gpu"), pct(m.num("gpu")), f?.optJSONArray("gpus")?.optJSONObject(0)?.optString("nombre")?.let { corto(it) } ?: "", Tema.violeta, Tema.morado, Modifier.weight(1f).fillMaxHeight())
    Indicador("RAM", if (ramTotal > 0) 100 * ram / ramTotal else Double.NaN, pct(if (ramTotal > 0) 100 * ram / ramTotal else Double.NaN),
        "${dec(ram / (1L shl 30), 1)}/${dec(ramTotal / (1L shl 30), 0)} GB", Tema.turquesa, Tema.acento, Modifier.weight(1f).fillMaxHeight())
    Indicador(S.temperatura.t, if (temp.isNaN()) temp else (temp - 30) / 70 * 100, if (temp.isNaN()) "–" else "${dec(temp, 0)} °C", "CPU", Tema.turquesa, colorTemp(temp), Modifier.weight(1f).fillMaxHeight())
}

/** «AMD Radeon (TM) Graphics» → «Radeon» (cabe debajo del anillo). */
private fun corto(n: String) = n.replace("(TM)", "").replace("(R)", "").split(' ').filter { it.isNotBlank() }
    .firstOrNull { it !in setOf("AMD", "NVIDIA", "Intel", "Microsoft") } ?: n

@Composable
private fun Indicador(titulo: String, valor: Double, texto: String, sub: String, c1: Color, c2: Color, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(20.dp)).background(Tema.tarjeta.copy(alpha = 0.78f)).border(1.dp, Tema.borde, RoundedCornerShape(20.dp))
        .padding(horizontal = 10.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(titulo.uppercase(), color = Tema.suave, fontSize = 10.sp, letterSpacing = 2.sp, fontWeight = FontWeight.Medium)
        // el subtítulo va en el hueco de abajo del anillo, así el anillo puede ser más grande
        Box(Modifier.weight(1f).fillMaxWidth()) {
            Anillo((valor / 100).toFloat(), c1, c2, Modifier.fillMaxSize().padding(bottom = 4.dp)) {
                Text(texto, color = Tema.texto, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
            Text(sub, color = Tema.suave, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = FontFamily.Monospace,
                modifier = Modifier.align(Alignment.BottomCenter))
        }
    }
}

/**
 * Indicador de 270° (abierto por abajo, como un cuentarrevoluciones) con halo y un punto de luz en la punta. El valor
 * se anima y se lee solo al dibujar.
 */
@Composable
private fun Anillo(fraccion: Float, c1: Color, c2: Color, modifier: Modifier, contenido: @Composable () -> Unit) {
    val a = remember { Animatable(0f) }
    LaunchedEffect(fraccion) { if (!fraccion.isNaN()) a.animateTo(fraccion.coerceIn(0f, 1f), tween(700, easing = FastOutSlowInEasing)) }
    Box(modifier.graphicsLayer {}.drawWithCache {
        val g = size.minDimension * 0.085f
        val r = size.minDimension / 2 - g * 1.2f
        val tl = Offset(size.width / 2 - r, size.height / 2 - r)
        val sz = Size(2 * r, 2 * r)
        val pincel = Brush.linearGradient(listOf(c1, c2), tl, Offset(tl.x + sz.width, tl.y + sz.height))
        val fino = Stroke(g, cap = StrokeCap.Round)
        val halo = Stroke(g * 2.4f, cap = StrokeCap.Round)
        onDrawBehind {
            drawArc(Color.White.copy(alpha = 0.07f), 135f, 270f, false, tl, sz, style = fino)
            // marcas cada 10 %
            for (k in 0..10) {
                val ang = Math.toRadians(135.0 + 27.0 * k)
                val r1 = r - g * 1.25f; val r2 = r - g * 1.75f
                drawLine(Color.White.copy(alpha = 0.10f), Offset(center.x + r1 * cos(ang).toFloat(), center.y + r1 * sin(ang).toFloat()),
                    Offset(center.x + r2 * cos(ang).toFloat(), center.y + r2 * sin(ang).toFloat()), g * 0.22f)
            }
            val barrido = 270f * a.value
            if (barrido > 0.5f) {
                drawArc(c2.copy(alpha = 0.16f), 135f, barrido, false, tl, sz, style = halo)
                drawArc(pincel, 135f, barrido, false, tl, sz, style = fino)
                val ang = Math.toRadians((135f + barrido).toDouble())
                val punta = Offset(center.x + r * cos(ang).toFloat(), center.y + r * sin(ang).toFloat())
                drawCircle(c2.copy(alpha = 0.35f), g * 0.9f, punta)
                drawCircle(Color.White, g * 0.32f, punta)
            }
        }
    }, contentAlignment = Alignment.Center) { contenido() }
}

/** Gráfica del último minuto: una o dos series, con relleno degradado. Se repinta con cada muestra sin recomponer. */
@Composable
private fun Grafica(series: List<Pair<Monitor.Serie, Color>>, modifier: Modifier, maximo: Float? = null) {
    val version = Monitor.version
    Box(modifier.graphicsLayer {}.drawWithCache {
        val trazo = Stroke(1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
        onDrawBehind {
            version.intValue   // se lee aquí para repintar con cada muestra
            val w = size.width; val h = size.height
            for (k in 1..3) drawLine(Color.White.copy(alpha = 0.05f), Offset(0f, h * k / 4), Offset(w, h * k / 4), 1f)
            val tope = maximo ?: (series.maxOf { it.first.max() } * 1.2f).coerceAtLeast(1f)
            for ((s, color) in series) {
                val linea = Path(); val relleno = Path()
                var empezado = false; var xUlt = 0f
                for (k in 0 until s.n) {
                    val v = s.en(k)
                    if (v.isNaN()) continue
                    val x = w * k / (s.n - 1); val y = h - (v / tope).coerceIn(0f, 1f) * (h - 2f) - 1f
                    if (!empezado) { linea.moveTo(x, y); relleno.moveTo(x, h); relleno.lineTo(x, y); empezado = true }
                    else { linea.lineTo(x, y); relleno.lineTo(x, y) }
                    xUlt = x
                }
                if (!empezado) continue
                relleno.lineTo(xUlt, h); relleno.close()
                drawPath(relleno, Brush.verticalGradient(listOf(color.copy(alpha = 0.30f), color.copy(alpha = 0f)), 0f, h))
                drawPath(linea, color, style = trazo)
            }
        }
    })
}

/** Barras por núcleo (hilo lógico) que crecen de una muestra a la siguiente. */
@Composable
private fun BarrasNucleos(valores: List<Float>, modifier: Modifier) {
    val previo = remember { FloatArray(128) }
    val actual = remember { FloatArray(128) }
    val n = remember { mutableIntStateOf(0) }
    val t = remember { Animatable(1f) }
    LaunchedEffect(valores) {
        val k = min(128, valores.size)
        for (i in 0 until k) { previo[i] += (actual[i] - previo[i]) * t.value; actual[i] = valores[i] }
        n.intValue = k
        t.snapTo(0f)
        t.animateTo(1f, tween(650, easing = FastOutSlowInEasing))
    }
    Box(modifier.graphicsLayer {}.drawWithCache {
        val pincel = Brush.verticalGradient(listOf(Tema.violeta, Tema.acento), 0f, size.height)
        val hueco = 3.dp.toPx()
        onDrawBehind {
            val k = n.intValue
            if (k == 0) return@onDrawBehind
            val ancho = (size.width - hueco * (k - 1)) / k
            val radio = CornerRadius(ancho / 3, ancho / 3)
            for (i in 0 until k) {
                val v = ((previo[i] + (actual[i] - previo[i]) * t.value) / 100f).coerceIn(0f, 1f)
                val x = i * (ancho + hueco)
                drawRoundRect(Color.White.copy(alpha = 0.06f), Offset(x, 0f), Size(ancho, size.height), radio)
                val hb = (size.height * v).coerceAtLeast(3f)
                drawRoundRect(pincel, Offset(x, size.height - hb), Size(ancho, hb), radio)
            }
        }
    })
}

@Composable
private fun PanelNucleos(f: JSONObject?, m: JSONObject, modifier: Modifier) {
    val l = m.optJSONArray("nucleos")
    val valores = remember(m) { (0 until (l?.length() ?: 0)).map { l!!.optDouble(it).toFloat() } }
    PanelCristal(S.nucleos.t, modifier, derecha = { Etiqueta(S.hilosN.f(valores.size)) }) {
        Box(Modifier.fillMaxSize()) {
            Grafica(listOf(Monitor.cpu to Tema.acento.copy(alpha = 0.5f)), Modifier.fillMaxSize(), maximo = 100f)
            BarrasNucleos(valores, Modifier.fillMaxSize().padding(horizontal = 2.dp))
        }
    }
}

@Composable
private fun PanelRed(m: JSONObject, modifier: Modifier) {
    PanelCristal(S.red.t, modifier, derecha = {
        Etiqueta(enlace(m.optLong("enlace")))
        if (Enlace.redTipo.value.isNotEmpty()) { Spacer(Modifier.width(8.dp)); IconoRed(Enlace.redTipo.value, Enlace.redBarras.intValue, Modifier.size(16.dp)) }
    }) {
        ConGrafica(listOf(Monitor.baja to Tema.azul, Monitor.sube to Tema.violeta)) {
            Cifra("↓ " + S.bajada.t, velocidad(m.num("baja")), Tema.azul, Modifier.weight(1f))
            Cifra("↑ " + S.subida.t, velocidad(m.num("sube")), Tema.violeta, Modifier.weight(1f))
        }
    }
}

@Composable
private fun PanelDisco(m: JSONObject, modifier: Modifier) {
    PanelCristal(S.discoC.t, modifier, derecha = { Etiqueta(S.activo.f(pct(m.num("disco")))) }) {
        ConGrafica(listOf(Monitor.lee to Tema.turquesa, Monitor.escribe to Tema.ambar)) {
            Cifra(S.lectura.t, velocidad(m.num("lee")), Tema.turquesa, Modifier.weight(1f))
            Cifra(S.escritura.t, velocidad(m.num("escribe")), Tema.ambar, Modifier.weight(1f))
        }
    }
}

@Composable
private fun PanelConsumo(m: JSONObject, modifier: Modifier) {
    val w = m.num("w_cpu"); val bat = m.optInt("bat", -1); val ac = m.optBoolean("ac"); val batW = m.num("bat_w")
    PanelCristal(S.consumo.t, modifier, derecha = { if (bat >= 0) Etiqueta("$bat %" + if (ac) " ⚡" else "") }) {
        ConGrafica(listOf(Monitor.vatios to Tema.ambar)) {
            Cifra(S.cpuPaquete.t, if (w.isNaN()) "–" else "${dec(w, 1)} W", Tema.ambar, Modifier.weight(1f))
            if (bat >= 0) {
                val sinRitmo = batW.isNaN() || kotlin.math.abs(batW) < 0.05
                val etiqueta = when { sinRitmo -> if (ac) S.enchufado.t else S.conBateria.t; batW > 0 -> S.cargando.t; else -> S.gastando.t }
                Cifra(etiqueta, if (sinRitmo) "$bat %" else "${dec(kotlin.math.abs(batW), 1)} W", if (ac) Tema.verde else Tema.ambar, Modifier.weight(1f))
            }
        }
    }
}

@Composable
private fun PanelProcesos(m: JSONObject, modifier: Modifier) {
    val top = m.optJSONArray("top")
    PanelCristal(S.procesos.t, modifier, derecha = { Etiqueta(S.procesosHilos.f(m.optLong("procesos"), m.optLong("hilos"))) }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(9.dp)) {
            for (i in 0 until (top?.length() ?: 0)) {
                val p = top!!.optJSONObject(i) ?: continue
                val cpu = p.num("cpu")
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(p.optString("n"), color = Tema.texto, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                        Text(pct1(cpu), color = Tema.acento, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                        Spacer(Modifier.width(10.dp))
                        Text(tamano(p.num("ram")), color = Tema.suave, fontSize = 12.sp, fontFamily = FontFamily.Monospace, modifier = Modifier.width(62.dp))
                    }
                    Spacer(Modifier.height(4.dp))
                    Barra((cpu / 100).toFloat().coerceIn(0f, 1f), Tema.acento, Tema.violeta)
                }
            }
            Text(S.procesosNota.t, color = Tema.gris, fontSize = 10.sp)
        }
    }
}

private fun pct1(x: Double) = if (x.isNaN()) "–" else "${dec(x, 1)} %"

@Composable
private fun PanelEquipo(f: JSONObject?, m: JSONObject, modifier: Modifier) {
    PanelCristal(S.equipo.t, modifier) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (f == null) { Text(S.esperandoDatos.t, color = Tema.suave, fontSize = 13.sp); return@Column }
            val fab = f.optString("fabricante"); val mod = f.optString("modelo")
            Column {
                Text(f.optString("equipo"), color = Tema.texto, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(if (fab.isEmpty() || mod.startsWith(fab, ignoreCase = true)) mod else "$fab $mod", color = Tema.suave, fontSize = 12.sp)
            }
            val p = f.optInt("p"); val e = f.optInt("e")
            Dato(S.procesador.t, f.optString("cpu"),
                if (p > 0) S.nucleosPE.f(f.optInt("nucleos"), p, e, f.optInt("hilos")) else S.nucleosHilos.f(f.optInt("nucleos"), f.optInt("hilos")))
            Dato(S.memoria.t, gbEnteros(f.num("ram_instalada").takeIf { it > 0 } ?: f.num("ram")), S.utilizables.f(tamano(f.num("ram"))))
            val gpus = f.optJSONArray("gpus")
            if (gpus != null && gpus.length() > 0)
                Dato(S.grafica.t, (0 until gpus.length()).joinToString(" · ") { gpus.optJSONObject(it)?.optString("nombre") ?: "" },
                    gpus.optJSONObject(0)?.num("vram")?.takeIf { it > 0 }?.let { S.memoriaDedicada.f(tamano(it)) } ?: "")
            Dato("Windows", (f.optString("windows") + " " + f.optString("version")).trim(), S.compilacion.f(f.optString("build")))
            Dato(S.disco.t, listOf(f.optString("disco"), f.optString("bus")).filter { it.isNotEmpty() }.joinToString(" · "),
                S.libresDe.f(tamano(m.num("libre")), tamano(f.num("c_total"))))
            val salud = f.num("bat_salud")
            if (!salud.isNaN())
                Dato(S.bateria.t, S.salud.f(dec(salud, 0)), S.deWh.f(dec(f.num("bat_llena") / 1000, 1), dec(f.num("bat_diseno") / 1000, 1)))
            Dato(S.encendido.t, duracion(m.optLong("encendido")), "")
            val temps = m.optJSONArray("temps")
            if (temps != null && temps.length() > 0) {
                Text(S.sensores.t.uppercase(), color = Tema.suave, fontSize = 10.sp, letterSpacing = 1.5.sp)
                for (i in 0 until temps.length()) {
                    val z = temps.optJSONObject(i) ?: continue
                    val c = z.num("c")
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(zona(z.optString("n")), color = Tema.texto, fontSize = 12.sp, modifier = Modifier.width(92.dp))
                        Box(Modifier.weight(1f)) { Barra(((c - 20) / 80).toFloat().coerceIn(0f, 1f), Tema.turquesa, colorTemp(c)) }
                        Spacer(Modifier.width(8.dp))
                        Text("${dec(c, 0)} °C", color = colorTemp(c), fontSize = 12.sp, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

@Composable
private fun Dato(etiqueta: String, valor: String, sub: String) {
    Column {
        Text(etiqueta.uppercase(), color = Tema.suave, fontSize = 10.sp, letterSpacing = 1.5.sp)
        Text(valor.ifEmpty { "–" }, color = Tema.texto, fontSize = 13.sp)
        if (sub.isNotEmpty()) Text(sub, color = Tema.suave, fontSize = 11.sp)
    }
}

@Composable
private fun Cifra(etiqueta: String, valor: String, color: Color, modifier: Modifier) {
    Column(modifier) {
        Text(etiqueta, color = Tema.suave, fontSize = 10.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        Text(valor, color = color, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

/** Las cifras arriba y la gráfica debajo, aprovechando todo lo que queda del panel. */
@Composable
private fun ColumnScope.ConGrafica(series: List<Pair<Monitor.Serie, Color>>, cifras: @Composable RowScope.() -> Unit) {
    Box(Modifier.fillMaxWidth().weight(1f)) {
        Grafica(series, Modifier.fillMaxSize().padding(top = 44.dp))
        Row(content = cifras)
    }
}

@Composable
private fun Etiqueta(t: String) {
    if (t.isNotEmpty()) Text(t, color = Tema.suave, fontSize = 11.sp, fontFamily = FontFamily.Monospace)
}

/** Barra fina con degradado. */
@Composable
private fun Barra(fraccion: Float, c1: Color, c2: Color) {
    Box(Modifier.fillMaxWidth().height(5.dp).drawWithCache {
        val pincel = Brush.horizontalGradient(listOf(c1, c2))
        val r = CornerRadius(size.height / 2, size.height / 2)
        onDrawBehind {
            drawRoundRect(Color.White.copy(alpha = 0.07f), cornerRadius = r)
            val fr = if (fraccion.isNaN()) 0f else fraccion.coerceIn(0f, 1f)
            if (fr > 0f) drawRoundRect(pincel, size = Size(size.width * fr, size.height), cornerRadius = r)
        }
    })
}
