package es.note10.mando

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Perfiles (0.6.0): a la izquierda, la lista (el que está en uso, marcado) y «Nuevo perfil»; a la derecha, el que se
 * está editando: foto o icono, nombre, color del anillo y sus ajustes. Los cambios se guardan al momento. La foto se
 * elige con el selector de Android (no pide permisos) y se guarda una copia pequeña en la app.
 */
@Composable
fun PantallaPerfiles(alVolver: () -> Unit) {
    var elegido by rememberSaveable { mutableStateOf(Perfiles.activoId.value) }
    if (Perfiles.de(elegido) == null) elegido = Perfiles.activoId.value
    Column(Modifier.fillMaxSize()) {   // el fondo (malla quieta) lo pone App()
        CabeceraSeccion(Seccion.PERFILES, alVolver)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (maxWidth > maxHeight) {
                Row(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, bottom = 16.dp)) {
                    Lista(elegido, { elegido = it }, Modifier.weight(0.8f).fillMaxSize())
                    Spacer(Modifier.width(20.dp))
                    key(elegido) { Editor(elegido, Modifier.weight(1.7f).fillMaxSize()) { elegido = Perfiles.activoId.value } }
                }
            } else {
                Column(Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, bottom = 16.dp).verticalScroll(rememberScrollState())) {
                    Lista(elegido, { elegido = it }, Modifier.fillMaxWidth(), scroll = false)
                    Spacer(Modifier.height(16.dp))
                    key(elegido) { Editor(elegido, Modifier.fillMaxWidth(), scroll = false) { elegido = Perfiles.activoId.value } }
                }
            }
        }
    }
}

