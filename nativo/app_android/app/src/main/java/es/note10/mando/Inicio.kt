package es.note10.mando

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.cos
import kotlin.math.sin

/** Las secciones del menú principal (0.4.0: azul noche, cian y violeta). */
enum class Seccion(private val txt: Txt, val icono: Icono, val color1: Color, val color2: Color) {
    CAMARA(S.camara, Icono.CAMARA, Color(0xFF22D3EE), Color(0xFF1D4ED8)),
    TRANSCRIPCION(S.transcripcion, Icono.ONDA, Color(0xFFA78BFA), Color(0xFF5B21B6)),
    AJUSTES(S.ajustes, Icono.ENGRANAJE, Color(0xFF7C8BA1), Color(0xFF1E293B)),
    MONITOR(S.monitor, Icono.PORTATIL, Color(0xFF2DD4BF), Color(0xFF0E7490)),
    PERFILES(S.perfiles, Icono.PERFIL, Color(0xFFA78BFA), Color(0xFF0E7490)),
    PRESENTACION(S.presentacion, Icono.DIAPOS, Color(0xFFFBBF24), Color(0xFFC2410C));

    val titulo: String get() = txt.t

    companion object {
        /** Las que salen como tarjeta en el menú (Ajustes se abre con la rueda de la barra; Monitor, con el portátil). */
        val tarjetas = listOf(CAMARA, TRANSCRIPCION)
        /** Sin fallar con un nombre guardado que ya no existe (la 0.4.0 tenía «PC»). */
        fun de(nombre: String?) = entries.firstOrNull { it.name == nombre }
    }
}

/**
 * Barra de arriba: lo de la izquierda, botones extra, portátil, batería y hora. Con [alTocarPortatil] (solo en el
 * menú), el nombre del portátil abre el Monitor del PC.
 */
@Composable
fun BarraSuperior(extra: @Composable () -> Unit = {}, alTocarPortatil: ((TransformOrigin) -> Unit)? = null, izquierda: @Composable () -> Unit) {
    val ctx = LocalContext.current
    var hora by remember { mutableStateOf("") }
    var bateria by remember { mutableIntStateOf(-1) }
    LaunchedEffect(Unit) {
        var n = 0
        while (true) {
            hora = SimpleDateFormat("HH:mm", Locale("es", "ES")).format(Date())
            if (n++ % 30 == 0) bateria = nivelBateria(ctx)
            delay(1000)
        }
    }
    Row(Modifier.fillMaxWidth().height(60.dp).padding(horizontal = 24.dp), verticalAlignment = Alignment.CenterVertically) {
        izquierda()
        Spacer(Modifier.weight(1f))
        if (Enlace.estado.value == Enlace.Estado.CONECTADO && Enlace.activoPc.value != null) {
            BotonActivo()
            Spacer(Modifier.width(12.dp))
        }
        extra()
        EstadoPortatil(alTocarPortatil)
        Spacer(Modifier.width(18.dp))
        // la red del PC (WiFi con sus rayas o cable), al lado de la batería y la hora del móvil
        if (Enlace.estado.value == Enlace.Estado.CONECTADO && Enlace.redTipo.value.isNotEmpty()) {
            IconoRed(Enlace.redTipo.value, Enlace.redBarras.intValue, Modifier.size(22.dp))
            Spacer(Modifier.width(12.dp))
        }
        if (bateria >= 0) Text("$bateria %", color = Tema.suave, fontSize = 14.sp, fontFamily = FontFamily.Monospace)
        Spacer(Modifier.width(18.dp))
        Text(hora, color = Tema.texto, fontSize = 20.sp, fontWeight = FontWeight.Medium, fontFamily = FontFamily.Monospace)
    }
}

/**
 * Mantener activo (0.7.0, con el puente 1.5.0; 8-12-2026): para que el portátil, quieto mientras se trabaja en otro equipo,
 * no se bloquee ni se suspenda. Encendido, el puente mueve el ratón 1 px y lo devuelve cuando el portátil
 * lleva 50 s sin uso. Está en la barra de arriba para verlo desde todas las pantallas; tocarlo lo enciende o lo apaga.
 * El estado lo lleva el puente (empieza apagado y no se guarda); aquí solo se adelanta el cambio hasta que llega.
 */
