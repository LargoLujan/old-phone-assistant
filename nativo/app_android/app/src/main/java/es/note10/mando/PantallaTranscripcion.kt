package es.note10.mando

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import es.note10.mando.Transcripcion.Fase

/**
 * Sección Transcripción: lo que suena en el portátil (el navegador, Teams o todo), escrito en el móvil mientras
 * suena, con quién habla y en qué idioma; se guarda solo. Y el historial de lo guardado.
 */
@Composable
fun PantallaTranscripcion(alVolver: () -> Unit) {
    var verHistorial by rememberSaveable { mutableStateOf(false) }
    var abierta by rememberSaveable { mutableStateOf<String?>(null) }
    val atras = { if (abierta != null) abierta = null else if (verHistorial) verHistorial = false else alVolver() }
    BackHandler(enabled = verHistorial || abierta != null) { atras() }
    val ctx = LocalContext.current
    Column(Modifier.fillMaxSize()) {   // el fondo (malla quieta) lo pone App()
        CabeceraSeccion(Seccion.TRANSCRIPCION, atras)
        val a = abierta
        when {
            a != null -> DetalleSesion(File(Transcripcion.dir(ctx), a))
            verHistorial -> ListaHistorial { abierta = it.name }
            else -> EnDirecto { verHistorial = true }
        }
    }
    AvisoFlotante()
}

private val COLORES_VOZ = listOf(Color(0xFF00C3E3), Color(0xFFFF6FA8), Color(0xFFFFB400), Color(0xFF8E5CF7),
    Color(0xFFFF7A45), Color(0xFF7FA7FF))
/** «Yo» (el micrófono del portátil): siempre verde, distinto de las voces de los demás. */
private val COLOR_YO = Color(0xFF4ADE80)

private fun colorVoz(h: Int) = if (h == Refinador.YO) COLOR_YO else if (h < 0) Tema.gris else COLORES_VOZ[h % COLORES_VOZ.size]
private fun nombreVoz(h: Int) = if (h == Refinador.YO) "Yo" else if (h >= 0) "Voz ${h + 1}" else "Voz ?"

private fun reloj(s: Double): String {
    val t = s.toLong(); val h = t / 3600; val m = (t % 3600) / 60; val ss = t % 60
    return if (h > 0) String.format(Locale.ROOT, "%d:%02d:%02d", h, m, ss) else String.format(Locale.ROOT, "%02d:%02d", m, ss)
}

private fun duracion(s: Double): String {
    val min = Math.round(s / 60.0)
    return if (s < 60) "${s.toInt()} s" else if (min < 60) "$min min" else "${min / 60} h ${min % 60} min"
}

// ------------------------------------------------------------------------------------------------ en directo

@Composable
private fun EnDirecto(alHistorial: () -> Unit) {
    BoxWithConstraints(Modifier.fillMaxSize()) {
        if (maxWidth > maxHeight) {
            Row(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, bottom = 16.dp)) {
                Column(Modifier.width(320.dp).fillMaxHeight().verticalScroll(rememberScrollState())) { Mandos(alHistorial) }
                Spacer(Modifier.width(20.dp))
                Texto(Modifier.weight(1f).fillMaxHeight())
            }
        } else {
            Column(Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, bottom = 16.dp)) {
                Mandos(alHistorial, compacto = true)
                Spacer(Modifier.height(12.dp))
                Texto(Modifier.weight(1f).fillMaxWidth())
            }
        }
    }
}

