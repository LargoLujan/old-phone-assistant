package es.note10.mando

import java.nio.ByteBuffer
import kotlin.math.abs
import kotlin.math.exp

/**
 * Encuadre automático y dónde está la cara (9-12-2026, se pidió: «que la imagen te siga»). Solo números, sin
 * nada de OpenGL: con cada máscara de la persona (256x144) se mira dónde está, dónde tiene la cabeza y lo ancha que
 * sale, y de ahí el recorte de la imagen entera que se enseña (centro y zoom), que se mueve suave hacia su objetivo
 * en cada cuadro.
 *
 * Coordenadas: todo en fracciones de la imagen entera de salida (u de 0 a 1 de izquierda a derecha, v de 0 a 1 de
 * arriba abajo); el radio de la cara, en fracciones del alto.
 *
 * [activo] = false: no hay zoom (el recorte es la imagen entera), pero se sigue calculando la cara (para la luz).
 * Sin persona (máscara casi vacía), pasado 1,5 s vuelve despacio a la imagen entera; la cara deja de valer
 * ([hayCara] = false) y la luz se apaga sola, porque sin máscara no hay persona a la que iluminar.
 */
class Encuadre(private val activo: Boolean, zoomMax: Float, private val aspecto: Float) {
    companion object {
        /** Ancho de los hombros en el recorte (encuadre de cabeza y hombros). */
        private const val HOMBROS = 0.62f
        /** Hueco por encima de la cabeza, en fracción del alto del recorte. */
        private const val AIRE = 0.10f
        /** Tiempos de los movimientos (s): posición y zoom, y la cara (para la luz). */
        private const val TAU_POS = 0.8f
        private const val TAU_ZOOM = 1.2f
        private const val TAU_CARA = 0.35f
    }

    private val zTope = zoomMax.coerceIn(1f, 2f)
    // actual (lo que se dibuja) y objetivo
    var cx = 0.5f; private set
    var cy = 0.5f; private set
    var z = 1f; private set
    private var ox = 0.5f; private var oy = 0.5f; private var oz = 1f
    // la cara (suavizada) y su objetivo
    var caraX = 0.5f; private set
    var caraY = 0.35f; private set
    var caraR = 0.15f; private set
    private var ocX = 0.5f; private var ocY = 0.35f; private var ocR = 0.15f
    @Volatile var hayCara = false; private set
    private var ultimaPersona = 0L
    private var tAnterior = 0L
    // para el registro
    var mascaras = 0; private set
    var conPersona = 0; private set
    private var porColumna = IntArray(Segmentador.ANCHO)