@Composable
private fun BotonActivo() {
    val on = Enlace.activoPc.value == true
    val haptica = LocalHapticFeedback.current
    val toque = remember { MutableInteractionSource() }
    val pulsada by toque.collectIsPressedAsState()
    val forma = RoundedCornerShape(50)
    Row(Modifier
        .graphicsLayer { val e = if (pulsada) 0.94f else 1f; scaleX = e; scaleY = e }
        .clip(forma)
        .background(if (on) Brush.verticalGradient(listOf(Tema.verde.copy(alpha = 0.26f), Tema.verde.copy(alpha = 0.10f)))
            else Brush.verticalGradient(listOf(Tema.tarjetaClara.copy(alpha = 0.75f), Tema.tarjeta.copy(alpha = 0.6f))))
        .border(1.dp, if (on) Tema.verde.copy(alpha = 0.65f) else Tema.borde, forma)
        .clickable(interactionSource = toque, indication = null) {
            haptica.performHapticFeedback(HapticFeedbackType.LongPress)
            Enlace.activoPc.value = !on
            Enlace.enviar(if (on) "activo no" else "activo si")
        }
        .padding(start = 12.dp, end = 16.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        IconoRaton(on, if (on) Tema.verde else Tema.suave, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(if (on) S.activoSi.t else S.mantenerActivo.t, color = if (on) Tema.texto else Tema.suave, fontSize = 13.sp, maxLines = 1)
    }
}

/** Un ratón: cuerpo redondeado y rueda; encendido, con dos rayitas de movimiento a los lados. */
@Composable
private fun IconoRaton(movimiento: Boolean, color: Color, modifier: Modifier) {
    Spacer(modifier.drawWithCache {
        val w = size.width; val h = size.height; val g = 1.7.dp.toPx()
        val cw = w * 0.46f; val ch = h * 0.80f; val x0 = (w - cw) / 2; val y0 = (h - ch) / 2
        onDrawBehind {
            drawRoundRect(color, Offset(x0, y0), androidx.compose.ui.geometry.Size(cw, ch), androidx.compose.ui.geometry.CornerRadius(cw / 2), style = Stroke(g))
            drawLine(color, Offset(w / 2, y0 + ch * 0.16f), Offset(w / 2, y0 + ch * 0.36f), g, cap = androidx.compose.ui.graphics.StrokeCap.Round)
            if (movimiento) {
                drawLine(color, Offset(w * 0.04f, h * 0.38f), Offset(w * 0.04f, h * 0.62f), g, cap = androidx.compose.ui.graphics.StrokeCap.Round)
                drawLine(color, Offset(w * 0.96f, h * 0.38f), Offset(w * 0.96f, h * 0.62f), g, cap = androidx.compose.ui.graphics.StrokeCap.Round)
            }
        }
    })
}

@Composable
fun EstadoPortatil(alTocar: ((TransformOrigin) -> Unit)? = null) {
    val estado by Enlace.estado
    val (color, texto) = when (estado) {
        Enlace.Estado.CONECTADO -> Tema.verde to (Enlace.equipo.value.ifEmpty { "PC" })
        Enlace.Estado.COMPROBANDO -> Tema.acento to S.comprobando.t
        Enlace.Estado.SIN_PORTATIL -> Tema.gris to S.sinPortatil.t
    }
    val tocable = alTocar != null && estado == Enlace.Estado.CONECTADO
    val haptica = LocalHapticFeedback.current
    val toque = remember { MutableInteractionSource() }
    val pulsada by toque.collectIsPressedAsState()
    val origen = remember { floatArrayOf(0.7f, 0.05f) }
    Row(Modifier
        .onGloballyPositioned { c ->
            val r = c.boundsInRoot(); val raiz = c.findRootCoordinates().size
            if (raiz.width > 0 && raiz.height > 0) { origen[0] = r.center.x / raiz.width; origen[1] = r.center.y / raiz.height }
        }
        .graphicsLayer { val e = if (pulsada) 0.94f else 1f; scaleX = e; scaleY = e }
        .clip(RoundedCornerShape(16.dp)).background(Tema.tarjeta.copy(alpha = 0.6f)).border(1.dp, Tema.borde, RoundedCornerShape(16.dp))
        .clickable(enabled = tocable, interactionSource = toque, indication = null) {
            haptica.performHapticFeedback(HapticFeedbackType.TextHandleMove); alTocar?.invoke(TransformOrigin(origen[0], origen[1]))
        }
        .padding(horizontal = 12.dp, vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(7.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(8.dp))
        DibujoIcono(Icono.PORTATIL, color, Modifier.size(18.dp))
        Spacer(Modifier.width(8.dp))
        Text(texto, color = if (estado == Enlace.Estado.CONECTADO) Tema.texto else Tema.suave, fontSize = 13.sp)
        if (tocable) {
            // tres barritas: «aquí hay un monitor»
            Spacer(Modifier.width(8.dp))
            Spacer(Modifier.size(12.dp).drawWithCache {
                val a = size.width / 5
                onDrawBehind {
                    listOf(0.45f, 1f, 0.7f).forEachIndexed { i, h ->
                        drawRoundRect(Tema.acento, Offset(a * 2 * i, size.height * (1 - h)), androidx.compose.ui.geometry.Size(a, size.height * h),
                            androidx.compose.ui.geometry.CornerRadius(a / 2))
                    }
                }
            })
        }
    }
}

private fun nivelBateria(ctx: Context): Int {
    val i: Intent = ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return -1
    val nivel = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1); val escala = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
    return if (nivel < 0) -1 else nivel * 100 / escala
}

/**
 * La red del PC: WiFi en abanico con las rayas que da Windows (de 0 a 5; se pintan en 4 arcos), un enchufe de red si
 * va por cable, o la WiFi tachada si no hay red.
 */
@Composable
fun IconoRed(tipo: String, barras: Int, modifier: Modifier) {
    Spacer(modifier.drawWithCache {
        val g = 2.dp.toPx()
        onDrawBehind {
            val w = size.width; val h = size.height
            when (tipo) {
                "cable" -> {
                    // conector RJ45: cuerpo, pestaña y cable
                    val cw = w * 0.56f; val ch = h * 0.42f; val x0 = (w - cw) / 2; val y0 = h * 0.12f
                    drawRoundRect(Tema.texto, Offset(x0, y0), androidx.compose.ui.geometry.Size(cw, ch), androidx.compose.ui.geometry.CornerRadius(g), style = Stroke(g))
                    drawRect(Tema.texto, Offset(w * 0.38f, y0 + ch), androidx.compose.ui.geometry.Size(w * 0.24f, h * 0.14f))
                    drawLine(Tema.texto, Offset(w / 2, y0 + ch + h * 0.14f), Offset(w / 2, h * 0.96f), g)
                    for (k in 0 until 3) drawLine(Tema.texto, Offset(x0 + cw * (0.3f + 0.2f * k), y0 + g * 1.6f), Offset(x0 + cw * (0.3f + 0.2f * k), y0 + ch * 0.45f), g * 0.7f)
                }
                else -> {
                    val activos = when { tipo != "wifi" -> 0; barras < 0 -> 4; else -> ((barras * 4 + 4) / 5).coerceIn(if (barras > 0) 1 else 0, 4) }
                    val centro = Offset(w / 2, h * 0.86f)
                    drawCircle(if (activos >= 1) Tema.texto else Tema.gris, g * 0.95f, centro)
                    for (k in 1..3) {
                        val r = h * (0.22f + 0.22f * k)
                        val c = if (activos >= k + 1) Tema.texto else Tema.gris.copy(alpha = 0.55f)
                        drawArc(c, -135f, 90f, false, Offset(centro.x - r, centro.y - r), androidx.compose.ui.geometry.Size(2 * r, 2 * r),
                            style = Stroke(g, cap = androidx.compose.ui.graphics.StrokeCap.Round))
                    }
                    if (tipo != "wifi") drawLine(Tema.rojo, Offset(w * 0.12f, h * 0.12f), Offset(w * 0.88f, h * 0.92f), g)
                }
            }
        }
    })
}

/**
 * El perfil en uso (0.6.0): su avatar (foto, icono o inicial, con el anillo de su color), su nombre y una chapita con un
 * lápiz. Al tocarlo se abren los Perfiles, creciendo desde aquí.
 */
@Composable
private fun Monograma(alTocar: (TransformOrigin) -> Unit) {
    val p = Perfiles.activo()
    val haptica = LocalHapticFeedback.current
    val toque = remember { MutableInteractionSource() }
    val pulsada by toque.collectIsPressedAsState()
    val origen = remember { floatArrayOf(0.1f, 0.05f) }
    Row(Modifier
        .onGloballyPositioned { c ->
            val r = c.boundsInRoot(); val raiz = c.findRootCoordinates().size
            if (raiz.width > 0 && raiz.height > 0) { origen[0] = r.center.x / raiz.width; origen[1] = r.center.y / raiz.height }
        }
        .graphicsLayer { val e = if (pulsada) 0.94f else 1f; scaleX = e; scaleY = e }
        .clickable(interactionSource = toque, indication = null) {
            haptica.performHapticFeedback(HapticFeedbackType.TextHandleMove); alTocar(TransformOrigin(origen[0], origen[1]))
        }, verticalAlignment = Alignment.CenterVertically) {
        Box {
            Avatar(p, 40.dp)
            Box(Modifier.align(Alignment.BottomEnd).offset(x = 3.dp, y = 3.dp).size(17.dp).clip(CircleShape).background(Tema.tarjetaClara)
                .border(1.dp, Tema.borde, CircleShape), contentAlignment = Alignment.Center) {
                Spacer(Modifier.size(11.dp).drawBehind { dibujarLapiz(Tema.texto) })
            }
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.widthIn(max = 280.dp)) {
            Text(p.nombre, color = Tema.texto, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
            Text("MANDO · NOTE 10+", color = Tema.suave, fontSize = 10.sp, letterSpacing = 2.sp, fontFamily = FontFamily.Monospace)
        }
    }
}

/**
 * El menú (0.4.0): arriba dos tarjetas de cristal (Cámara y Transcripción) que se inclinan con el giroscopio y al
 * pulsarlas; debajo, las apps del PC; a la derecha, la música, el volumen y el modo de energía. PC salió del menú
 * (sus cosas ya están aquí) y Ajustes es la rueda de la barra (8-12).
 */
@Composable
fun Inicio(alAbrir: (Seccion, TransformOrigin) -> Unit) {
    val ctx = LocalContext.current
    val animar = !Pref.animacionesReducidas.value && !TranscripcionService.activa
    DisposableEffect(Unit) { Giro.menu(ctx, true); onDispose { Giro.menu(ctx, false) } }
    val entrada = remember { Arranque.entradaMenu }
    LaunchedEffect(Unit) { Arranque.entradaMenu = false }
    val origenRueda = remember { floatArrayOf(0.8f, 0.05f) }
    LaunchedEffect(Unit) { VistaPrevia.toque(); while (true) { delay(5000); VistaPrevia.mirarSueno() } }
    Box(Modifier.fillMaxSize().pointerInput(Unit) {
        // mira los toques sin quitárselos a nadie: cada uno despierta la vista previa de la lente
        awaitPointerEventScope { while (true) { awaitPointerEvent(androidx.compose.ui.input.pointer.PointerEventPass.Initial); VistaPrevia.toque() } }
    }) {
        FondoMalla(animado = animar, paralaje = animar)
        Column(Modifier.fillMaxSize()) {
            BarraSuperior(alTocarPortatil = { o -> alAbrir(Seccion.MONITOR, o) }, extra = {
                Box(Modifier.onGloballyPositioned { c ->
                    val r = c.boundsInRoot(); val raiz = c.findRootCoordinates().size
                    if (raiz.width > 0 && raiz.height > 0) { origenRueda[0] = r.center.x / raiz.width; origenRueda[1] = r.center.y / raiz.height }
                }) {
                    BotonCristal(Icono.ENGRANAJE, Tema.texto, 38.dp) { alAbrir(Seccion.AJUSTES, TransformOrigin(origenRueda[0], origenRueda[1])) }
                }
                Spacer(Modifier.width(10.dp))
                BotonCristal(Icono.APAGAR, Tema.rojo, 38.dp, activo = Enlace.estado.value == Enlace.Estado.CONECTADO) { Enlace.enviar("movil apagar_pantalla") }
                Spacer(Modifier.width(14.dp))
            }) { Monograma { o -> alAbrir(Seccion.PERFILES, o) } }
            BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
                if (maxWidth > maxHeight) {
                    Row(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, bottom = 18.dp)) {
                        Column(Modifier.weight(1f).fillMaxHeight()) {
                            Row(Modifier.fillMaxWidth().weight(1f), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                                Seccion.tarjetas.forEachIndexed { i, s -> Ficha(s, i, entrada, Modifier.weight(1f).fillMaxHeight(), alAbrir) }
                            }
                            Spacer(Modifier.height(14.dp))
                            PanelApps(Modifier.fillMaxWidth().height(148.dp), entrada)
                        }
                        Spacer(Modifier.width(16.dp))
                        PanelMusica(Modifier.width(330.dp).fillMaxHeight(), entrada, alAbrir)
                    }
                } else {
                    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                        Row(Modifier.fillMaxWidth().height(170.dp), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                            Seccion.tarjetas.forEachIndexed { i, s -> Ficha(s, i, entrada, Modifier.weight(1f).fillMaxHeight(), alAbrir) }
                        }
                        Spacer(Modifier.height(14.dp))
                        PanelApps(Modifier.fillMaxWidth().height(220.dp), entrada)
                        Spacer(Modifier.height(14.dp))
                        PanelMusica(Modifier.fillMaxWidth(), entrada, alAbrir)
                    }
                }
            }
        }
    }
    AvisoFlotante()
    HojasDelMenu()
}