@Composable
private fun ColumnScope.Mandos(alHistorial: () -> Unit, compacto: Boolean = false) {
    val ctx = LocalContext.current
    val fase by Transcripcion.fase
    var origen by Transcripcion.origen
    val conectado = Enlace.estado.value == Enlace.Estado.CONECTADO
    val parada = fase == Fase.PARADA
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Tema.tarjeta).padding(18.dp)) {
        Text("Qué escuchar", color = Tema.suave, fontSize = 15.sp)
        Spacer(Modifier.height(10.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for ((id, nombre) in Transcripcion.ORIGENES) {
                Opcion(nombre, origen == id, Modifier.weight(1f).alpha(if (parada || origen == id) 1f else 0.4f)) {
                    if (parada) origen = id
                }
            }
        }
        Text(when (origen) {
            "navegador" -> "El que esté sonando: Edge, Chrome u Opera."
            "teams" -> "Llamadas de Teams (aún sin probar)."
            else -> "Todo lo que suena en el portátil."
        }, color = Tema.gris, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 8.dp, start = 2.dp))
        Spacer(Modifier.height(if (compacto) 8.dp else 12.dp))
        Medidores(fase, origen, conectado)
        Spacer(Modifier.height(if (compacto) 8.dp else 10.dp))
        Grabar(parada)
        Spacer(Modifier.height(if (compacto) 8.dp else 12.dp))
        Estado(fase)
        Spacer(Modifier.height(if (compacto) 10.dp else 14.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            val ancho = Modifier.weight(1f)
            when (fase) {
                Fase.PARADA -> if (conectado) BotonGrande("Empezar", Tema.rojo, ancho) {
                    TranscripcionService.empezar(ctx, origen)?.let { Enlace.aviso.value = System.currentTimeMillis() to it }
                } else BotonGrande("Sin portátil", Tema.tarjetaClara.copy(alpha = 0.5f), ancho) {}
                Fase.TERMINANDO -> BotonGrande("Terminando…", Tema.tarjetaClara.copy(alpha = 0.5f), ancho) {}
                else -> BotonGrande("Parar", Tema.tarjetaClara, ancho) { TranscripcionService.parar() }
            }
            BotonGrande("Guardadas", Tema.fondo, Modifier.width(130.dp)) { alHistorial() }
        }
    }
}

/**
 * Grabar en el portátil (apagado de serie) y qué hacer al parar. Solo se cambia con la transcripción parada.
 * Qué se graba lo decide el usuario: grabar está apagado de serie y solo se debe grabar con permiso de quien habla.
 */
@Composable
private fun Grabar(parada: Boolean) {
    val ctx = LocalContext.current
    var yo by Transcripcion.grabarYo
    var todo by Transcripcion.grabarTodo
    var solo by Transcripcion.guardarSolo
    val cambiar = { f: () -> Unit -> if (parada) { f(); Transcripcion.guardarAjustes(ctx) } }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Conmutador("Grabar mi voz", yo, parada, Modifier.weight(1f)) { cambiar { yo = !yo } }
        Conmutador("Grabar conversación", todo, parada, Modifier.weight(1f)) { cambiar { todo = !todo } }
    }
    Spacer(Modifier.height(6.dp))
    Conmutador("Al parar, guardar en el PC sin preguntar", solo, parada, Modifier.fillMaxWidth()) { cambiar { solo = !solo } }
}

