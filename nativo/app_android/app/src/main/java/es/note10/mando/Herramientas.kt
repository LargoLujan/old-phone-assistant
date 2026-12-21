package es.note10.mando

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.findRootCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import java.util.Locale

/*
 * Herramientas del PC (0.8.0, con el puente 1.6.0; elegidas el 8-12-2026):
 *  - la salida de audio (altavoces, cascos...) con un botón más en Música y volumen;
 *  - Bloquear el PC (dos toques), Silenciar el micrófono y Presentar, en una fila al pie de ese panel;
 *  - los proyectos recientes de VS Code al tocar su icono.
 * Todo son órdenes cerradas: el móvil nunca manda rutas ni ids de Windows (salida0, proy0...).
 */

/** La hoja de cristal abierta encima del menú: «salidas», «vscode» o ninguna. */
object Hojas {
    val abierta = mutableStateOf<String?>(null)

    fun abrir(cual: String) {
        if (cual == "vscode") Enlace.proyectosRecibidos.value = false
        abierta.value = cual
    }

    /** Pide al portátil la lista de la hoja: al abrirla y otra vez si el enlace vuelve con ella abierta,
     *  porque los id (salidaN, proyN) son de cada conexión y los de antes ya no valen. */
    fun pedirLista(cual: String) {
        when (cual) {
            "salidas" -> Enlace.enviar("salida lista")
            "vscode" -> Enlace.enviar("vscode lista")
        }
    }

    fun cerrar() { abierta.value = null }
}

/** El icono de una salida de audio según lo que dice Windows de ella. */
fun iconoSalida(tipo: String) = when (tipo) {
    "cascos" -> Icono.CASCOS
    "auriculares" -> Icono.AURICULARES
    "pantalla" -> Icono.PC
    else -> Icono.ALTAVOZ_ONDAS
}

/** Las hojas del menú, encima de todo: un velo oscuro y el cristal en medio. Se cierran tocando fuera o con Atrás. */
@Composable
fun HojasDelMenu() {
    val cual = Hojas.abierta.value
    var ultima by remember { mutableStateOf("salidas") }
    if (cual != null) ultima = cual
    val conectado = Enlace.estado.value == Enlace.Estado.CONECTADO
    LaunchedEffect(cual, conectado) { if (cual != null && conectado) Hojas.pedirLista(cual) }
    BackHandler(enabled = cual != null) { Hojas.cerrar() }
    AnimatedVisibility(visible = cual != null, enter = fadeIn(tween(180)), exit = fadeOut(tween(160))) {
        Box(Modifier.fillMaxSize().background(Color(0xB803060D))
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { Hojas.cerrar() },
            contentAlignment = Alignment.Center) {
            AnimatedVisibility(visible = cual != null, enter = scaleIn(tween(240, easing = FastOutSlowInEasing), initialScale = 0.92f),
                exit = scaleOut(tween(160), targetScale = 0.96f)) {
                val forma = RoundedCornerShape(22.dp)
                Column(Modifier.widthIn(max = 560.dp).fillMaxWidth(0.6f).heightIn(max = 330.dp)
                    .clip(forma)
                    .background(Brush.verticalGradient(listOf(Tema.tarjetaClara.copy(alpha = 0.98f), Tema.tarjeta.copy(alpha = 0.98f))))
                    .border(1.dp, Tema.borde, forma)
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) {}   // los toques dentro no la cierran
                    .padding(horizontal = 20.dp, vertical = 16.dp)) {
                    if (ultima == "vscode") HojaVsCode() else HojaSalidas()
                }
            }
        }
    }
}