/** Lo que se ve debajo del título de cada sección, y si está en vivo (punto rojo). */
@Composable
private fun estadoSeccion(s: Seccion): Pair<String, Boolean> = when (s) {
    Seccion.CAMARA -> Enlace.camara.value.let { c ->
        when {
            c == null -> (if (Enlace.estado.value == Enlace.Estado.CONECTADO) S.asistenteApagado.t else S.sinPortatil.t) to false
            c.optJSONObject("webcam")?.optString("estado") == "en_uso" -> S.webcamEnUso.t to true
            else -> S.webcamLista.t to false
        }
    }
    Seccion.TRANSCRIPCION -> when {
        Transcripcion.fase.value != Transcripcion.Fase.PARADA -> S.escuchando.t to true
        Enlace.grabandoPc.value -> S.grabandoPc.t to true
        else -> S.lista.t to false
    }
    Seccion.AJUSTES -> (Enlace.versionPuente.value.takeIf { it.isNotEmpty() }?.let { S.puenteV.f(it) } ?: "Mando ${Pref.version}") to false
    Seccion.MONITOR -> Enlace.equipo.value to false
    Seccion.PERFILES -> Perfiles.activo().nombre to false
    Seccion.PRESENTACION -> "" to false
}

/**
 * Una sección: cristal de color con brillo arriba, un reflejo que se mueve con el giroscopio y un borde de luz.
 * Al pulsar se hunde hacia el dedo; al abrir, la sección crece desde ella (el origen se le pasa a la transición).
 */