@Composable
private fun Conmutador(texto: String, activo: Boolean, habilitado: Boolean, modifier: Modifier, alPulsar: () -> Unit) {
    Row(modifier.height(40.dp).alpha(if (habilitado) 1f else 0.5f).clip(RoundedCornerShape(10.dp))
        .background(if (activo) Tema.tarjetaClara else Tema.fondo).clickable(onClick = alPulsar).padding(horizontal = 10.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(14.dp).clip(CircleShape).background(if (activo) COLOR_YO else Tema.tarjetaClara))
        Spacer(Modifier.width(8.dp))
        Text(texto, color = if (activo) Tema.texto else Tema.suave, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

/** Los dos canales en directo: «Yo» (el micrófono del portátil, se puede cambiar con la transcripción parada) y el resto. */
@Composable
private fun Medidores(fase: Fase, origen: String, conectado: Boolean) {
    val micros = Enlace.micros
    val elegido by Enlace.microElegido
    val conMicro by Transcripcion.conMicro
    val usado by Transcripcion.microNombre
    val escuchando = fase == Fase.ESCUCHANDO
    val parada = fase == Fase.PARADA
    val predeterminado = micros.firstOrNull { it.defecto }?.nombre
    val nombreMic = when {
        escuchando && !conMicro -> "Sin micrófono (el puente no lo manda)"
        escuchando && usado.isNotEmpty() -> usado
        elegido == "ninguno" -> "Sin micrófono: todo será «el resto»"
        elegido == "defecto" -> predeterminado?.let { "$it (predeterminado)" } ?: if (conectado) "El predeterminado de Windows" else "Micrófono del portátil"
        else -> micros.firstOrNull { it.id == elegido }?.nombre ?: "?"
    }
    var menu by remember { mutableStateOf(false) }
    Box {
        Medidor("Yo", nombreMic, Transcripcion.nivelYo.floatValue, COLOR_YO, escuchando && conMicro,
            if (parada && conectado) ({ Enlace.enviar("micro lista"); menu = true }) else null)
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(text = { Text("Predeterminado de Windows" + (predeterminado?.let { " · $it" } ?: "")) },
                onClick = { Enlace.enviar("micro elegir defecto"); menu = false })
            for (m in micros) DropdownMenuItem(text = { Text(m.nombre) }, onClick = { Enlace.enviar("micro elegir ${m.id}"); menu = false })
            DropdownMenuItem(text = { Text("Sin micrófono") }, onClick = { Enlace.enviar("micro elegir ninguno"); menu = false })
        }
    }
    if (escuchando && conMicro && Transcripcion.microMudo.value)
        Text("Tu micrófono no da nada de sonido, ni el ruido de fondo: tu voz no llega. Mira que no esté silenciado; al parar, " +
            "puedes elegir otro tocando «Yo».", color = Color(0xFFFFB020), fontSize = 12.sp, lineHeight = 15.sp,
            modifier = Modifier.padding(start = 48.dp, bottom = 4.dp))
    Medidor("Resto", Transcripcion.nombreOrigen(origen), Transcripcion.nivelResto.floatValue, Tema.azul, escuchando, null)
}

@Composable
private fun Medidor(titulo: String, detalle: String, nivel: Float, color: Color, activo: Boolean, alPulsar: (() -> Unit)?) {
    // barra: -60 dBFS vacía, 0 dBFS llena
    val lleno by animateFloatAsState(if (activo) ((nivel + 60f) / 60f).coerceIn(0f, 1f) else 0f, tween(120), label = "nivel")
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).then(if (alPulsar != null) Modifier.clickable(onClick = alPulsar) else Modifier)
        .padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(titulo, color = color, fontSize = 13.sp, fontWeight = FontWeight.Bold, modifier = Modifier.width(48.dp))
        Column(Modifier.weight(1f)) {
            Text(detalle, color = Tema.suave, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(3.dp))
            Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(Tema.fondo)) {
                Box(Modifier.fillMaxWidth(lleno).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(color))
            }
        }
        if (alPulsar != null) Text("Cambiar", color = Tema.acento, fontSize = 12.sp, modifier = Modifier.padding(start = 10.dp))
    }
}

