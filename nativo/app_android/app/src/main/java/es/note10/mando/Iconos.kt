package es.note10.mando

import androidx.compose.foundation.Canvas
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate

/** Colores de la app: tema oscuro de consola, con el rojo y el azul de los mandos. */
object Tema {
    // 0.4.0: azul noche, cian y violeta; el rojo, solo para lo que graba o está en vivo
    val fondo = Color(0xFF0B1220)
    val fondoProfundo = Color(0xFF060A14)
    val tarjeta = Color(0xFF131D31)
    val tarjetaClara = Color(0xFF1C2942)
    val borde = Color(0x2EA5F3FC)        // borde de luz de las tarjetas de cristal
    val texto = Color(0xFFF1F5F9)
    val suave = Color(0xFF94A3B8)
    val acento = Color(0xFF22D3EE)      // cian
    val turquesa = Color(0xFF2DD4BF)
    val violeta = Color(0xFF8B5CF6)
    val ambar = Color(0xFFFBBF24)
    val rojo = Color(0xFFFF4D5E)
    val azul = Color(0xFF38BDF8)
    val morado = Color(0xFF8B5CF6)
    val verde = Color(0xFF4ADE80)
    val gris = Color(0xFF5B6B82)
}

/** Iconos dibujados en código (sin bibliotecas ni descargas), en una rejilla de 24×24. */
enum class Icono { CAMARA, PC, ONDA, ENGRANAJE, PLAY_PAUSA, ANTERIOR, SIGUIENTE, VOL_MENOS, VOL_MAS, SILENCIO,
    FOTOS, APAGAR, ATRAS, PORTATIL, GRABAR, PARAR, PERFIL,
    // herramientas del PC (0.8.0)
    CANDADO, MICRO, MICRO_NO, DIAPOS, CASCOS, AURICULARES, ALTAVOZ_ONDAS, CARPETA }

@Composable
fun DibujoIcono(icono: Icono, color: Color, modifier: Modifier) {
    Canvas(modifier) { dibujar(icono, color) }
}