@Composable
private fun Ficha(s: Seccion, indice: Int, entrada: Boolean, modifier: Modifier, alAbrir: (Seccion, TransformOrigin) -> Unit) {
    val haptica = LocalHapticFeedback.current
    val alcance = rememberCoroutineScope()
    val origen = remember { floatArrayOf(0.5f, 0.5f) }
    val aparecer = remember { Animatable(if (entrada) 0f else 1f) }
    LaunchedEffect(Unit) { if (entrada) { delay(70L * indice + 80); aparecer.animateTo(1f, spring(dampingRatio = 0.62f, stiffness = 260f)) } }
    val hundir = remember { Animatable(0f) }
    val punto = remember { floatArrayOf(0.5f, 0.5f) }
    val (estado, enVivo) = estadoSeccion(s)
    val forma = RoundedCornerShape(22.dp)
    // Dos capas: fuera, plana, la entrada y la sombra de color (plana se guarda en caché); dentro, la tarjeta que se
    // inclina, pintada plana en su propia capa (abajo, Offscreen). Medido el 8-12: sin esa capa, los recortes
    // redondeados en perspectiva costaban ~35 ms por fotograma y el menú iba a 26 fps; con ella, a 60.
    Box(
        modifier
            .onGloballyPositioned { c ->
                val r = c.boundsInRoot(); val raiz = c.findRootCoordinates().size
                if (raiz.width > 0 && raiz.height > 0) { origen[0] = r.center.x / raiz.width; origen[1] = r.center.y / raiz.height }
            }
            .graphicsLayer {
                val a = aparecer.value
                alpha = a.coerceIn(0f, 1f)
                translationY = (1f - a) * 46.dp.toPx()
            }
            .shadow(14.dp, forma, ambientColor = s.color1, spotColor = s.color1)
    ) {
    Box(
        Modifier
            .fillMaxSize()
            .graphicsLayer {
                val a = aparecer.value; val h = hundir.value
                rotationX = (1f - a) * 38f - Giro.y.floatValue * 7f + (punto[1] - 0.5f) * 14f * h
                rotationY = Giro.x.floatValue * 9f - (punto[0] - 0.5f) * 14f * h
                scaleX = 1f - 0.045f * h; scaleY = scaleX
                cameraDistance = 14f * density
                // la tarjeta se pinta plana en su propia capa y lo que se inclina es esa imagen: con la perspectiva
                // aplicada a los recortes redondeados, el móvil los rasterizaba a mano en cada fotograma
                compositingStrategy = CompositingStrategy.Offscreen
            }
            .clip(forma)
            .background(Brush.linearGradient(listOf(s.color1.copy(alpha = 0.95f), s.color2)))
            .drawWithCache {
                val brillo = Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.22f), Color.Transparent), 0f, size.height * 0.5f)
                val reflejo = Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.13f), Color.Transparent),
                    Offset(-size.width * 0.35f, 0f), Offset(size.width * 0.15f, size.height))
                onDrawWithContent {
                    drawRect(brillo)
                    // reflejo diagonal que corre con el giroscopio (el mismo degradado, desplazado: nada nuevo por fotograma)
                    val cx = (0.5f + Giro.x.floatValue * 0.45f) * size.width
                    translate(left = cx) { drawRect(reflejo, topLeft = Offset(-cx, 0f), size = size) }
                    if (s == Seccion.CAMARA) dibujarLente(Giro.x.floatValue, Giro.y.floatValue)
                    drawContent()
                    if (s == Seccion.CAMARA && VistaPrevia.enCurso.value != null) dibujarCristalLente(Giro.x.floatValue, Giro.y.floatValue)
                }
            }
            .border(BorderStroke(1.dp, Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.5f), Color.White.copy(alpha = 0.06f)))), forma)
            .pointerInput(Unit) {
                detectTapGestures(
                    onPress = { p ->
                        punto[0] = p.x / size.width; punto[1] = p.y / size.height
                        alcance.launch { hundir.animateTo(1f, tween(110)) }
                        tryAwaitRelease()
                        alcance.launch { hundir.animateTo(0f, spring(dampingRatio = 0.45f, stiffness = 420f)) }
                    },
                    onTap = {
                        haptica.performHapticFeedback(HapticFeedbackType.LongPress)
                        alAbrir(s, TransformOrigin(origen[0], origen[1]))
                    },
                )
            }
            .padding(16.dp),
    ) {
        if (s == Seccion.TRANSCRIPCION) TextoEscribiendose(Modifier.align(Alignment.CenterStart).fillMaxWidth().padding(top = 4.dp),
            !Pref.animacionesReducidas.value)
        if (s == Seccion.CAMARA) LenteViva(Modifier.matchParentSize())
        Box(Modifier.size(44.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.16f))
            .border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape), contentAlignment = Alignment.Center) {
            DibujoIcono(s.icono, Color.White, Modifier.size(25.dp))
        }
        if (enVivo) EnVivo(Modifier.align(Alignment.TopEnd))
        Column(Modifier.align(Alignment.BottomStart)) {
            Text(s.titulo, color = Color.White, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            Text(estado, color = Color.White.copy(alpha = 0.78f), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
    }
}

/** El objetivo de una cámara, en línea fina a la derecha de su tarjeta; se desplaza un poco con el giroscopio. */
private fun DrawScope.dibujarLente(gx: Float, gy: Float) {
    val r = size.height * 0.28f
    val c = Offset(size.width * 0.72f + gx * 6.dp.toPx(), size.height * 0.47f + gy * 4.dp.toPx())
    val fino = 1.5.dp.toPx()
    drawCircle(Color.White.copy(alpha = 0.20f), r, c, style = Stroke(fino))
    drawCircle(Color.White.copy(alpha = 0.10f), r * 0.80f, c, style = Stroke(r * 0.12f))
    drawCircle(Color.Black.copy(alpha = 0.16f), r * 0.66f, c)
    // diafragma: seis láminas
    for (k in 0 until 6) {
        val a = k * (DOS_PI / 6f) + 0.26f
        val p1 = Offset(c.x + cos(a) * r * 0.64f, c.y + sin(a) * r * 0.64f)
        val p2 = Offset(c.x + cos(a + 1.25f) * r * 0.30f, c.y + sin(a + 1.25f) * r * 0.30f)
        drawLine(Color.White.copy(alpha = 0.22f), p1, p2, fino)
    }
    drawCircle(Color.White.copy(alpha = 0.40f), r * 0.07f, Offset(c.x - r * 0.30f, c.y - r * 0.32f))
}

/** Brillo de cristal encima de la imagen de la lente: un arco de luz y un punto, como el reflejo de un objetivo. */
private fun DrawScope.dibujarCristalLente(gx: Float, gy: Float) {
    val r = size.height * 0.28f
    val c = Offset(size.width * 0.72f + gx * 6.dp.toPx(), size.height * 0.47f + gy * 4.dp.toPx())
    val ri = r * 0.74f
    drawCircle(Brush.radialGradient(listOf(Color.Transparent, Color(0x55000000)), c, ri), ri, c)   // viñeta
    drawArc(Color.White.copy(alpha = 0.28f), 200f, 70f, false, Offset(c.x - ri * 0.82f, c.y - ri * 0.82f),
        androidx.compose.ui.geometry.Size(ri * 1.64f, ri * 1.64f), style = Stroke(1.6.dp.toPx(), cap = androidx.compose.ui.graphics.StrokeCap.Round))
    drawCircle(Color.White.copy(alpha = 0.55f), r * 0.05f, Offset(c.x - ri * 0.42f, c.y - ri * 0.46f))
}

/**
 * La imagen de verdad de la cámara del móvil dentro de la lente de la tarjeta (8-12): la lente que tenga elegida
 * la webcam, translúcida y con el reflejo encima. Solo con permiso, sin transcribir y si se ha tocado la pantalla en
 * los últimos 2 min (en el soporte no se queda la cámara encendida horas). Lo demás lo vigila VistaPrevia.
 */
@Composable
private fun LenteViva(modifier: Modifier) {
    val ctx = LocalContext.current
    val ajustes = Enlace.camara.value?.optJSONObject("ajustes")
    if (!VistaPrevia.permiso(ctx) || VistaPrevia.dormida.value || TranscripcionService.activa || ajustes == null) return
    BoxWithConstraints(modifier) {
        val p = 16.dp                                    // el relleno de la tarjeta
        val ancho = maxWidth + p * 2; val alto = maxHeight + p * 2
        val r = alto * 0.28f * 0.74f                      // por dentro del anillo grueso del dibujo
        val x = ancho * 0.72f - p - r; val y = alto * 0.47f - p - r
        VistaCamara(ajustes.optString("camara", "front"), ajustes.optBoolean("espejo"), false,
            Modifier.offset(x, y).size(r * 2)
                .graphicsLayer { translationX = Giro.x.floatValue * 6.dp.toPx(); translationY = Giro.y.floatValue * 4.dp.toPx(); alpha = 0.88f }
                .clip(CircleShape))
    }
}

/** Frases de muestra para la tarjeta de Transcripción (inglés y castellano). */
private class FraseDemo(val voz: Int, val texto: String)
private val DEMO = listOf(
    FraseDemo(1, "Good morning! How was your weekend?"),
    FraseDemo(0, "Great, I went hiking in the Pyrenees."),
    FraseDemo(1, "¿Repasamos el pasado simple?"),
    FraseDemo(0, "Sí, he practicado toda la semana."),
    FraseDemo(2, "Let's start with irregular verbs."),
    FraseDemo(0, "I wrote, I read, I spoke…"),
)

/**
 * Texto que se va escribiendo, como una transcripción en directo. Si hay una de verdad en marcha, enseña sus últimas
 * frases; si no, unas de muestra. Solo se recompone este trocito (unas 25 veces por segundo mientras escribe).
 */
@Composable
private fun TextoEscribiendose(modifier: Modifier, animar: Boolean) {
    val vivo = Transcripcion.fase.value == Transcripcion.Fase.ESCUCHANDO
    Column(modifier, verticalArrangement = Arrangement.spacedBy(2.dp)) {
        if (vivo) {
            val ultimas = Transcripcion.lineas.takeLast(2)
            ultimas.forEachIndexed { k, l -> LineaMini(l.hablante == Refinador.YO, if (l.hablante == Refinador.YO) 0 else l.hablante + 1, l.texto,
                if (k == ultimas.size - 1) 0.70f else 0.45f) }
            val p = Transcripcion.parcial.value
            if (p.isNotEmpty()) LineaMini(false, -1, p, 1f, cursor = true)
        } else {
            var hechas by remember { mutableStateOf(DEMO.takeLast(2)) }
            var i by remember { mutableIntStateOf(0) }
            // cuántas letras se ven: se lee solo al dibujar, así escribir no recompone nada
            val n = remember { mutableIntStateOf(if (animar) 0 else 1000) }
            if (animar) LaunchedEffect(Unit) {
                while (true) {
                    val f = DEMO[i % DEMO.size]
                    for (k in 1..f.texto.length) { n.intValue = k; delay(if (f.texto[k - 1] == ' ') 75L else 40L) }
                    delay(1200)
                    hechas = (hechas + f).takeLast(2); n.intValue = 0; i++
                    delay(250)
                }
            }
            hechas.forEachIndexed { k, f -> LineaMini(f.voz == 0, f.voz, f.texto, if (k == hechas.size - 1) 0.62f else 0.36f) }
            val actual = DEMO[i % DEMO.size]
            LineaEscribiendose(actual.voz == 0, actual.voz, actual.texto, { n.intValue }, animar)
        }
    }
}

@Composable
private fun LineaEscribiendose(yo: Boolean, voz: Int, texto: String, letras: () -> Int, cursor: Boolean) {
    val medidor = rememberTextMeasurer()
    val estilo = TextStyle(color = Color.White, fontSize = 12.sp)
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (yo) S.yo.t else S.voz.f(voz), color = if (yo) Color(0xFFBBF7D0) else Color(0xFFBAE6FD),
            fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.width(40.dp))
        Spacer(Modifier.weight(1f).height(16.dp).drawWithCache {
            val capa = medidor.measure(texto, estilo, overflow = TextOverflow.Clip, softWrap = false, maxLines = 1,
                constraints = androidx.compose.ui.unit.Constraints(maxWidth = size.width.toInt().coerceAtLeast(1)))
            val alto = capa.size.height.toFloat()
            val arriba = (size.height - alto) / 2
            onDrawBehind {
                val k = letras().coerceIn(0, texto.length)
                val x = if (k == 0) 0f else capa.getHorizontalPosition(k, true).coerceAtMost(size.width)
                clipRect(right = x) { drawText(capa, topLeft = Offset(0f, arriba)) }
                if (cursor) drawRect(Color.White, Offset(x + 1.dp.toPx(), arriba + alto * 0.12f), androidx.compose.ui.geometry.Size(2.dp.toPx(), alto * 0.76f))
            }
        })
    }
}