@Composable
private fun Estado(fase: Fase) {
    val seg by Transcripcion.segundos
    val voces by Transcripcion.hablantes
    val mensaje by Transcripcion.mensaje
    val guardada by Transcripcion.guardada
    val pulso = rememberInfiniteTransition(label = "pulso")
    val brillo by pulso.animateFloat(0.3f, 1f, infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "brillo")
    val (color, titulo) = when (fase) {
        Fase.PARADA -> (if (mensaje != null) Color(0xFFFFA000) else Tema.gris) to (if (guardada != null) "Guardada" else "Parada")
        Fase.CARGANDO -> Tema.acento to "Cargando los modelos de voz…"
        Fase.ESPERANDO -> Tema.acento to "Esperando el sonido del portátil…"
        Fase.ESCUCHANDO -> Tema.rojo to "Escuchando · ${reloj(seg)}"
        Fase.TERMINANDO -> Tema.acento to "Terminando las últimas frases…"
    }
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).alpha(if (fase == Fase.PARADA) 1f else brillo).clip(CircleShape).background(color))
        Spacer(Modifier.width(10.dp))
        Text(titulo, color = Tema.texto, fontSize = 18.sp, fontWeight = FontWeight.Medium)
    }
    val detalle = when (fase) {
        Fase.ESCUCHANDO, Fase.TERMINANDO -> {
            val tuya = if (Transcripcion.conMicro.value) " además de la tuya" else ""
            when { voces == 1 -> "1 voz$tuya"; voces > 1 -> "$voces voces${if (tuya.isEmpty()) " distintas" else tuya}"; else -> "" }
        }
        Fase.PARADA -> listOfNotNull(mensaje, guardada?.let { "Está en «Transcripciones guardadas»." }).joinToString(" ")
        else -> ""
    }
    if (detalle.isNotEmpty()) Text(detalle, color = Tema.suave, fontSize = 14.sp, modifier = Modifier.padding(top = 6.dp))
    // la grabación es del portátil: sigue aunque el móvil pare o se caiga el enlace, y se para desde aquí o la bandeja
    val grabandoPc by Enlace.grabandoPc
    if (grabandoPc) Row(Modifier.padding(top = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(10.dp).alpha(brillo).clip(CircleShape).background(Tema.rojo))
        Spacer(Modifier.width(8.dp))
        Text(if (fase == Fase.PARADA) "El PC sigue grabando" else "Grabando en el PC", color = Tema.rojo, fontSize = 14.sp, fontWeight = FontWeight.Bold)
        if (fase == Fase.PARADA) {
            Spacer(Modifier.width(12.dp))
            Text("Parar la grabación", color = Tema.texto, fontSize = 13.sp, modifier = Modifier.clip(RoundedCornerShape(8.dp))
                .background(Tema.tarjetaClara).clickable { Enlace.enviar("transcribir parar") }.padding(horizontal = 10.dp, vertical = 6.dp))
        }
    }
}

@Composable
private fun Texto(modifier: Modifier) {
    val lineas = Transcripcion.lineas
    val parcial by Transcripcion.parcial
    val fase by Transcripcion.fase
    val estado = rememberLazyListState()
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(Tema.tarjeta)) {
        if (lineas.isEmpty() && parcial.isBlank()) {
            Box(Modifier.weight(1f).fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
                Text(when (fase) {
                    Fase.PARADA -> "Elige qué escuchar y pulsa Empezar. Lo que se diga aparecerá aquí, con quién habla y en qué idioma."
                    Fase.CARGANDO, Fase.ESPERANDO -> "Un momento…"
                    else -> "Aún no ha hablado nadie."
                }, color = Tema.suave, fontSize = 17.sp, textAlign = TextAlign.Center)
            }
        } else {
            ListaLineas(lineas, estado, Modifier.weight(1f).fillMaxWidth())
        }
        if (fase == Fase.ESCUCHANDO || parcial.isNotBlank()) LineaEnDirecto(parcial)
    }
}

/** La frase que está sonando, como un karaoke: la última palabra, resaltada. */
@Composable
private fun LineaEnDirecto(parcial: String) {
    val palabras = parcial.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    Column(Modifier.fillMaxWidth().background(Tema.tarjetaClara).padding(horizontal = 18.dp, vertical = 9.dp)) {
        Text("EN DIRECTO", color = Tema.rojo, fontSize = 11.sp, fontWeight = FontWeight.Bold)
        Spacer(Modifier.height(4.dp))
        if (palabras.isEmpty()) Text("…", color = Tema.gris, fontSize = 17.sp)
        // solo el final de la frase: en las largas (sin pausas) se perdía la palabra resaltada
        else Text(buildAnnotatedString {
            val previas = palabras.dropLast(1).takeLast(11)
            if (palabras.size > 12) withStyle(SpanStyle(color = Tema.gris)) { append("… ") }
            withStyle(SpanStyle(color = Tema.texto)) { append(previas.joinToString(" ")) }
            if (previas.isNotEmpty()) append(" ")
            withStyle(SpanStyle(color = Tema.acento, fontWeight = FontWeight.Bold)) { append(palabras.last()) }
        }, fontSize = 17.sp, lineHeight = 23.sp)
    }
}

