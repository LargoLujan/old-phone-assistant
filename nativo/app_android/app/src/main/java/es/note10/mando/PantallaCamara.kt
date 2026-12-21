package es.note10.mando

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject

/**
 * Sección Cámara: la webcam del Note en Windows. De momento la lleva el asistente del portátil (scrcpy); el
 * puente le pide el estado y los cambios a su página local, lo mismo que hacía la página «Webcam PC». Desde la 0.5.0,
 * con la vista previa de la cámara del móvil en lugar de «Fotos al Escritorio». Desde la 0.8.3, compacta (pedido
 * el 8-12): todo cabe sin desplazar y sin textos de explicación.
 */
@Composable
fun PantallaCamara(alVolver: () -> Unit) {
    var llamada by rememberSaveable { mutableStateOf(false) }
    if (llamada) { PantallaLlamada { llamada = false }; return }
    val abrirLlamada = { llamada = true }
    Column(Modifier.fillMaxSize()) {   // el fondo (malla quieta) lo pone App()
        CabeceraSeccion(Seccion.CAMARA, alVolver)
        if (Enlace.estado.value != Enlace.Estado.CONECTADO) { SinPortatil(); return@Column }
        val e = Enlace.camara.value
        if (e == null) { SinAsistente(); return@Column }
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (maxWidth > maxHeight) {
                // en horizontal: la vista previa con toda la altura a la izquierda; a la derecha, el resto, de arriba abajo
                Row(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, bottom = 16.dp)) {
                    PanelVista(e, Modifier.weight(1.15f).fillMaxHeight(), llenar = true)
                    Spacer(Modifier.width(16.dp))
                    // los mandos de la webcam juntos arriba; debajo, en lo que queda, los fondos
                    Column(Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        EstadoWebcam(e); Lentes(e); Opciones(e)
                        Fondos(e, Modifier.fillMaxWidth(), abrirLlamada)
                    }
                }
            } else {
                Column(Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, bottom = 16.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    PanelVista(e, Modifier.fillMaxWidth(), llenar = false)
                    EstadoWebcam(e); Lentes(e); Opciones(e); Fondos(e, Modifier.fillMaxWidth(), abrirLlamada)
                }
            }
        }
    }
    AvisoFlotante()
}

/** Con fondo o algún efecto (0.9.8, puente 1.7.0; efectos desde la 1.0.0 con el puente 1.8.0) la webcam la sirve
 *  webcam_fondo.py desde la cámara de esta app. */
private fun conAyudante(e: JSONObject) = e.optBoolean("ayudante", e.optString("fondo") == "desenfocar")

/** Lo que se dice debajo del estado cuando la lleva webcam_fondo. */
private fun textoAyudante(e: JSONObject) = if (e.optString("fondo") == "desenfocar") S.camConFondo.t else S.camConEfectos.t

/** La webcam que manda: con fondo, la de webcam_fondo; sin fondo, la del asistente (scrcpy), como siempre. */
fun webcamDe(e: JSONObject): JSONObject =
    (if (conAyudante(e)) e.optJSONObject("webcam_fondo") else null) ?: e.optJSONObject("webcam") ?: JSONObject()

private fun encendida(e: JSONObject) = webcamDe(e).optString("estado") in setOf("arrancando", "lista", "en_uso")