@Composable
private fun LineaMini(yo: Boolean, voz: Int, texto: String, alfa: Float, cursor: Boolean = false) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (yo) S.yo.t else if (voz > 0) S.voz.f(voz) else "…", color = (if (yo) Color(0xFFBBF7D0) else Color(0xFFBAE6FD)).copy(alpha = alfa),
            fontSize = 10.sp, fontWeight = FontWeight.Bold, maxLines = 1, modifier = Modifier.width(40.dp))
        Text(texto + if (cursor) "▍" else "", color = Color.White.copy(alpha = alfa), fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** El icono de YouTube (su rectángulo rojo con el triángulo blanco), para la app de la lista que abre YouTube. */
@Composable
fun IconoYoutube(modifier: Modifier) {
    Spacer(modifier.drawWithCache {
        val w = size.width; val h = w * 0.70f
        val arriba = (size.height - h) / 2
        val cx = w / 2; val cy = size.height / 2
        val triangulo = androidx.compose.ui.graphics.Path().apply {
            moveTo(cx - h * 0.17f, cy - h * 0.22f); lineTo(cx + h * 0.24f, cy); lineTo(cx - h * 0.17f, cy + h * 0.22f); close()
        }
        onDrawBehind {
            drawRoundRect(Color(0xFFFF0000), Offset(0f, arriba), androidx.compose.ui.geometry.Size(w, h), androidx.compose.ui.geometry.CornerRadius(h * 0.28f))
            drawPath(triangulo, Color.White)
        }
    })
}

private fun esYoutube(a: Enlace.AppPc) = a.id == "youtube" || a.nombre.equals("YouTube", ignoreCase = true)

/** Punto rojo que late: solo existe mientras algo está en vivo. */
@Composable
private fun EnVivo(modifier: Modifier) {
    val pulso = rememberInfiniteTransition(label = "vivo")
    val a by pulso.animateFloat(0.35f, 1f, infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "a")
    Box(modifier.size(22.dp).clip(CircleShape).background(Color(0x55000000)), contentAlignment = Alignment.Center) {
        Box(Modifier.size(9.dp).alpha(a).clip(CircleShape).background(Tema.rojo))
    }
}

/** Panel de cristal oscuro con su título. */
@Composable
fun PanelCristal(titulo: String, modifier: Modifier, derecha: @Composable () -> Unit = {}, contenido: @Composable ColumnScope.() -> Unit) {
    Column(modifier.clip(RoundedCornerShape(20.dp)).background(Tema.tarjeta.copy(alpha = 0.78f)).border(1.dp, Tema.borde, RoundedCornerShape(20.dp))
        .padding(horizontal = 16.dp, vertical = 12.dp)) {
        if (titulo.isNotEmpty()) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(titulo.uppercase(), color = Tema.suave, fontSize = 11.sp, letterSpacing = 2.sp, fontWeight = FontWeight.Medium)
                Spacer(Modifier.weight(1f))
                derecha()
            }
            Spacer(Modifier.height(8.dp))
        }
        contenido()
    }
}