private fun DrawScope.dibujar(icono: Icono, color: Color) {
    val k = size.minDimension / 24f
    val ox = (size.width - 24f * k) / 2f
    val oy = (size.height - 24f * k) / 2f
    fun p(x: Float, y: Float) = Offset(ox + x * k, oy + y * k)
    val trazo = Stroke(width = 2.2f * k, cap = StrokeCap.Round, join = StrokeJoin.Round)
    fun camino(vararg puntos: Pair<Float, Float>, cerrar: Boolean = false) = Path().apply {
        puntos.forEachIndexed { i, (x, y) -> val q = p(x, y); if (i == 0) moveTo(q.x, q.y) else lineTo(q.x, q.y) }
        if (cerrar) close()
    }
    fun linea(x1: Float, y1: Float, x2: Float, y2: Float) =
        drawLine(color, p(x1, y1), p(x2, y2), strokeWidth = 2.2f * k, cap = StrokeCap.Round)
    fun altavoz() = drawPath(camino(3f to 9.5f, 7f to 9.5f, 12f to 5f, 12f to 19f, 7f to 14.5f, 3f to 14.5f, cerrar = true), color)

    when (icono) {
        Icono.CAMARA -> {
            drawRoundRect(color, p(2f, 7f), Size(20f * k, 13f * k), CornerRadius(2.5f * k), style = trazo)
            drawPath(camino(8f to 7f, 9.5f to 4.5f, 14.5f to 4.5f, 16f to 7f), color, style = trazo)
            drawCircle(color, 4f * k, p(12f, 13.5f), style = trazo)
            drawCircle(color, 1.1f * k, p(18.5f, 10f))
        }
        Icono.PC -> {
            drawRoundRect(color, p(2f, 4f), Size(20f * k, 12.5f * k), CornerRadius(1.8f * k), style = trazo)
            linea(12f, 16.5f, 12f, 20f); linea(8f, 20f, 16f, 20f)
        }
        Icono.PORTATIL -> {
            drawRoundRect(color, p(4.5f, 5.5f), Size(15f * k, 10f * k), CornerRadius(1.5f * k), style = trazo)
            linea(2f, 18.5f, 22f, 18.5f)
        }
        Icono.ONDA -> {
            val alturas = floatArrayOf(5f, 11f, 17f, 9f, 13f, 5f)
            alturas.forEachIndexed { i, h -> val x = 3f + i * 3.6f; linea(x, 12f - h / 2f, x, 12f + h / 2f) }
        }
        Icono.ENGRANAJE -> {
            for (i in 0 until 8) rotate(i * 45f, p(12f, 12f)) {
                drawRoundRect(color, p(10.3f, 1.8f), Size(3.4f * k, 4.6f * k), CornerRadius(0.8f * k))
            }
            drawCircle(color, 7f * k, p(12f, 12f), style = Stroke(width = 3f * k))
            drawCircle(color, 2.6f * k, p(12f, 12f), style = trazo)
        }
        Icono.PLAY_PAUSA -> {
            drawPath(camino(3f to 5f, 3f to 19f, 12f to 12f, cerrar = true), color)
            drawRoundRect(color, p(14.5f, 5f), Size(2.6f * k, 14f * k), CornerRadius(0.8f * k))
            drawRoundRect(color, p(19f, 5f), Size(2.6f * k, 14f * k), CornerRadius(0.8f * k))
        }
        Icono.ANTERIOR -> {
            drawRoundRect(color, p(4f, 5f), Size(2.8f * k, 14f * k), CornerRadius(0.8f * k))
            drawPath(camino(20f to 5f, 20f to 19f, 8.5f to 12f, cerrar = true), color)
        }
        Icono.SIGUIENTE -> {
            drawRoundRect(color, p(17.2f, 5f), Size(2.8f * k, 14f * k), CornerRadius(0.8f * k))
            drawPath(camino(4f to 5f, 4f to 19f, 15.5f to 12f, cerrar = true), color)
        }
        Icono.VOL_MENOS -> { altavoz(); linea(15f, 12f, 21f, 12f) }
        Icono.VOL_MAS -> { altavoz(); linea(15f, 12f, 21f, 12f); linea(18f, 9f, 18f, 15f) }
        Icono.SILENCIO -> { altavoz(); linea(15f, 9f, 21f, 15f); linea(21f, 9f, 15f, 15f) }
        Icono.FOTOS -> {
            drawRoundRect(color, p(3f, 5f), Size(18f * k, 14f * k), CornerRadius(2f * k), style = trazo)
            drawPath(camino(5.5f to 16.5f, 10f to 11f, 13f to 14f, 15f to 12f, 18.5f to 16.5f), color, style = trazo)
            drawCircle(color, 1.5f * k, p(16f, 8.8f))
        }
        Icono.APAGAR -> {
            drawArc(color, -60f, 300f, false, p(5f, 6f), Size(14f * k, 14f * k), style = trazo)
            linea(12f, 3f, 12f, 11f)
        }
        Icono.ATRAS -> drawPath(camino(15f to 5f, 8f to 12f, 15f to 19f), color, style = trazo)
        Icono.GRABAR -> drawCircle(color, 7f * k, p(12f, 12f))
        Icono.PARAR -> drawRoundRect(color, p(6f, 6f), Size(12f * k, 12f * k), CornerRadius(2f * k))
        Icono.CANDADO -> {
            drawRoundRect(color, p(5f, 11f), Size(14f * k, 10f * k), CornerRadius(2f * k), style = trazo)
            drawArc(color, 180f, 180f, false, p(8f, 3.5f), Size(8f * k, 8f * k), style = trazo)
            linea(8f, 7.5f, 8f, 11f); linea(16f, 7.5f, 16f, 11f)
            drawCircle(color, 1.3f * k, p(12f, 16f))
        }
        Icono.MICRO, Icono.MICRO_NO -> {
            drawRoundRect(color, p(9f, 2.5f), Size(6f * k, 11.5f * k), CornerRadius(3f * k), style = trazo)
            drawArc(color, 0f, 180f, false, p(5.5f, 5f), Size(13f * k, 12.5f * k), style = trazo)
            linea(12f, 17.5f, 12f, 21f); linea(8.5f, 21f, 15.5f, 21f)
            if (icono == Icono.MICRO_NO) linea(4f, 3.5f, 20f, 20.5f)
        }
        Icono.DIAPOS -> {
            drawRoundRect(color, p(2.5f, 3.5f), Size(19f * k, 12.5f * k), CornerRadius(1.8f * k), style = trazo)
            drawPath(camino(10f to 7f, 10f to 12.5f, 14.8f to 9.75f, cerrar = true), color)
            linea(12f, 16f, 8f, 21f); linea(12f, 16f, 16f, 21f)
        }
        Icono.CASCOS, Icono.AURICULARES -> {
            drawArc(color, 180f, 180f, false, p(4f, 4f), Size(16f * k, 16f * k), style = trazo)
            linea(4f, 12f, 4f, 14f); linea(20f, 12f, 20f, 14f)
            drawRoundRect(color, p(2.5f, 13f), Size(4.5f * k, 7f * k), CornerRadius(1.6f * k))
            drawRoundRect(color, p(17f, 13f), Size(4.5f * k, 7f * k), CornerRadius(1.6f * k))
            if (icono == Icono.AURICULARES) { drawPath(camino(5f to 19.5f, 7.5f to 22f, 12f to 22f), color, style = trazo) }
        }
        Icono.CARPETA -> drawPath(camino(2.5f to 6f, 9f to 6f, 11f to 8.5f, 21.5f to 8.5f, 21.5f to 19f, 2.5f to 19f, cerrar = true), color, style = trazo)
        Icono.ALTAVOZ_ONDAS -> {
            altavoz()
            drawArc(color, -50f, 100f, false, p(9f, 7f), Size(10f * k, 10f * k), style = trazo)
            drawArc(color, -50f, 100f, false, p(7.5f, 3.5f), Size(17f * k, 17f * k), style = trazo)
        }
        Icono.PERFIL -> {
            drawCircle(color, 3.8f * k, p(12f, 8.5f), style = trazo)
            drawPath(Path().apply { val a = p(4.5f, 20f); moveTo(a.x, a.y); val b = p(4.5f, 15.5f); val c = p(8f, 13.5f); val d = p(12f, 13.5f)
                cubicTo(b.x, b.y, c.x, c.y, d.x, d.y); val e = p(16f, 13.5f); val f = p(19.5f, 15.5f); val g = p(19.5f, 20f); cubicTo(e.x, e.y, f.x, f.y, g.x, g.y) }, color, style = trazo)
        }
    }
}