@Composable
private fun ListaLineas(lineas: List<Transcripcion.Linea>, estado: LazyListState, modifier: Modifier, seguir: Boolean = true) {
    // baja sola con cada frase nueva, salvo que el usuario haya subido a leer algo
    val alFinal by remember {
        derivedStateOf {
            val li = estado.layoutInfo
            val ultima = li.visibleItemsInfo.lastOrNull()
            ultima == null || ultima.index >= li.totalItemsCount - 2
        }
    }
    LaunchedEffect(lineas.size) {
        if (seguir && alFinal && lineas.isNotEmpty()) estado.animateScrollToItem(lineas.size - 1)
    }
    LazyColumn(modifier.clipToBounds(), state = estado, contentPadding = PaddingValues(vertical = 8.dp)) {
        items(lineas, key = { it.ids.first() * 2 + if (it.refinada) 1 else 0 }) { l -> LineaTexto(l) }
    }
}

@Composable
private fun LineaTexto(l: Transcripcion.Linea) {
    // compacta (0.4.0): quién, idioma y hora en una columna estrecha; así caben muchas más frases a la vista
    val color = colorVoz(l.hablante)
    Row(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 3.dp)) {
        Box(Modifier.padding(top = 3.dp).width(3.dp).height(15.dp).clip(RoundedCornerShape(2.dp))
            .background(if (l.refinada) color else Tema.tarjetaClara))
        Spacer(Modifier.width(8.dp))
        Column(Modifier.width(64.dp).padding(top = 1.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(if (l.refinada) nombreVoz(l.hablante) else "…", color = if (l.refinada) color else Tema.gris, fontSize = 11.sp,
                    fontWeight = FontWeight.Bold, maxLines = 1)
                if (l.refinada && l.idioma.isNotEmpty()) {
                    Spacer(Modifier.width(4.dp))
                    Text(l.idioma.uppercase(), color = Tema.fondo, fontSize = 8.sp, fontWeight = FontWeight.Bold, lineHeight = 10.sp,
                        modifier = Modifier.clip(RoundedCornerShape(3.dp)).background(if (l.idioma == "en") Tema.azul else Color(0xFFFFB400))
                            .padding(horizontal = 3.dp))
                }
            }
            Text(reloj(l.inicio), color = Tema.gris, fontSize = 10.sp, fontFamily = FontFamily.Monospace)
        }
        Text(l.texto, color = if (l.refinada) Tema.texto else Tema.suave, fontSize = 15.sp, lineHeight = 20.sp,
            fontStyle = if (l.refinada) FontStyle.Normal else FontStyle.Italic, modifier = Modifier.weight(1f))
    }
}

// ------------------------------------------------------------------------------------------------ historial

@Composable
private fun ListaHistorial(alAbrir: (File) -> Unit) {
    val ctx = LocalContext.current
    val cambios by Transcripcion.cambiosHistorial
    val lista by produceState<List<Historial.Resumen>?>(null, cambios) {
        value = withContext(Dispatchers.IO) { Historial.listar(Transcripcion.dir(ctx)) }
    }
    val l = lista
    Box(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, bottom = 16.dp)) {
        when {
            l == null -> Text("Leyendo…", color = Tema.suave, fontSize = 16.sp, modifier = Modifier.align(Alignment.Center))
            l.isEmpty() -> Text("Aún no hay transcripciones guardadas.", color = Tema.suave, fontSize = 17.sp, modifier = Modifier.align(Alignment.Center))
            else -> LazyColumn(verticalArrangement = Arrangement.spacedBy(12.dp), contentPadding = PaddingValues(bottom = 8.dp)) {
                items(l, key = { it.fichero.name }) { r -> FichaSesion(r) { alAbrir(r.fichero) } }
            }
        }
    }
}