/**
 * Abrir en el portátil las apps de apps.txt: solo los iconos, juntos (8-12: «se sabe qué son»). De vez en
 * cuando uno hace algo (un brillo que lo cruza, un pequeño salto, un anillo de luz o un meneo) para darle vida; el
 * avance se lee solo al dibujar, así que no recompone la rejilla en cada fotograma.
 */
@Composable
fun PanelApps(modifier: Modifier, entrada: Boolean = false) {
    val haptica = LocalHapticFeedback.current
    var ultima by rememberSaveable { mutableStateOf("") }
    val conectado = Enlace.estado.value == Enlace.Estado.CONECTADO
    val animar = !Pref.animacionesReducidas.value && !TranscripcionService.activa
    var efecto by remember { mutableStateOf(-1 to 0) }          // (qué icono, qué efecto)
    val avance = remember { Animatable(0f) }
    if (animar && conectado && Enlace.apps.isNotEmpty()) LaunchedEffect(Enlace.apps.size) {
        val azar = java.util.Random()
        delay(2500)
        while (true) {
            val n = Enlace.apps.size
            if (n > 0) {
                val tipo = azar.nextInt(4)
                efecto = azar.nextInt(n) to tipo
                avance.snapTo(0f)
                avance.animateTo(1f, tween(if (tipo == 0) 900 else 700, easing = FastOutSlowInEasing))
                efecto = -1 to 0
            }
            delay(2200L + azar.nextInt(3200))
        }
    }
    PanelCristal("", modifier) {
        when {
            !conectado -> Text(S.sinPortatilApps.t, color = Tema.suave, fontSize = 13.sp)
            Enlace.apps.isEmpty() -> Text(S.sinApps.t, color = Tema.suave, fontSize = 13.sp)
            else -> LazyVerticalGrid(GridCells.Adaptive(58.dp), contentPadding = PaddingValues(vertical = 2.dp),
                horizontalArrangement = Arrangement.spacedBy(4.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                itemsIndexed(Enlace.apps, key = { _, a -> a.id }) { i, a ->
                    val aparecer = remember { Animatable(if (entrada) 0f else 1f) }
                    LaunchedEffect(Unit) { if (entrada) { delay(320L + 35L * i); aparecer.animateTo(1f, tween(360, easing = FastOutSlowInEasing)) } }
                    val toque = remember { MutableInteractionSource() }
                    val pulsada by toque.collectIsPressedAsState()
                    val tipo = if (efecto.first == i) efecto.second else -1
                    val forma = RoundedCornerShape(15.dp)
                    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
                        Box(Modifier.size(52.dp)
                            .graphicsLayer {
                                val p = if (tipo >= 0) avance.value else 0f
                                alpha = aparecer.value; translationY = (1f - aparecer.value) * 18.dp.toPx()
                                val salto = if (tipo == 1) 1f + 0.14f * sin(p * PI_F) else 1f
                                val e = (if (pulsada) 0.9f else 1f) * salto; scaleX = e; scaleY = e
                                rotationZ = if (tipo == 3) sin(p * 4f * PI_F) * 9f * (1f - p) else 0f
                            }
                            .drawBehind {
                                // anillo de luz que se abre
                                if (tipo == 2) {
                                    val p = avance.value
                                    drawRoundRect(Tema.acento.copy(alpha = 0.55f * (1f - p)), Offset(-6.dp.toPx() * p, -6.dp.toPx() * p),
                                        androidx.compose.ui.geometry.Size(size.width + 12.dp.toPx() * p, size.height + 12.dp.toPx() * p),
                                        androidx.compose.ui.geometry.CornerRadius(15.dp.toPx() + 6.dp.toPx() * p), style = Stroke(2.dp.toPx()))
                                }
                            }
                            .clip(forma)
                            .background(Tema.tarjetaClara.copy(alpha = 0.9f))
                            .border(if (ultima == a.id) 1.5.dp else 1.dp, if (ultima == a.id) Tema.acento else Tema.borde, forma)
                            .drawWithContent {
                                drawContent()
                                // brillo que cruza el icono en diagonal
                                if (tipo == 0) {
                                    val x = -size.width + avance.value * size.width * 2.6f
                                    drawRect(Brush.linearGradient(listOf(Color.Transparent, Color.White.copy(alpha = 0.45f), Color.Transparent),
                                        Offset(x, 0f), Offset(x + size.width * 0.7f, size.height)))
                                }
                            }
                            .clickable(interactionSource = toque, indication = null) {
                                haptica.performHapticFeedback(HapticFeedbackType.LongPress)
                                ultima = a.id
                                // VS Code (0.8.0): primero sus proyectos recientes, si el puente los sabe leer
                                if (a.id == "vscode" && Enlace.herramientas.value) Hojas.abrir("vscode") else Enlace.enviar("abrir ${a.id}")
                            }
                            .semantics { contentDescription = a.nombre },
                            contentAlignment = Alignment.Center) {
                            val icono = a.icono
                            if (esYoutube(a)) IconoYoutube(Modifier.size(32.dp))
                            else if (icono != null) Image(icono, null, Modifier.size(32.dp))
                            else Box(Modifier.size(32.dp).clip(RoundedCornerShape(9.dp))
                                .background(Brush.linearGradient(listOf(colorDe(a.id), colorDe(a.id).copy(alpha = 0.55f)))), contentAlignment = Alignment.Center) {
                                Text(a.nombre.take(1).uppercase(), color = Color.White, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                            }
                        }
                    }
                }
            }
        }
    }
}

private const val PI_F = 3.1415927f

private fun colorDe(id: String): Color {
    val paleta = listOf(Tema.acento, Tema.violeta, Color(0xFF3B82F6), Tema.turquesa, Color(0xFFF59E0B), Color(0xFFEC4899))
    return paleta[(id.hashCode() and 0x7fffffff) % paleta.size]
}

/** Música y volumen del portátil (antes dentro de PC). La salida de audio y el modo de energía llegan en el paso 3. */
@Composable
fun PanelMusica(modifier: Modifier, entrada: Boolean = false, alAbrir: (Seccion, TransformOrigin) -> Unit = { _, _ -> }) {
    val vol by Enlace.volumen
    val silencio by Enlace.silencio
    val conectado = Enlace.estado.value == Enlace.Estado.CONECTADO
    var arrastrando by remember { mutableStateOf(false) }
    var valor by remember { mutableFloatStateOf(0f) }
    LaunchedEffect(vol) { if (!arrastrando && vol >= 0) valor = vol.toFloat() }
    val aparecer = remember { Animatable(if (entrada) 0f else 1f) }
    LaunchedEffect(Unit) { if (entrada) { delay(380); aparecer.animateTo(1f, tween(420, easing = FastOutSlowInEasing)) } }
    PanelCristal(S.musicaVolumen.t, modifier.graphicsLayer { alpha = aparecer.value; translationX = (1f - aparecer.value) * 30.dp.toPx() }, derecha = {
        Text(if (!conectado) "—" else if (silencio) "Silencio" else if (vol >= 0) "${valor.toInt()} %" else "",
            color = if (silencio) Tema.rojo else Tema.acento, fontSize = 13.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
    }) {
        Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(18.dp)) {
                BotonCristal(Icono.ANTERIOR, Tema.texto, 46.dp, conectado) { Enlace.enviar("media anterior") }
                BotonPrincipal(Icono.PLAY_PAUSA, if (Enlace.herramientas.value) 56.dp else 64.dp, conectado) { Enlace.enviar("media play") }
                BotonCristal(Icono.SIGUIENTE, Tema.texto, 46.dp, conectado) { Enlace.enviar("media siguiente") }
            }
            Slider(
                value = valor, valueRange = 0f..100f, enabled = conectado && vol >= 0,
                onValueChange = { arrastrando = true; valor = it },
                onValueChangeFinished = { arrastrando = false; Enlace.enviar("volumen ${valor.toInt()}") },
                colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Tema.acento, inactiveTrackColor = Tema.tarjetaClara),
                modifier = Modifier.padding(top = 4.dp),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(22.dp)) {
                BotonCristal(Icono.VOL_MENOS, Tema.texto, 42.dp, conectado) { Enlace.enviar("volumen bajar") }
                BotonCristal(Icono.SILENCIO, if (silencio) Tema.rojo else Tema.texto, 42.dp, conectado) { Enlace.enviar("silencio cambiar") }
                BotonCristal(Icono.VOL_MAS, Tema.texto, 42.dp, conectado) { Enlace.enviar("volumen subir") }
                // la salida de audio (0.8.0): su icono dice por dónde suena; al tocarlo, la lista
                if (Enlace.herramientas.value) BotonCristal(iconoSalida(Enlace.salidaTipo.value), Tema.acento, 42.dp, conectado) { Hojas.abrir("salidas") }
            }
            if (Enlace.energia.value.isNotEmpty()) {
                Spacer(Modifier.height(10.dp))
                ModosEnergia(conectado)
            }
            if (Enlace.herramientas.value) {
                Spacer(Modifier.height(10.dp))
                FilaHerramientas(alAbrir)
            }
        }
    }
}