@Composable
private fun TituloHoja(titulo: String, sub: String, icono: Icono? = null, imagen: ImageBitmap? = null) {
    Row(Modifier.padding(bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        when {
            imagen != null -> Image(imagen, null, Modifier.size(26.dp))
            icono != null -> DibujoIcono(icono, Tema.acento, Modifier.size(24.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(titulo, color = Tema.texto, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            if (sub.isNotEmpty()) Text(sub, color = Tema.suave, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun FilaHoja(icono: Icono?, titulo: String, detalle: String, elegida: Boolean, etiqueta: String = "", alPulsar: () -> Unit) {
    val haptica = LocalHapticFeedback.current
    val forma = RoundedCornerShape(14.dp)
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp).clip(forma)
        .background(if (elegida) Tema.acento.copy(alpha = 0.14f) else Tema.fondoProfundo.copy(alpha = 0.35f))
        .border(1.dp, if (elegida) Tema.acento.copy(alpha = 0.7f) else Tema.borde, forma)
        .clickable { haptica.performHapticFeedback(HapticFeedbackType.LongPress); alPulsar() }
        .padding(horizontal = 14.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        if (icono != null) {
            DibujoIcono(icono, if (elegida) Tema.acento else Tema.suave, Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
        }
        Column(Modifier.weight(1f)) {
            Text(titulo, color = Tema.texto, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (detalle.isNotEmpty()) Text(detalle, color = Tema.suave, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, fontFamily = FontFamily.Monospace)
        }
        if (etiqueta.isNotEmpty()) { Spacer(Modifier.width(8.dp)); Text(etiqueta, color = Tema.violeta, fontSize = 10.sp, letterSpacing = 1.sp) }
        if (elegida) { Spacer(Modifier.width(10.dp)); Box(Modifier.size(8.dp).clip(CircleShape).background(Tema.acento)) }
    }
}

@Composable
private fun HojaSalidas() {
    TituloHoja(S.salidaAudio.t, Enlace.salidaNombre.value, icono = iconoSalida(Enlace.salidaTipo.value))
    if (Enlace.salidas.isEmpty()) Text(S.leyendo.t, color = Tema.suave, fontSize = 13.sp)
    else LazyColumn {
        items(Enlace.salidas, key = { it.id }) { s ->
            val elegida = s.id == Enlace.salidaElegida.value
            FilaHoja(iconoSalida(s.tipo), s.nombre, "", elegida) {
                if (!elegida) { Enlace.salidaElegida.value = s.id; Enlace.enviar("salida elegir ${s.id}") }
                Hojas.cerrar()
            }
        }
    }
}

@Composable
private fun HojaVsCode() {
    TituloHoja("Visual Studio Code", S.proyectosRecientes.t, imagen = Enlace.apps.firstOrNull { it.id == "vscode" }?.icono)
    LazyColumn {
        item { FilaHoja(Icono.PC, S.abrirVsCode.t, "", false) { Enlace.enviar("abrir vscode"); Hojas.cerrar() } }
        when {
            !Enlace.proyectosRecibidos.value -> item { Text(S.leyendo.t, color = Tema.suave, fontSize = 13.sp, modifier = Modifier.padding(8.dp)) }
            Enlace.proyectos.isEmpty() -> item { Text(S.sinProyectos.t, color = Tema.suave, fontSize = 13.sp, modifier = Modifier.padding(8.dp)) }
            else -> items(Enlace.proyectos, key = { it.id }) { p ->
                FilaHoja(Icono.CARPETA, p.nombre, p.detalle, false, if (p.espacio) S.espacioTrabajo.t.uppercase() else "") {
                    Enlace.enviar("vscode abrir ${p.id}"); Hojas.cerrar()
                }
            }
        }
    }
}

/** La fila de herramientas, al pie de Música y volumen. */
@Composable
fun FilaHerramientas(alAbrir: (Seccion, TransformOrigin) -> Unit) {
    val conectado = Enlace.estado.value == Enlace.Estado.CONECTADO
    var confirmar by remember { mutableStateOf(false) }
    LaunchedEffect(confirmar) { if (confirmar) { delay(3000); confirmar = false } }
    val origen = remember { floatArrayOf(0.85f, 0.85f) }
    Column(Modifier.fillMaxWidth()) {
        Text(S.herramientas.t.uppercase(), color = Tema.suave, fontSize = 10.sp, letterSpacing = 2.sp, modifier = Modifier.padding(start = 4.dp, bottom = 4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            // bloquear: el primer toque pregunta y el segundo (en 3 s) bloquea, para que un roce no bloquee el portátil
            Pastilla(Icono.CANDADO, if (confirmar) S.seguro.t else S.bloquear.t, if (confirmar) Tema.ambar else Tema.texto, confirmar, conectado, Modifier.weight(1f)) {
                if (confirmar) { confirmar = false; Enlace.enviar("pc bloquear") } else confirmar = true
            }
            val mudo = Enlace.microSilencio.value
            Pastilla(if (mudo) Icono.MICRO_NO else Icono.MICRO, if (mudo) S.microSilenciado.t else S.micro.t, if (mudo) Tema.rojo else Tema.texto,
                mudo, conectado && Enlace.hayMicro.value, Modifier.weight(1f)) {
                Enlace.microSilencio.value = !mudo
                Enlace.enviar(if (mudo) "micro silencio no" else "micro silencio si")
            }
            Pastilla(Icono.DIAPOS, S.presentar.t, Tema.texto, false, conectado, Modifier.weight(1f).onGloballyPositioned { c ->
                val r = c.boundsInRoot(); val raiz = c.findRootCoordinates().size
                if (raiz.width > 0 && raiz.height > 0) { origen[0] = r.center.x / raiz.width; origen[1] = r.center.y / raiz.height }
            }) { alAbrir(Seccion.PRESENTACION, TransformOrigin(origen[0], origen[1])) }
        }
    }
}

@Composable
private fun Pastilla(icono: Icono, texto: String, color: Color, encendida: Boolean, activa: Boolean, modifier: Modifier, alPulsar: () -> Unit) {
    val haptica = LocalHapticFeedback.current
    val toque = remember { MutableInteractionSource() }
    val pulsada by toque.collectIsPressedAsState()
    val forma = RoundedCornerShape(14.dp)
    Row(modifier.graphicsLayer { val e = if (pulsada) 0.94f else 1f; scaleX = e; scaleY = e }
        .clip(forma)
        .background(if (encendida) Brush.verticalGradient(listOf(color.copy(alpha = 0.30f), color.copy(alpha = 0.12f)))
            else Brush.verticalGradient(listOf(Tema.tarjetaClara.copy(alpha = 0.85f), Tema.tarjetaClara.copy(alpha = 0.55f))))
        .border(1.dp, if (encendida) color.copy(alpha = 0.7f) else Tema.borde, forma)
        .clickable(enabled = activa, interactionSource = toque, indication = null) { haptica.performHapticFeedback(HapticFeedbackType.LongPress); alPulsar() }
        .padding(horizontal = 6.dp, vertical = 9.dp),
        horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        DibujoIcono(icono, if (activa) color else Tema.gris, Modifier.size(17.dp))
        Spacer(Modifier.width(6.dp))
        Text(texto, color = if (activa) Tema.texto else Tema.gris, fontSize = 11.sp, maxLines = 1)
    }
}

/**
 * La presentación: con su pantalla a la vista, los botones de volumen del móvil también pasan las diapositivas (los
 * coge MainActivity). El tiempo cuenta desde «Empezar» o «Desde esta» hasta «Terminar».
 */
object Presentacion {
    val activa = mutableStateOf(false)
    /** El último botón y cuándo, para iluminarlo un momento (también al usar los botones de volumen). */
    val pulso = mutableStateOf("" to 0L)
    var inicio by mutableLongStateOf(0L)

    fun pulsar(accion: String) {
        if (!Enlace.enviar("diapo $accion")) return
        pulso.value = accion to System.currentTimeMillis()
        when (accion) {
            "empezar", "actual" -> if (inicio == 0L) inicio = System.currentTimeMillis()
            "salir" -> inicio = 0L
        }
    }
}

@Composable
fun PantallaPresentacion(alVolver: () -> Unit) {
    val conectado = Enlace.estado.value == Enlace.Estado.CONECTADO
    DisposableEffect(Unit) { Presentacion.activa.value = true; onDispose { Presentacion.activa.value = false } }
    var ahora by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(Unit) { while (true) { ahora = System.currentTimeMillis(); delay(250) } }
    Column(Modifier.fillMaxSize()) {
        CabeceraSeccion(Seccion.PRESENTACION, alVolver)
        if (!conectado) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Text(S.sinPortatilPresentar.t, color = Tema.suave, fontSize = 15.sp) }
            return@Column
        }
        Row(Modifier.weight(1f).fillMaxWidth().padding(start = 24.dp, end = 24.dp, bottom = 10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            BotonDiapo("anterior", Icono.ANTERIOR, S.anterior.t, false, Modifier.weight(1f).fillMaxHeight())
            Column(Modifier.weight(0.95f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                val enMarcha = Presentacion.inicio != 0L
                val seg = if (enMarcha) ((ahora - Presentacion.inicio) / 1000).toInt().coerceAtLeast(0) else 0
                val forma = RoundedCornerShape(20.dp)
                Box(Modifier.fillMaxWidth().weight(1f).clip(forma).background(Tema.tarjeta.copy(alpha = 0.78f)).border(1.dp, Tema.borde, forma),
                    contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(S.tiempo.t.uppercase(), color = Tema.suave, fontSize = 10.sp, letterSpacing = 2.sp)
                        Text(String.format(Locale.ROOT, "%02d:%02d", seg / 60, seg % 60), color = if (enMarcha) Tema.texto else Tema.gris,
                            fontSize = 44.sp, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium)
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BotonPresentar("empezar", S.empezar.t, Tema.verde, Modifier.weight(1f))
                    BotonPresentar("actual", S.desdeEsta.t, Tema.acento, Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    BotonPresentar("negro", S.pantallaNegra.t, Tema.suave, Modifier.weight(1f))
                    BotonPresentar("salir", S.terminar.t, Tema.rojo, Modifier.weight(1f))
                }
            }
            BotonDiapo("siguiente", Icono.SIGUIENTE, S.siguiente.t, true, Modifier.weight(1.5f).fillMaxHeight())
        }
        Text(S.presentacionNota.t, color = Tema.suave, fontSize = 12.sp, modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp))
    }
}

/** Botón grande (anterior o siguiente): se ilumina un momento cada vez que se pasa, también con el volumen. */
@Composable
private fun BotonDiapo(accion: String, icono: Icono, texto: String, principal: Boolean, modifier: Modifier) {
    val haptica = LocalHapticFeedback.current
    val toque = remember { MutableInteractionSource() }
    val pulsada by toque.collectIsPressedAsState()
    val brillo = remember { Animatable(0f) }
    val pulso = Presentacion.pulso.value
    LaunchedEffect(pulso) {
        if (pulso.first == accion && System.currentTimeMillis() - pulso.second < 400) { brillo.snapTo(1f); brillo.animateTo(0f, tween(450)) }
    }
    val forma = RoundedCornerShape(28.dp)
    Box(modifier.graphicsLayer { val e = if (pulsada) 0.97f else 1f; scaleX = e; scaleY = e }
        .clip(forma)
        .background(if (principal) Brush.linearGradient(listOf(Color(0xFF22D3EE).copy(alpha = 0.55f), Color(0xFF1D4ED8).copy(alpha = 0.6f)))
            else Brush.verticalGradient(listOf(Tema.tarjetaClara.copy(alpha = 0.92f), Tema.tarjeta.copy(alpha = 0.88f))))
        .border(1.dp, Tema.borde, forma)
        .drawWithContent { drawContent(); drawRect(Color.White.copy(alpha = 0.25f * brillo.value)) }
        .clickable(interactionSource = toque, indication = null) { haptica.performHapticFeedback(HapticFeedbackType.LongPress); Presentacion.pulsar(accion) },
        contentAlignment = Alignment.Center) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            DibujoIcono(icono, Color.White, Modifier.size(if (principal) 58.dp else 44.dp))
            Spacer(Modifier.height(12.dp))
            Text(texto, color = Tema.texto, fontSize = if (principal) 21.sp else 17.sp, fontWeight = FontWeight.Medium)
        }
    }
}

@Composable
private fun BotonPresentar(accion: String, texto: String, color: Color, modifier: Modifier) {
    val haptica = LocalHapticFeedback.current
    val toque = remember { MutableInteractionSource() }
    val pulsada by toque.collectIsPressedAsState()
    val forma = RoundedCornerShape(16.dp)
    Box(modifier.height(52.dp).graphicsLayer { val e = if (pulsada) 0.95f else 1f; scaleX = e; scaleY = e }
        .clip(forma).background(color.copy(alpha = 0.13f)).border(1.dp, color.copy(alpha = 0.55f), forma)
        .clickable(interactionSource = toque, indication = null) { haptica.performHapticFeedback(HapticFeedbackType.LongPress); Presentacion.pulsar(accion) },
        contentAlignment = Alignment.Center) {
        Text(texto, color = Tema.texto, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}