    /** Una máscara nueva: la salida ocupa [mx],[my] [mw]x[mh] dentro de los 256x144 (0-255 por punto). */
    fun persona(b: ByteBuffer, mx: Int, my: Int, mw: Int, mh: Int, ahora: Long) {
        mascaras++
        val w = Segmentador.ANCHO
        porColumna.fill(0)
        val umbralFila = maxOf(3, mw / 50)
        var n = 0; var sumaX = 0L; var cabeza = -1
        for (y in my until my + mh) {
            var nf = 0
            val base = y * w
            for (x in mx until mx + mw) {
                if ((b.get(base + x).toInt() and 0xFF) > 127) { nf++; sumaX += x; porColumna[x]++ }
            }
            if (cabeza < 0 && nf >= umbralFila) cabeza = y
            n += nf
        }
        if (n < 0.02f * mw * mh || cabeza < 0) return   // nadie: se queda; a los 1,5 s, a la imagen entera
        var x0 = -1; var x1 = -1
        for (x in mx until mx + mw) if (porColumna[x] >= 3) { if (x0 < 0) x0 = x; x1 = x }
        if (x0 < 0) return
        // la cabeza: la franja de arriba de la persona (lo que mide de alto un poco más que de ancho una cabeza)
        val franja = maxOf(3, mh / 6)
        var nc = 0; var sumaCX = 0L; var c0 = Int.MAX_VALUE; var c1 = -1
        for (y in cabeza until minOf(my + mh, cabeza + franja)) {
            val base = y * w
            for (x in mx until mx + mw) {
                if ((b.get(base + x).toInt() and 0xFF) > 127) {
                    nc++; sumaCX += x
                    if (x < c0) c0 = x
                    if (x > c1) c1 = x
                }
            }
        }
        conPersona++
        ultimaPersona = ahora
        val centroU = (sumaX.toFloat() / n - mx) / mw
        val arribaV = (cabeza - my).toFloat() / mh
        val anchoU = (x1 - x0 + 1).toFloat() / mw
        val cabezaU = if (nc > 0) (sumaCX.toFloat() / nc - mx) / mw else centroU
        val cabezaAncho = if (c1 >= c0) ((c1 - c0 + 1).toFloat() / mw).coerceIn(0.03f, 0.5f) else 0.12f
        // la cara: radio en altos de la imagen (el ancho de la cabeza pasa a altos con el formato), centro un poco
        // por debajo de lo más alto de la cabeza
        val r = (cabezaAncho * aspecto * 0.5f).coerceIn(0.04f, 0.4f)
        ocX = cabezaU; ocY = (arribaV + r * 1.15f).coerceIn(0f, 1f); ocR = r * 1.25f
        if (!hayCara) { caraX = ocX; caraY = ocY; caraR = ocR }
        hayCara = true
        if (!activo) return
        // objetivo del recorte: hombros a ~62 % del ancho, la cabeza con algo de aire arriba, centrado entre la
        // cabeza y el cuerpo
        val zt = (HOMBROS / maxOf(anchoU, 0.05f)).coerceIn(1f, zTope)
        val alto = 1f / zt
        val xt = 0.5f * (cabezaU + centroU)
        val yt = arribaV - AIRE * alto + 0.5f * alto
        // zona muerta: los movimientos pequeños (y el temblor de la máscara) no mueven el encuadre
        val vista = 1f / z
        if (abs(xt - ox) > 0.05f * vista || abs(yt - oy) > 0.05f * vista || abs(zt - oz) > 0.06f) {
            ox = xt; oy = yt; oz = zt
        }
    }

    /** Un cuadro: acerca lo que se dibuja al objetivo, con tiempos de ~1 s (sin saltos). */
    fun paso(ahora: Long) {
        val dt = if (tAnterior == 0L) 0f else ((ahora - tAnterior) / 1000f).coerceIn(0f, 0.2f)
        tAnterior = ahora
        if (ultimaPersona > 0 && ahora - ultimaPersona > 1500) {
            ox = 0.5f; oy = 0.5f; oz = 1f
            hayCara = false
        }
        val kp = 1f - exp(-dt / TAU_POS)
        val kz = 1f - exp(-dt / TAU_ZOOM)
        val kc = 1f - exp(-dt / TAU_CARA)
        if (activo) {
            z += (oz - z) * kz
            cx += (ox - cx) * kp
            cy += (oy - cy) * kp
            // que el recorte no se salga de la imagen
            val m = 0.5f / z
            cx = cx.coerceIn(m, 1f - m)
            cy = cy.coerceIn(m, 1f - m)
        }
        caraX += (ocX - caraX) * kc
        caraY += (ocY - caraY) * kc
        caraR += (ocR - caraR) * kc
    }

    /** El recorte que se enseña: x, y (esquina de arriba a la izquierda), ancho y alto, en fracciones de la imagen. */
    fun rect(r: FloatArray) {
        if (!activo) { r[0] = 0f; r[1] = 0f; r[2] = 1f; r[3] = 1f; return }
        val s = 1f / z
        r[0] = (cx - s / 2).coerceIn(0f, 1f - s); r[1] = (cy - s / 2).coerceIn(0f, 1f - s); r[2] = s; r[3] = s
    }
}