/** Los tres modos de energía de Windows, como un selector de tres: el que está puesto, iluminado. */
@Composable
private fun ModosEnergia(activo: Boolean) {
    val haptica = LocalHapticFeedback.current
    val actual = Enlace.energia.value
    Column(Modifier.fillMaxWidth()) {
        Text(S.modoEnergia.t.uppercase(), color = Tema.suave, fontSize = 10.sp, letterSpacing = 2.sp, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
        Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Tema.fondoProfundo.copy(alpha = 0.55f))
            .border(1.dp, Tema.borde, RoundedCornerShape(16.dp)).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(4.dp)) {
            listOf(Triple("eficiencia", S.eficiencia, Tema.verde), Triple("equilibrado", S.equilibrado, Tema.acento), Triple("rendimiento", S.rendimiento, Tema.ambar))
                .forEach { (id, nombre, color) ->
                    val elegido = actual == id
                    Column(Modifier.weight(1f).clip(RoundedCornerShape(12.dp))
                        .background(if (elegido) Brush.verticalGradient(listOf(color.copy(alpha = 0.32f), color.copy(alpha = 0.14f))) else Brush.verticalGradient(listOf(Color.Transparent, Color.Transparent)))
                        .border(1.dp, if (elegido) color.copy(alpha = 0.7f) else Color.Transparent, RoundedCornerShape(12.dp))
                        .clickable(enabled = activo && !elegido) { haptica.performHapticFeedback(HapticFeedbackType.LongPress); Enlace.enviar("energia $id") }
                        .padding(vertical = 5.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        IconoEnergia(id, if (elegido) color else Tema.suave, Modifier.size(18.dp))
                        Text(nombre.t, color = if (elegido) Tema.texto else Tema.suave, fontSize = 10.5.sp, maxLines = 1, modifier = Modifier.padding(top = 3.dp))
                    }
                }
        }
    }
}

