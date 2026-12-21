package es.note10.mando

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.Locale

/** Sección Ajustes: cómo está todo (portátil, transcripción, cámara) y qué es esta app. Solo informa: no borra nada. */
@Composable
fun PantallaAjustes(alVolver: () -> Unit) {
    val ctx = LocalContext.current
    val cambios by Transcripcion.cambiosHistorial
    val datos by produceState<Triple<Long, Int, Long>?>(null, cambios) {
        value = withContext(Dispatchers.IO) {
            val modelos = File(ctx.getExternalFilesDir(null), "modelos").walkTopDown().filter { it.isFile }.sumOf { it.length() }
            val guardadas = Transcripcion.dir(ctx).listFiles { f -> f.name.endsWith(".json") } ?: emptyArray()
            Triple(modelos, guardadas.size, guardadas.sumOf { it.length() })
        }
    }
    val version = runCatching { ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName }.getOrNull() ?: "?"
    Column(Modifier.fillMaxSize()) {   // el fondo (malla quieta) lo pone App()
        CabeceraSeccion(Seccion.AJUSTES, alVolver)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val ancho = maxWidth > maxHeight
            val izquierda: @Composable ColumnScope.() -> Unit = {
                Tarjeta("Portátil") {
                    val e = Enlace.estado.value
                    Dato("Enlace", when (e) {
                        Enlace.Estado.CONECTADO -> "Conectado a ${Enlace.equipo.value}"
                        Enlace.Estado.COMPROBANDO -> "Comprobando la clave…"
                        Enlace.Estado.SIN_PORTATIL -> "Sin portátil"
                    })
                    if (Enlace.versionPuente.value.isNotEmpty()) Dato("Puente", Enlace.versionPuente.value)
                    Dato("Apps en la lista", "${Enlace.apps.size} (se eligen en apps.txt del portátil)")
                    Nota("Va por el cable (o la depuración por WiFi), a través de adb. La app solo acepta conexiones de adb y " +
                        "el puente solo obedece a esta app, con una clave que se dio por el cable.")
                }
                Spacer(Modifier.height(16.dp))
                Tarjeta("Cámara") {
                    val c = Enlace.camara.value
                    if (c == null) Dato("Asistente", "No está funcionando")
                    else {
                        Dato("Asistente", c.optString("version"))
                        c.optString("via").takeIf { it.isNotEmpty() }?.let { Dato("Conectado por", it) }
                    }
                }
            }
            val derecha: @Composable ColumnScope.() -> Unit = {
                Tarjeta("Transcripción") {
                    val d = datos
                    Dato("Modelos de voz", when {
                        d == null -> "…"
                        Voz.Rutas(File(ctx.getExternalFilesDir(null), "modelos")).completas() -> "Listos (${gb(d.first)})"
                        else -> "Faltan"
                    })
                    Dato("Guardadas", if (d == null) "…" else "${d.second} (${kb(d.third)})")
                    Dato("Dónde", "En el móvil: Android/data/es.note10.mando/files/transcripciones")
                    Dato("Por sesión", "Hasta 4 horas; se guarda cada minuto")
                    Dato("Carpeta del PC", Enlace.carpetaPc.value.ifEmpty { "Transcripciones (sin conexión)" })
                    if (Enlace.estado.value == Enlace.Estado.CONECTADO) {
                        Spacer(Modifier.height(8.dp))
                        BotonGrande("Cambiar la carpeta en el PC", Tema.tarjetaClara) { Enlace.enviar("carpeta elegir") }
                    }
                    Nota("Valores medidos el 7-12 con YouTube: la frase se corta con 1 s de silencio, el texto bueno (Parakeet) " +
                        "recibe al menos 3 s y el directo se cierra con 2 s de relleno para no perder la última palabra. " +
                        "El sonido solo se graba si lo pides (Grabar mi voz / Grabar la conversación): lo graba el portátil, " +
                        "en local, y se guarda junto a la transcripción en la carpeta del PC.")
                }
                Spacer(Modifier.height(16.dp))
                Tarjeta("Esta app") {
                    Dato("Versión", version)
                    Nota("Uso personal. No se publica nada.")
                }
            }
            if (ancho) {
                Row(Modifier.fillMaxSize().padding(start = 24.dp, end = 24.dp, bottom = 16.dp)) {
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), content = izquierda)
                    Spacer(Modifier.width(20.dp))
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), content = derecha)
                }
            } else {
                Column(Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, bottom = 16.dp).verticalScroll(rememberScrollState())) {
                    izquierda(); Spacer(Modifier.height(16.dp)); derecha()
                }
            }
        }
    }
}

private fun gb(b: Long) = String.format(Locale.forLanguageTag("es-ES"), "%.1f GB", b / 1e9)
private fun kb(b: Long) = if (b < 1_000_000) "${(b + 999) / 1000} KB" else String.format(Locale.forLanguageTag("es-ES"), "%.1f MB", b / 1e6)

@Composable
private fun Tarjeta(titulo: String, contenido: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Tema.tarjeta).padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(titulo, color = Tema.acento, fontSize = 17.sp, fontWeight = FontWeight.Medium)
        contenido()
    }
}

@Composable
private fun Dato(nombre: String, valor: String) {
    Row {
        Text(nombre, color = Tema.suave, fontSize = 15.sp, modifier = Modifier.width(150.dp))
        Text(valor, color = Tema.texto, fontSize = 15.sp, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun Nota(t: String) { Text(t, color = Tema.gris, fontSize = 13.sp, lineHeight = 18.sp) }