@Composable
private fun Lista(elegido: String, alElegir: (String) -> Unit, modifier: Modifier, scroll: Boolean = true) {
    val ctx = LocalContext.current
    val haptica = LocalHapticFeedback.current
    PanelCristal(S.perfiles.t, modifier) {
        Column(Modifier.fillMaxWidth().then(if (scroll) Modifier.weight(1f).verticalScroll(rememberScrollState()) else Modifier),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Perfiles.lista.forEach { p ->
                val sel = p.id == elegido
                val enUso = p.id == Perfiles.activoId.value
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                    .background(if (sel) Tema.tarjetaClara else Tema.fondo.copy(alpha = 0.55f))
                    .then(if (sel) Modifier.border(1.5.dp, Perfiles.anillos[p.anillo.coerceIn(0, Perfiles.anillos.lastIndex)].first.copy(alpha = 0.7f), RoundedCornerShape(16.dp)) else Modifier)
                    .clickable { alElegir(p.id) }.padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Avatar(p, 46.dp)
                    Spacer(Modifier.width(12.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.nombre, color = Tema.texto, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        if (enUso) Text(S.enUso.t, color = Tema.verde, fontSize = 12.sp)
                    }
                }
            }
            if (Perfiles.lista.size < Perfiles.MAXIMO) {
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).border(1.dp, Tema.borde, RoundedCornerShape(16.dp))
                    .clickable { haptica.performHapticFeedback(HapticFeedbackType.LongPress); Perfiles.nuevo(ctx)?.let { alElegir(it.id) } }
                    .padding(10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(46.dp).clip(CircleShape).border(1.5.dp, Tema.suave.copy(alpha = 0.6f), CircleShape), contentAlignment = Alignment.Center) {
                        Text("+", color = Tema.suave, fontSize = 24.sp)
                    }
                    Spacer(Modifier.width(12.dp))
                    Text(S.nuevoPerfil.t, color = Tema.suave, fontSize = 16.sp)
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Editor(id: String, modifier: Modifier, scroll: Boolean = true, alBorrar: () -> Unit) {
    val ctx = LocalContext.current
    val p = Perfiles.de(id) ?: return
    val alcance = rememberCoroutineScope()
    val enUso = id == Perfiles.activoId.value
    val transcribiendo = TranscripcionService.activa || Transcripcion.fase.value != Transcripcion.Fase.PARADA
    var aviso by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(aviso) { if (aviso != null) { delay(3500); aviso = null } }
    val elegirFoto = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
        if (uri != null) alcance.launch {
            val ok = withContext(Dispatchers.IO) { Perfiles.importarFoto(ctx, id) { ctx.contentResolver.openInputStream(uri) } }
            if (ok) Perfiles.de(id)?.let { Perfiles.cambiar(ctx, it.copy(icono = "foto", fotoVer = System.currentTimeMillis())) }
            else aviso = S.fotoNoSirve.t
        }
    }
    PanelCristal(S.editarPerfil.t, modifier) {
        Column(Modifier.fillMaxWidth().then(if (scroll) Modifier.weight(1f).verticalScroll(rememberScrollState()) else Modifier),
            verticalArrangement = Arrangement.spacedBy(14.dp)) {
            // cabeza: avatar grande, nombre y foto
            Row(verticalAlignment = Alignment.CenterVertically) {
                Avatar(p, 104.dp)
                Spacer(Modifier.width(18.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    CampoNombre(p)
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Pastilla(S.elegirFoto.t, Tema.tarjetaClara) {
                            elegirFoto.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        }
                        if (p.fotoVer > 0) Pastilla(S.quitarFoto.t, Tema.fondo) { Perfiles.quitarFoto(ctx, id) }
                    }
                }
            }
            aviso?.let { Text(it, color = Tema.ambar, fontSize = 13.sp) }
            // icono
            Etiqueta(S.icono.t)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val c1 = Perfiles.anillos[p.anillo.coerceIn(0, Perfiles.anillos.lastIndex)].first
                Casilla(p.icono == "letra", c1, alPulsar = { Perfiles.cambiar(ctx, p.copy(icono = "letra")) })
                if (p.fotoVer > 0) Casilla(p.conFoto, c1, alPulsar = { Perfiles.cambiar(ctx, p.copy(icono = "foto")) }) { Avatar(p.copy(icono = "foto"), 40.dp) }
                Perfiles.glifos.forEach { g -> Casilla(p.icono == g, c1, alPulsar = { Perfiles.cambiar(ctx, p.copy(icono = g)) }) { Glifo(g, c1, Modifier.size(24.dp)) } }
            }
            // color del anillo
            Etiqueta(S.colorAnillo.t)
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Perfiles.anillos.forEachIndexed { i, (a, b) ->
                    Box(Modifier.size(38.dp).clip(CircleShape).background(Brush.linearGradient(listOf(a, b)))
                        .then(if (i == p.anillo) Modifier.border(3.dp, Tema.texto, CircleShape) else Modifier)
                        .clickable { Perfiles.cambiar(ctx, p.copy(anillo = i)) })
                }
            }
            // ajustes de este perfil
            Etiqueta(S.ajustesPerfil.t)
            AjustesPerfil(id, enUso, transcribiendo)
            // usar y borrar
            if (!enUso) {
                BotonGrande(S.usarPerfil.t, if (transcribiendo) Tema.fondo else Tema.tarjetaClara, Modifier.fillMaxWidth().alpha(if (transcribiendo) 0.5f else 1f)) {
                    if (!Perfiles.usar(ctx, id)) aviso = S.noCambiarTranscribiendo.t
                }
                if (id != Perfiles.POR_DEFECTO) {
                    var confirmar by remember { mutableStateOf(false) }
                    LaunchedEffect(confirmar) { if (confirmar) { delay(4000); confirmar = false } }
                    Box(Modifier.fillMaxWidth().height(46.dp).clip(RoundedCornerShape(23.dp))
                        .border(1.dp, Tema.rojo.copy(alpha = if (confirmar) 0.9f else 0.4f), RoundedCornerShape(23.dp))
                        .clickable {
                            if (!confirmar) confirmar = true
                            else if (Perfiles.borrar(ctx, id)) alBorrar()
                        }, contentAlignment = Alignment.Center) {
                        Text(if (confirmar) S.borrarSeguro.t else S.borrarPerfil.t, color = if (confirmar) Tema.rojo else Tema.suave, fontSize = 15.sp)
                    }
                }
            } else Text(S.esteEnUso.t, color = Tema.suave, fontSize = 13.sp)
        }
    }
}

/** El nombre: se guarda al escribir (hasta 20 letras); vacío, se queda el que tenía. */
@Composable
private fun CampoNombre(p: Perfil) {
    val ctx = LocalContext.current
    val foco = LocalFocusManager.current
    var texto by rememberSaveable(p.id) { mutableStateOf(p.nombre) }
    Column {
        Text(S.nombre.t, color = Tema.suave, fontSize = 12.sp)
        Spacer(Modifier.height(4.dp))
        BasicTextField(
            value = texto,
            onValueChange = { v ->
                texto = v.replace("\n", "").take(20)
                texto.trim().takeIf { it.isNotEmpty() }?.let { n -> Perfiles.de(p.id)?.let { Perfiles.cambiar(ctx, it.copy(nombre = n)) } }
            },
            singleLine = true,
            textStyle = TextStyle(color = Tema.texto, fontSize = 22.sp, fontWeight = FontWeight.SemiBold),
            cursorBrush = SolidColor(Tema.acento),
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Words, imeAction = ImeAction.Done),
            keyboardActions = KeyboardActions(onDone = { foco.clearFocus() }),
            modifier = Modifier.fillMaxWidth(),
            decorationBox = { campo ->
                Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Tema.fondo.copy(alpha = 0.7f))
                    .border(1.dp, Tema.borde, RoundedCornerShape(12.dp)).padding(horizontal = 14.dp, vertical = 10.dp)) { campo() }
            },
        )
    }
}