/** Hoja (eficiencia), balanza (equilibrado) o rayo (rendimiento). */
@Composable
private fun IconoEnergia(id: String, color: Color, modifier: Modifier) {
    Spacer(modifier.drawWithCache {
        val w = size.width; val h = size.height; val g = 1.8.dp.toPx()
        val trazo = Stroke(g, cap = androidx.compose.ui.graphics.StrokeCap.Round, join = androidx.compose.ui.graphics.StrokeJoin.Round)
        val p = androidx.compose.ui.graphics.Path()
        when (id) {
            "eficiencia" -> { p.moveTo(w * 0.18f, h * 0.84f); p.cubicTo(w * 0.10f, h * 0.30f, w * 0.50f, h * 0.10f, w * 0.88f, h * 0.12f)
                p.cubicTo(w * 0.90f, h * 0.55f, w * 0.62f, h * 0.88f, w * 0.18f, h * 0.84f); p.moveTo(w * 0.18f, h * 0.84f); p.lineTo(w * 0.62f, h * 0.40f) }
            "rendimiento" -> { p.moveTo(w * 0.58f, h * 0.06f); p.lineTo(w * 0.22f, h * 0.56f); p.lineTo(w * 0.50f, h * 0.56f)
                p.lineTo(w * 0.42f, h * 0.94f); p.lineTo(w * 0.80f, h * 0.42f); p.lineTo(w * 0.52f, h * 0.42f); p.close() }
            else -> { p.moveTo(w * 0.5f, h * 0.12f); p.lineTo(w * 0.5f, h * 0.88f); p.moveTo(w * 0.30f, h * 0.88f); p.lineTo(w * 0.70f, h * 0.88f)
                p.moveTo(w * 0.14f, h * 0.28f); p.lineTo(w * 0.86f, h * 0.28f)
                p.moveTo(w * 0.14f, h * 0.28f); p.lineTo(w * 0.04f, h * 0.56f); p.lineTo(w * 0.26f, h * 0.56f); p.close()
                p.moveTo(w * 0.86f, h * 0.28f); p.lineTo(w * 0.74f, h * 0.56f); p.lineTo(w * 0.96f, h * 0.56f); p.close() }
        }
        onDrawBehind { drawPath(p, color, style = trazo) }
    })
}

/** Botón redondo de cristal (sin texto). */
@Composable
fun BotonCristal(icono: Icono, color: Color, tam: Dp, activo: Boolean = true, alPulsar: () -> Unit) {
    val haptica = LocalHapticFeedback.current
    val toque = remember { MutableInteractionSource() }
    val pulsada by toque.collectIsPressedAsState()
    Box(
        Modifier.size(tam).graphicsLayer { val e = if (pulsada) 0.9f else 1f; scaleX = e; scaleY = e }
            .clip(CircleShape).background(Tema.tarjetaClara.copy(alpha = 0.85f)).border(1.dp, Tema.borde, CircleShape)
            .clickable(enabled = activo, interactionSource = toque, indication = null) { haptica.performHapticFeedback(HapticFeedbackType.TextHandleMove); alPulsar() },
        contentAlignment = Alignment.Center,
    ) {
        DibujoIcono(icono, if (activo) color else Tema.gris, Modifier.size(tam * 0.44f))
    }
}

/** El botón grande (reproducir): degradado cian–violeta con halo. */
@Composable
private fun BotonPrincipal(icono: Icono, tam: Dp, activo: Boolean, alPulsar: () -> Unit) {
    val haptica = LocalHapticFeedback.current
    val toque = remember { MutableInteractionSource() }
    val pulsada by toque.collectIsPressedAsState()
    Box(
        Modifier.size(tam).graphicsLayer { val e = if (pulsada) 0.9f else 1f; scaleX = e; scaleY = e }
            .shadow(if (activo) 14.dp else 0.dp, CircleShape, ambientColor = Tema.acento, spotColor = Tema.acento)
            .clip(CircleShape).background(if (activo) Brush.linearGradient(listOf(Tema.acento, Tema.violeta)) else Brush.linearGradient(listOf(Tema.tarjetaClara, Tema.tarjetaClara)))
            .clickable(enabled = activo, interactionSource = toque, indication = null) { haptica.performHapticFeedback(HapticFeedbackType.LongPress); alPulsar() },
        contentAlignment = Alignment.Center,
    ) {
        DibujoIcono(icono, if (activo) Color.White else Tema.gris, Modifier.size(tam * 0.42f))
    }
}

/** Botón redondo con texto debajo (lo usan Cámara y otras secciones). */
@Composable
fun BotonRedondo(icono: Icono, texto: String, color: Color, activo: Boolean = true, tam: Dp = 52.dp, alPulsar: () -> Unit) {
    Column(Modifier.padding(horizontal = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        BotonCristal(icono, color, tam, activo, alPulsar)
        Text(texto, color = if (activo) Tema.suave else Tema.gris, fontSize = 11.sp, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 4.dp))
    }
}

/** Cabecera de cada sección: volver, icono y título, y el estado del portátil. */
@Composable
fun CabeceraSeccion(s: Seccion, alVolver: () -> Unit) {
    BarraSuperior {
        BotonCristal(Icono.ATRAS, Tema.texto, 42.dp, alPulsar = alVolver)
        Spacer(Modifier.width(16.dp))
        Box(Modifier.size(34.dp).shadow(8.dp, RoundedCornerShape(10.dp), ambientColor = s.color1, spotColor = s.color1)
            .clip(RoundedCornerShape(10.dp)).background(Brush.linearGradient(listOf(s.color1, s.color2))),
            contentAlignment = Alignment.Center) {
            DibujoIcono(s.icono, Color.White, Modifier.size(20.dp))
        }
        Spacer(Modifier.width(12.dp))
        Text(s.titulo, color = Tema.texto, fontSize = 21.sp, fontWeight = FontWeight.SemiBold)
    }
}

/** Aviso corto del portátil («Abriendo Spotify»), abajo en el centro. */
@Composable
fun AvisoFlotante() {
    val aviso by Enlace.aviso
    var visible by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(aviso) {
        val a = aviso ?: return@LaunchedEffect
        // Solo si es de ahora: al abrir otra sección no se vuelve a enseñar el último aviso.
        val resta = 2500 - (System.currentTimeMillis() - a.first)
        if (resta <= 0) return@LaunchedEffect
        visible = a.second; delay(resta); visible = null
    }
    val t = visible ?: return
    Box(Modifier.fillMaxSize().padding(bottom = 40.dp), contentAlignment = Alignment.BottomCenter) {
        Text(t, color = Tema.texto, fontSize = 14.sp,
            modifier = Modifier.clip(RoundedCornerShape(24.dp)).background(Tema.tarjeta.copy(alpha = 0.95f)).border(1.dp, Tema.borde, RoundedCornerShape(24.dp))
                .padding(horizontal = 20.dp, vertical = 10.dp))
    }
}
