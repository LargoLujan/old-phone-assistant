package es.note10.mando

import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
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
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView

/**
 * «Modo llamada» (1.0.0, 9-12-2026): para las videollamadas con el Note de webcam y la lente delantera.
 * - Junto a la lente, la ventana de la llamada de Teams en pequeño (retorno.py en el portátil): se mira a quien habla
 *   casi mirando a cámara.
 * - Al lado, la chuleta (chuleta.txt en el PC; «Editar en el PC» la abre en el Bloc de notas).
 * - Borde rojo y «EN DIRECTO» mientras una aplicación del PC usa la webcam.
 * La lente del Note 10+ está arriba en el centro con el móvil de pie: según el giro de la pantalla, el vídeo se pone
 * en el lado de la lente. La pantalla no se apaga mientras está abierto; al salir, el portátil deja de mandar.
 */
@Composable
fun PantallaLlamada(alSalir: () -> Unit) {
    val vista = LocalView.current
    DisposableEffect(Unit) {
        vista.keepScreenOn = true
        Retorno.empezar()
        onDispose { vista.keepScreenOn = false; Retorno.parar() }
    }
    BackHandler { alSalir() }
    val ctx = LocalContext.current
    val conf = LocalConfiguration.current
    val giro = remember(conf) { ctx.display?.rotation ?: Surface.ROTATION_0 }
    val e = Enlace.camara.value
    val directo = e != null && webcamDe(e).optString("estado") == "en_uso"
    // «Cambiar de lado»: de serie, el vídeo junto a la lente; cambiado, la chuleta junto a la lente
    var cambiado by rememberSaveable { mutableStateOf(false) }
    val cambiar = { cambiado = !cambiado }
    Box(Modifier.fillMaxSize().background(Color.Black).then(if (directo) Modifier.border(5.dp, Tema.rojo) else Modifier).padding(12.dp)) {
        when (giro) {
            Surface.ROTATION_90, Surface.ROTATION_270 -> Row(Modifier.fillMaxSize()) {   // la lente, a la izquierda (90) o a la derecha (270)
                val videoPrimero = (giro == Surface.ROTATION_90) != cambiado
                if (videoPrimero) VideoRetorno(Modifier.weight(0.52f).fillMaxHeight())
                else Lateral(Modifier.weight(0.48f).fillMaxHeight(), directo, alSalir, cambiar)
                Spacer(Modifier.width(14.dp))
                if (videoPrimero) Lateral(Modifier.weight(0.48f).fillMaxHeight(), directo, alSalir, cambiar)
                else VideoRetorno(Modifier.weight(0.52f).fillMaxHeight())
            }
            else -> Column(Modifier.fillMaxSize()) {                 // de pie: la lente arriba (0) o abajo (180)
                val videoPrimero = (giro != Surface.ROTATION_180) != cambiado
                if (videoPrimero) VideoRetorno(Modifier.fillMaxWidth())
                else Lateral(Modifier.weight(1f).fillMaxWidth(), directo, alSalir, cambiar)
                Spacer(Modifier.height(12.dp))
                if (videoPrimero) Lateral(Modifier.weight(1f).fillMaxWidth(), directo, alSalir, cambiar)
                else VideoRetorno(Modifier.fillMaxWidth())
            }
        }
    }
}

/** El vídeo de la llamada (16:9, decodificado por MediaCodec directo a esta superficie) con el estado encima. */
@Composable
private fun VideoRetorno(modifier: Modifier) {
    val estado = Retorno.estado.value
    val imagen = Retorno.hayImagen.value
    Box(modifier, contentAlignment = Alignment.Center) {
        Box(Modifier.fillMaxWidth().aspectRatio(16f / 9f).background(Color(0xFF0B0F18)), contentAlignment = Alignment.Center) {
            AndroidView(factory = { c ->
                SurfaceView(c).apply {
                    holder.addCallback(object : SurfaceHolder.Callback {
                        override fun surfaceCreated(h: SurfaceHolder) = Retorno.superficie(h.surface)
                        override fun surfaceChanged(h: SurfaceHolder, f: Int, w: Int, a: Int) = Retorno.superficie(h.surface)
                        override fun surfaceDestroyed(h: SurfaceHolder) = Retorno.superficie(null)
                    })
                }
            }, modifier = Modifier.fillMaxSize())
            if (!imagen || estado.isNotEmpty()) {
                Text(estado.ifEmpty { S.llConectando.t }, color = Tema.suave, fontSize = 16.sp, textAlign = TextAlign.Center,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(Color(0xCC05080F)).padding(horizontal = 14.dp, vertical = 8.dp))
            }
        }
    }
}

/** EN DIRECTO, los botones y la chuleta. */
@Composable
private fun Lateral(modifier: Modifier, directo: Boolean, alSalir: () -> Unit, alCambiar: () -> Unit) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Box(Modifier.size(12.dp).clip(CircleShape).background(if (directo) Tema.rojo else Tema.gris))
            Text(if (directo) S.llEnDirecto.t else S.llSinUsar.t, color = if (directo) Tema.rojo else Tema.suave,
                fontSize = 15.sp, fontWeight = if (directo) FontWeight.Bold else FontWeight.Normal, modifier = Modifier.weight(1f))
            BotonLlamada(S.llSalir.t, Tema.tarjetaClara, alSalir)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            BotonLlamada(S.llOtraVentana.t, Tema.tarjeta) { Enlace.enviar("retorno siguiente") }
            BotonLlamada(S.llEditar.t, Tema.tarjeta) { Enlace.enviar("chuleta editar") }
            BotonLlamada(S.llCambiarLado.t, Tema.tarjeta, alCambiar)
        }
        val texto = Enlace.chuleta.value
        Text(texto.ifBlank { S.llSinChuleta.t }, color = if (texto.isBlank()) Tema.suave else Tema.texto,
            fontSize = if (texto.isBlank()) 15.sp else 21.sp, lineHeight = if (texto.isBlank()) 20.sp else 28.sp,
            modifier = Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()))
    }
}

@Composable
private fun BotonLlamada(texto: String, fondo: Color, alPulsar: () -> Unit) {
    val haptica = LocalHapticFeedback.current
    Box(Modifier.height(40.dp).clip(RoundedCornerShape(20.dp)).background(fondo)
        .clickable { haptica.performHapticFeedback(HapticFeedbackType.LongPress); alPulsar() }
        .padding(horizontal = 16.dp), contentAlignment = Alignment.Center) {
        Text(texto, color = Tema.texto, fontSize = 14.sp, maxLines = 1)
    }
}