/**
 * Los ajustes del perfil que se edita. Si es el que está en uso, cambian al momento en toda la app; si no, se guardan
 * en sus ficheros y se aplican al pasar a él. Grabar solo se cambia con la transcripción parada (como en su pantalla).
 */
@Composable
private fun AjustesPerfil(id: String, enUso: Boolean, transcribiendo: Boolean) {
    val ctx = LocalContext.current
    var version by remember { mutableIntStateOf(0) }
    val app = remember(version) { Perfiles.prefs(ctx, "app", id) }
    val tr = remember(version) { Perfiles.prefs(ctx, "transcripcion", id) }
    val movil = java.util.Locale.getDefault().language
    val idioma = app.getString("idioma", null) ?: Lengua.entries.firstOrNull { it.codigo == movil }?.codigo ?: "es"
    fun guardar(f: (android.content.SharedPreferences.Editor) -> Unit, archivo: android.content.SharedPreferences) {
        archivo.edit().also(f).apply()
        if (enUso) Perfiles.aplicar(ctx)
        version++
    }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Tema.fondo.copy(alpha = 0.55f)).padding(horizontal = 14.dp, vertical = 6.dp)) {
        Row(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(S.idioma.t, color = Tema.texto, fontSize = 17.sp, modifier = Modifier.weight(1f))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Lengua.entries.forEach { l ->
                    Opcion(l.nombre, idioma == l.codigo, Modifier.width(112.dp)) { guardar({ it.putString("idioma", l.codigo) }, app) }
                }
            }
        }
        Interruptor(S.animReducidas.t, S.animReducidasNota.t, app.getBoolean("animaciones_reducidas", false)) { v ->
            guardar({ it.putBoolean("animaciones_reducidas", v) }, app)
        }
        Box(Modifier.alpha(if (transcribiendo) 0.5f else 1f)) {
            Column {
                Interruptor(S.grabarVoz.t, if (transcribiendo) S.soloParada.t else "", tr.getBoolean("grabar_yo", false)) { v ->
                    if (!transcribiendo) guardar({ it.putBoolean("grabar_yo", v) }, tr)
                }
                Interruptor(S.grabarConversacion.t, "", tr.getBoolean("grabar_todo", false)) { v ->
                    if (!transcribiendo) guardar({ it.putBoolean("grabar_todo", v) }, tr)
                }
                Interruptor(S.guardarSola.t, "", tr.getBoolean("guardar_solo", false)) { v ->
                    if (!transcribiendo) guardar({ it.putBoolean("guardar_solo", v) }, tr)
                }
            }
        }
    }
}

@Composable
private fun Etiqueta(t: String) { Text(t.uppercase(), color = Tema.suave, fontSize = 12.sp, letterSpacing = 1.5.sp, fontWeight = FontWeight.Medium) }

@Composable
private fun Pastilla(texto: String, fondo: Color, alPulsar: () -> Unit) {
    Box(Modifier.height(40.dp).clip(RoundedCornerShape(20.dp)).background(fondo).border(1.dp, Tema.borde, RoundedCornerShape(20.dp))
        .clickable(onClick = alPulsar).padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
        Text(texto, color = Tema.texto, fontSize = 14.sp)
    }
}

@Composable
private fun Casilla(elegida: Boolean, color: Color, alPulsar: () -> Unit, contenido: @Composable () -> Unit = { Text("Aa", color = Tema.texto, fontSize = 17.sp, fontWeight = FontWeight.Bold) }) {
    Box(Modifier.size(50.dp).clip(RoundedCornerShape(14.dp)).background(if (elegida) Tema.tarjetaClara else Tema.fondo.copy(alpha = 0.6f))
        .then(if (elegida) Modifier.border(2.dp, color, RoundedCornerShape(14.dp)) else Modifier)
        .clickable(onClick = alPulsar), contentAlignment = Alignment.Center) { contenido() }
}