@Composable
private fun SinAsistente() {
    Column(Modifier.fillMaxSize().padding(32.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.Center) {
        DibujoIcono(Icono.CAMARA, Tema.gris, Modifier.size(72.dp))
        Spacer(Modifier.height(16.dp))
        Text("El asistente de la webcam no está funcionando", color = Tema.texto, fontSize = 20.sp, fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center)
    }
}

private val forma16 = RoundedCornerShape(16.dp)

/** El estado de la webcam en una línea, con su botón al lado. Debajo, solo cuando está en uso: tamaño y fps. */
@Composable
private fun EstadoWebcam(e: JSONObject) {
    val w = webcamDe(e)
    val est = w.optString("estado")
    val movilVisto = e.optString("movil") == "conectado"
    val titulo = if (!movilVisto) S.camSinMovil.t else when (est) {
        "apagada" -> S.camApagada.t
        "arrancando" -> S.camPreparando.t
        "lista" -> S.camLista.t
        "en_uso" -> S.camEnUso.t
        "error" -> S.camError.t
        else -> est
    }
    val pedido = w.optJSONObject("pedido")
    val via = e.optString("via")
    val sub = when {
        !movilVisto -> ""
        est == "error" -> w.optString("detalle")
        est == "en_uso" && pedido != null && pedido.has("ancho") ->
            "${pedido.optInt("ancho")}×${pedido.optInt("alto")} · ${pedido.optInt("fps", 30)} fps" + (if (via.isNotEmpty() && via != "cable") " · $via" else "") +
                (if (conAyudante(e)) " · ${textoAyudante(e)}" else "")
        conAyudante(e) -> textoAyudante(e)
        else -> ""
    }
    val color = when {
        !movilVisto -> Tema.gris
        est == "en_uso" -> Tema.rojo
        est == "lista" -> Tema.verde
        est == "arrancando" -> Tema.acento
        est == "error" -> Color(0xFFFFA000)
        else -> Tema.gris
    }
    Row(Modifier.fillMaxWidth().clip(forma16).background(Tema.tarjeta).padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(12.dp).clip(CircleShape).background(color))
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text(titulo, color = Tema.texto, fontSize = 19.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (sub.isNotEmpty()) Text(sub, color = Tema.suave, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Spacer(Modifier.width(12.dp))
        if (encendida(e)) BotonCompacto(S.camDejar.t, Tema.tarjetaClara) { Enlace.enviar("camara dejar") }
        else if (movilVisto) BotonCompacto(S.camUsar.t, Tema.rojo) { Enlace.enviar("camara usar") }
    }
}

/** Las tres lentes, en una fila. Con fondo, el gran angular se ve apagado: Android no se lo deja a las apps, así que
 *  webcam_fondo usa la principal (y así se marca). */
@Composable
private fun Lentes(e: JSONObject) {
    val fondo = conAyudante(e)
    val elegida = (e.optJSONObject("ajustes") ?: JSONObject()).optString("camara", "front")
    val lente = if (fondo && elegida == "wide") "back" else elegida
    Row(Modifier.fillMaxWidth().clip(forma16).background(Tema.tarjeta).padding(6.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for ((id, nombre) in listOf("back" to S.principalLente.t, "wide" to S.granAngular.t, "front" to S.delantera.t)) {
            val apagada = fondo && id == "wide"
            Opcion(nombre, lente == id, Modifier.weight(1f).height(46.dp).alpha(if (apagada) 0.35f else 1f)) {
                if (!apagada) Enlace.enviar("camara lente $id")
            }
        }
    }
}

/**
 * Los ajustes de la imagen. «Girar 180°» solo vale sin giro automático y «60 fps» solo sin fondo (el recorte va a 30):
 * se ven apagados. «4K» (0.9.8): si la cámara «Note 10+» ofrece 3840x2160 a Windows; apagado de serie, porque en 4K el
 * móvil se calienta. Si la cámara nueva aún no está instalada en Windows, se guarda igual y el puente lo dice.
 */
@Composable
private fun Opciones(e: JSONObject) {
    val a = e.optJSONObject("ajustes") ?: JSONObject()
    val giroAuto = a.optBoolean("giro_auto")
    val k4 = e.optJSONObject("k4")
    fun sn(v: Boolean) = if (v) "si" else "no"
    Column(Modifier.fillMaxWidth().clip(forma16).background(Tema.tarjeta).padding(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Conmutador(S.camGiroAuto.t, giroAuto, Modifier.weight(1f)) { Enlace.enviar("camara giro_auto ${sn(it)}") }
            Conmutador(S.camGirar180.t, a.optInt("girar") == 180, Modifier.weight(1f), habilitado = !giroAuto) {
                Enlace.enviar("camara girar ${if (it) 180 else 0}")
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Conmutador(S.camEspejo.t, a.optBoolean("espejo"), Modifier.weight(1f)) { Enlace.enviar("camara espejo ${sn(it)}") }
            Conmutador(S.cam60fps.t, a.optBoolean("fps60"), Modifier.weight(1f), habilitado = !conAyudante(e)) { Enlace.enviar("camara fps60 ${sn(it)}") }
            if (k4 != null) Conmutador(S.cam4k.t, k4.optBoolean("activo"), Modifier.weight(1f)) { Enlace.enviar("camara 4k ${sn(it)}") }
        }
    }
}

@Composable
private fun BotonCompacto(texto: String, fondo: Color, alPulsar: () -> Unit) {
    val haptica = LocalHapticFeedback.current
    Box(Modifier.height(44.dp).clip(RoundedCornerShape(22.dp)).background(fondo)
        .clickable { haptica.performHapticFeedback(HapticFeedbackType.LongPress); alPulsar() }
        .padding(horizontal = 22.dp), contentAlignment = Alignment.Center) {
        Text(texto, color = Tema.texto, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

/** Un interruptor en forma de baldosa: se toca entero; el borde cian dice que está encendido. */
@Composable
private fun Conmutador(texto: String, activo: Boolean, modifier: Modifier, habilitado: Boolean = true, alCambiar: (Boolean) -> Unit) {
    val haptica = LocalHapticFeedback.current
    val forma = RoundedCornerShape(14.dp)
    Row(modifier.height(46.dp).alpha(if (habilitado) 1f else 0.35f).clip(forma)
        .background(if (activo) Tema.acento.copy(alpha = 0.14f) else Tema.fondo)
        .border(1.dp, if (activo) Tema.acento.copy(alpha = 0.7f) else Tema.borde, forma)
        .clickable(enabled = habilitado) { haptica.performHapticFeedback(HapticFeedbackType.LongPress); alCambiar(!activo) }
        .padding(start = 14.dp, end = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(texto, color = if (activo) Tema.texto else Tema.suave, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f))
        Switch(activo, null, Modifier.scale(0.78f), colors = SwitchDefaults.colors(checkedTrackColor = Tema.acento, checkedThumbColor = Color.White))
    }
}

/**
 * El fondo (0.9.8, decisión del usuario del 9-12: solo el desenfoque; la imagen o vídeo de fondo y la sala 3D se
 * descartan). «Ninguno»: la webcam la lleva el asistente, como siempre. «Desenfocar»: el puente del portátil (1.7.0)
 * la sirve desde la cámara de esta app, que recorta a la persona y desenfoca el fondo. Hace falta el puente en marcha:
 * con uno anterior (sin «fondo» en el mensaje), «Desenfocar» se ve apagado.
 */
@Composable
private fun Fondos(e: JSONObject, modifier: Modifier, alLlamada: () -> Unit) {
    val fondo = e.optString("fondo", "ninguno")
    val hayPuente = e.has("fondo")
    val ef = e.optJSONObject("efectos")   // puente 1.8.0: réflex y efectos
    fun sn(v: Boolean) = if (v) "si" else "no"
    Column(modifier.clip(forma16).background(Tema.tarjeta).padding(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val alto = Modifier.height(46.dp)
        Text(S.camFondo.t.uppercase(), color = Tema.suave, fontSize = 12.sp, letterSpacing = 2.sp, modifier = Modifier.padding(start = 10.dp, top = 4.dp))
        Row(alto, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for ((id, nombre) in listOf("ninguno" to S.camFondoNinguno.t, "desenfocar" to S.camFondoDesenfocar.t, "reflex" to S.camFondoReflex.t)) {
                val puede = id == "ninguno" || (hayPuente && (id != "reflex" || ef != null))
                Opcion(nombre, fondo == id, Modifier.weight(1f).fillMaxHeight().alpha(if (puede) 1f else 0.35f)) {
                    if (puede && fondo != id) Enlace.enviar("camara fondo $id")
                }
            }
        }
        if (ef != null) {
            // los calcula el móvil; con cualquiera encendido la webcam la sirve webcam_fondo (a 30 fps, sin gran angular)
            Text(S.camEfectos.t.uppercase(), color = Tema.suave, fontSize = 12.sp, letterSpacing = 2.sp, modifier = Modifier.padding(start = 10.dp, top = 4.dp))
            val luz = ef.optInt("luz")
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Conmutador(S.camEncuadre.t, ef.optBoolean("encuadre"), Modifier.weight(1f)) { Enlace.enviar("camara efecto encuadre ${sn(it)}") }
                // la luz va por pasos al tocar: 40, 70, 100 y apagada
                Conmutador(if (luz > 0) S.camLuzNivel.f(luz) else S.camLuz.t, luz > 0, Modifier.weight(1f)) {
                    Enlace.enviar("camara efecto luz ${when { luz <= 0 -> 40; luz < 70 -> 70; luz < 100 -> 100; else -> 0 }}")
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Conmutador(S.camExposicion.t, ef.optBoolean("cara"), Modifier.weight(1f)) { Enlace.enviar("camara efecto cara ${sn(it)}") }
                Conmutador(S.camSinRuido.t, ef.optBoolean("ruido"), Modifier.weight(1f)) { Enlace.enviar("camara efecto ruido ${sn(it)}") }
            }
        }
        BotonGrande(S.modoLlamada.t, Tema.acento.copy(alpha = 0.22f), Modifier.fillMaxWidth(), alLlamada)
    }
}

/**
 * Vista previa de la cámara (0.5.0; antes aquí estaba «Fotos al Escritorio», que el usuario pidió quitar el 8-12): lo que
 * ve la lente que tenga elegida la webcam. Desde la 0.8.3 es el recuadro entero, sin título; el punto verde de
 * arriba a la derecha dice que la imagen es de ahora. El permiso de cámara se pide solo desde el botón de aquí.
 */
@Composable
private fun PanelVista(e: JSONObject, modifier: Modifier, llenar: Boolean) {
    val ctx = LocalContext.current
    val a = e.optJSONObject("ajustes") ?: JSONObject()
    val lente = a.optString("camara", "front")
    var permiso by remember { mutableStateOf(VistaPrevia.permiso(ctx)) }
    val pedir = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok -> permiso = ok; VistaPrevia.oportunidad.intValue++ }
    val enCurso by VistaPrevia.enCurso
    VistaPrevia.oportunidad.intValue   // para repintar el motivo cuando cambie algo
    val webcam = webcamDe(e).optString("estado")
    Box((if (llenar) modifier else modifier.aspectRatio(16f / 9f)).clip(forma16).background(Color(0xFF05080F)),
        contentAlignment = Alignment.Center) {
        if (permiso && !TranscripcionService.activa) VistaCamara(lente, a.optBoolean("espejo"), true, Modifier.fillMaxSize())
        if (enCurso == null) {
            val texto = when {
                !permiso -> S.vpPermiso.t
                TranscripcionService.activa -> S.vpTranscribe.t
                webcam == "en_uso" || webcam == "arrancando" -> S.vpWebcam.t
                webcam != "lista" && webcam != "apagada" -> S.vpAsistente.t
                lente == "wide" && VistaPrevia.idDe("wide") == null -> S.vpGranAngular.t
                VistaPrevia.ocupada() -> S.vpOcupada.t
                VistaPrevia.motivo.isNotEmpty() && VistaPrevia.motivo != "cambio de vista" -> S.vpEchada.f(VistaPrevia.motivo)
                else -> S.vpAbriendo.t
            }
            Column(Modifier.padding(20.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                DibujoIcono(Icono.CAMARA, Tema.gris, Modifier.size(36.dp))
                Spacer(Modifier.height(10.dp))
                Text(texto, color = Tema.suave, fontSize = 14.sp, textAlign = TextAlign.Center)
                if (!permiso) {
                    Spacer(Modifier.height(14.dp))
                    BotonGrande(S.permitirCamara.t, Tema.acento.copy(alpha = 0.25f), Modifier.fillMaxWidth(0.8f)) { pedir.launch(android.Manifest.permission.CAMERA) }
                }
            }
        } else {
            Box(Modifier.align(Alignment.TopEnd).padding(14.dp).size(10.dp).clip(CircleShape).background(Tema.verde))
        }
    }
}

@Composable
fun BotonGrande(texto: String, fondo: Color, modifier: Modifier = Modifier.fillMaxWidth(), alPulsar: () -> Unit) {
    val haptica = LocalHapticFeedback.current
    Box(modifier.height(56.dp).clip(RoundedCornerShape(28.dp)).background(fondo)
        .clickable { haptica.performHapticFeedback(HapticFeedbackType.LongPress); alPulsar() },
        contentAlignment = Alignment.Center) {
        Text(texto, color = Tema.texto, fontSize = 17.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
fun Opcion(texto: String, elegida: Boolean, modifier: Modifier = Modifier, alPulsar: () -> Unit) {
    Box(modifier.height(52.dp)
        .then(if (elegida) Modifier.border(3.dp, Tema.acento, RoundedCornerShape(14.dp)) else Modifier)
        .padding(3.dp).clip(RoundedCornerShape(11.dp)).background(if (elegida) Tema.tarjetaClara else Tema.fondo)
        .clickable(onClick = alPulsar), contentAlignment = Alignment.Center) {
        Text(texto, color = if (elegida) Tema.texto else Tema.suave, fontSize = 15.sp)
    }
}

@Composable
fun Interruptor(titulo: String, nota: String, activo: Boolean, alCambiar: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clickable { alCambiar(!activo) }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(titulo, color = Tema.texto, fontSize = 17.sp)
            if (nota.isNotEmpty()) Text(nota, color = Tema.suave, fontSize = 13.sp)
        }
        Switch(activo, alCambiar, colors = SwitchDefaults.colors(checkedTrackColor = Tema.acento, checkedThumbColor = Color.White))
    }
}