/** «tú y 2 voces», «1 voz», «solo tú»: «Yo» no cuenta entre las voces de los demás. */
private fun vocesTexto(n: Int, yo: Boolean): String {
    val otras = if (n == 1) "1 voz" else "$n voces"
    return if (yo) (if (n == 0) "solo tú" else "tú y $otras") else otras
}

private val FECHA = SimpleDateFormat("EEEE d 'de' MMMM yyyy · HH:mm", Locale.forLanguageTag("es-ES"))

@Composable
private fun FichaSesion(r: Historial.Resumen, alPulsar: () -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Tema.tarjeta).clickable(onClick = alPulsar).padding(18.dp)) {
        Text(r.inicio?.let { FECHA.format(it).replaceFirstChar { c -> c.uppercase() } } ?: r.fichero.name,
            color = Tema.texto, fontSize = 18.sp, fontWeight = FontWeight.Medium)
        Text(listOf(duracion(r.duracionS), Transcripcion.nombreOrigen(r.origen), vocesTexto(r.hablantes, r.conYo),
            "${r.frases} frases").joinToString(" · "), color = Tema.acento, fontSize = 14.sp, modifier = Modifier.padding(top = 2.dp))
        if (r.primeras.isNotEmpty()) Text(r.primeras, color = Tema.suave, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 6.dp))
    }
}

@Composable
private fun DetalleSesion(f: File) {
    val datos by produceState<Pair<JSONObject, List<Transcripcion.Linea>>?>(null, f) {
        value = withContext(Dispatchers.IO) { Historial.lineas(f) }
    }
    val d = datos
    Column(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, bottom = 16.dp)) {
        if (d == null) { Text("Leyendo…", color = Tema.suave, fontSize = 16.sp); return@Column }
        val (o, lineas) = d
        val inicio = runCatching { SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).parse(o.optString("inicio")) }.getOrNull()
        val fin = o.optString("fin").substringAfter('T').take(5)
        Text((inicio?.let { FECHA.format(it).replaceFirstChar { c -> c.uppercase() } } ?: f.name) + (if (fin.isNotEmpty()) " → $fin" else ""),
            color = Tema.texto, fontSize = 18.sp, fontWeight = FontWeight.Medium)
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 2.dp, bottom = 10.dp)) {
            Text(listOf(duracion(o.optDouble("duracion_s", 0.0)), Transcripcion.nombreOrigen(o.optString("origen")),
                vocesTexto(o.optInt("hablantes"), lineas.any { it.hablante == Refinador.YO }), "${lineas.size} frases").joinToString(" · "),
                color = Tema.acento, fontSize = 14.sp, modifier = Modifier.weight(1f))
            // al PC: allí salta un aviso y, al pulsarlo, «Guardar como» (el audio grabado va al lado)
            if (Enlace.estado.value == Enlace.Estado.CONECTADO) Text("Enviar al PC", color = Tema.texto, fontSize = 14.sp, fontWeight = FontWeight.Medium,
                modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Tema.tarjetaClara)
                    .clickable { Exportar.alPc(f, false)?.let { Enlace.aviso.value = System.currentTimeMillis() to it } }
                    .padding(horizontal = 14.dp, vertical = 8.dp))
        }
        Box(Modifier.weight(1f).fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Tema.tarjeta)) {
            ListaLineas(lineas, rememberLazyListState(), Modifier.fillMaxSize(), seguir = false)
        }
    }
}
