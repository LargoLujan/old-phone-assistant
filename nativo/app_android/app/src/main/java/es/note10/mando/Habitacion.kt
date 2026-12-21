package es.note10.mando

import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.os.SystemClock
import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Locale
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Paso 1 del 3D (0.9.7, 8-12-2026; orden aprobado: primero esto, medido en el Note, y luego la cabaña
 * realista): una habitación sencilla alrededor de la persona y una cámara virtual que le sigue.
 *
 * Cómo está hecho, pensado para que la cabaña de verdad (modelada e iluminada una vez en Blender) solo cambie la malla
 * y las texturas:
 * - La sala es una malla de rectángulos con texturas, dibujada en cada cuadro con prueba de profundidad en su propio
 *   framebuffer, a la resolución de la salida. Cada superficie lleva dos texturas: la de su material (madera, suelo,
 *   pintura, que se repiten) y un mapa de luz de 2048x2048 con la luz ya calculada («horneada»). Es lo que costará la
 *   cabaña: dos lecturas de textura por píxel.
 * - Sin descargas: las texturas y el mapa de luz se generan en la GPU del móvil al arrancar (unos milisegundos). El
 *   mapa de luz se hornea con la misma malla: luz del cielo por la ventana (con lo que tapa la pared), sol bajo de
 *   invierno con la sombra del marco, una lámpara cálida detrás de la cámara y algo de rebote en las esquinas.
 * - La persona es un cartel plano a [D] metros de la cámara de verdad, del tamaño de lo que ve esa cámara a esa
 *   distancia. Para cada píxel de la salida se lanza un rayo desde la cámara virtual: donde corta al cartel se lee la
 *   cámara y la máscara (o los coeficientes del filtro guiado) en ese punto; donde la máscara dice fondo, la sala.
 *   El recorte y el filtro guiado no se tocan: siguen trabajando con la imagen entera de la cámara de verdad.
 * - La cámara virtual mira a la persona (lo que dice la máscara: dónde está, dónde tiene la cabeza y lo ancha que
 *   sale), se acerca o se aleja y se desplaza un poco hacia su lado, siempre sin salirse de lo que ve la cámara de
 *   verdad a esa distancia (así nunca se ve a la persona cortada). Con muelles sin rebote y una zona muerta, para que
 *   el ruido de la máscara no la haga temblar. Nunca le rodea: no hay imagen de su espalda.
 *
 * [camara]: «sigue» (la normal), «fija» (centrada, sin moverse) o «barrido» (se mueve sola de lado a lado y acerca y
 * aleja, sin mirar la máscara: para medir el peor caso sin nadie delante). [escenaPct]: resolución de la sala en %
 * de la salida (para medir). [zoomMax]: cuánto puede acercarse (lo que da de más la resolución de la cámara).
 * [soloSala]: sin persona (para ver la sala sola; no sale nada de la cámara).
 */
class Habitacion(private val ancho: Int, private val alto: Int, private val camara: String,
                 escenaPct: Int, zoomMax: Float, private val soloSala: Boolean) {

    private data class V(val x: Float, val y: Float, val z: Float) {
        operator fun plus(o: V) = V(x + o.x, y + o.y, z + o.z)
        operator fun minus(o: V) = V(x - o.x, y - o.y, z - o.z)
        operator fun times(k: Float) = V(x * k, y * k, z * k)
        infix fun dot(o: V) = x * o.x + y * o.y + z * o.z
        infix fun cruz(o: V) = V(y * o.z - z * o.y, z * o.x - x * o.z, x * o.y - y * o.x)
        fun largo() = sqrt(this dot this)
        fun unit() = this * (1f / largo())
    }

    /** Un rectángulo: esquina [o], lados [eu] y [ev], normal [n] (hacia donde se ve), material, metros por tesela. */
    private class Quad(val o: V, val eu: V, val ev: V, val n: V, val mat: Int, val tesela: Float) {
        // su trozo del mapa de luz, en píxeles (esquina con el margen, y tamaño sin él)
        var lx = 0; var ly = 0; var lw = 0; var lh = 0
    }

    private class Cam(val p: V, val f: V, val r: V, val u: V, val tx: Float, val ty: Float)

    companion object {
        private const val TAG = "Habitacion"
        // La sala, en metros, vista desde la cámara de verdad (en el origen, mirando a +z; x a la derecha, y arriba).
        // Unos 5 m²: 2,4 de ancho y 2,2 hasta la pared del fondo (más 0,6 detrás de la cámara). La pared de la
        // izquierda queda cerca (se ve de lado, con la madera en perspectiva) y la ventana, a la derecha de la persona.
        const val XL = -0.8f; const val XR = 1.6f; const val YF = -1.15f; const val YC = 1.25f
        const val ZF = -0.6f; const val ZIN = 2.2f; const val ZOUT = 2.55f
        // el hueco de la ventana (1 x 1,05 m; alféizar a 0,85 m del suelo) y el marco blanco, metido en el hueco
        const val VX0 = 0.15f; const val VX1 = 1.15f; const val VY0 = -0.30f; const val VY1 = 0.75f
        const val ZM0 = 2.34f; const val ZM1 = 2.42f; const val ZV = 2.43f
        const val MARCO = 0.075f; const val PARTELUZ = 0.045f; const val TRAVESANO = 0.015f
        /** La persona: un cartel plano a esta distancia de la cámara. */
        const val D = 0.9f
        /** Medio campo de visión del lado largo de la imagen (unos 66°). */
        const val TAN_LARGO = 0.65f
        /** Qué parte del ancho de la imagen quiere que ocupe la persona. */
        const val ENCUADRE = 0.55f
        private const val LM = 2048       // el mapa de luz: lo que usaría la cabaña horneada
        private const val ALB = 1024      // las texturas de madera
        private const val PXM = 256f      // píxeles del mapa de luz por metro
        private const val PAD = 3         // margen de cada trozo del mapa de luz
        const val MAT_MADERA = 0; const val MAT_SUELO = 1; const val MAT_PINTURA = 2; const val MAT_LEJOS = 3
        const val MAT_CERCA = 4
        private const val N_MAT = 5
        // el sol de invierno: bajo, desde la derecha de la ventana (dirección en la que viaja la luz, ya normalizada)
        private val SOL = V(-0.85f, -0.12f, -0.5f).let { it.unit() }

        private fun f(x: Float) = String.format(Locale.ROOT, "%.5f", x)

        private const val VS_PLANO = """
            attribute vec4 aPos;
            varying vec2 vUv;
            void main() { vUv = aPos.xy * 0.5 + 0.5; gl_Position = vec4(aPos.xy, 0.0, 1.0); }
        """
        /** Ruido (sin seno: igual en cualquier GPU) que se repite con periodo [per] (para texturas que se repiten). */
        private const val RUIDO = """
            float h12(vec2 p) { vec3 p3 = fract(vec3(p.xyx) * 0.1031); p3 += dot(p3, p3.yzx + 33.33); return fract((p3.x + p3.y) * p3.z); }
            float vn(vec2 p, vec2 per) {
                vec2 i = floor(p); vec2 f = fract(p); vec2 u = f * f * (3.0 - 2.0 * f);
                vec2 i1 = mod(i + vec2(1.0), per); i = mod(i, per);
                float a = h12(i); float b = h12(vec2(i1.x, i.y)); float c = h12(vec2(i.x, i1.y)); float d = h12(i1);
                return mix(mix(a, b, u.x), mix(c, d, u.x), u.y);
            }
            float fbm(vec2 p, vec2 per) {
                float s = 0.0; float a = 0.5;
                for (int k = 0; k < 5; k++) { s += a * vn(p, per); p *= 2.0; per *= 2.0; a *= 0.5; }
                return s;
            }
        """
        /** Madera de pino (paredes), tarima (suelo) o pintura blanca; una tesela que se repite. */
        private val GEN_MADERA = """
            precision highp float;
            varying vec2 vUv;
            uniform float uTipo;   // 0 pino, 1 suelo, 2 pintura blanca
            $RUIDO
            void main() {
                vec2 uv = vUv;
                if (uTipo > 1.5) {
                    float g = fbm(uv * vec2(4.0, 64.0), vec2(4.0, 64.0));
                    float n = fbm(uv * vec2(32.0), vec2(32.0));
                    gl_FragColor = vec4(vec3(0.95, 0.94, 0.91) * (0.96 + 0.03 * g + 0.02 * n), 1.0);
                    return;
                }
                float nb = uTipo > 0.5 ? 12.0 : 14.0;                 // tablas por tesela (de 2 m)
                float fila = floor(uv.y * nb); float fy = fract(uv.y * nb);
                float r1 = h12(vec2(fila, 3.7 + uTipo)); float r2 = h12(vec2(fila, 9.1 + uTipo));
                float g = fbm(vec2(uv.x * 3.0, uv.y * nb * 6.0) + vec2(0.0, fila * 1.7), vec2(3.0, nb * 6.0));
                float anillos = 0.5 + 0.5 * sin((fy * 2.0 + g * 3.0 + r1 * 6.0) * 12.566);
                float fino = fbm(vec2(uv.x * 40.0, uv.y * nb * 40.0), vec2(40.0, nb * 40.0));
                vec3 claro = uTipo > 0.5 ? vec3(0.60, 0.42, 0.27) : vec3(0.80, 0.62, 0.42);
                vec3 oscuro = uTipo > 0.5 ? vec3(0.40, 0.26, 0.15) : vec3(0.62, 0.44, 0.27);
                vec3 c = mix(oscuro, claro, 0.55 * anillos + 0.45 * g);
                c *= 0.88 + 0.24 * r2;
                c *= 0.93 + 0.07 * fino;
                // un nudo en algunas tablas
                float kx = fract(r2 * 7.31);
                float lx = fract(uv.x - kx + 0.5) - 0.5;
                float dk = length(vec2(lx / 0.012, (fy - 0.5) / 0.14));
                if (r1 > 0.55) c *= mix(0.5, 1.0, smoothstep(0.5, 1.3, dk));
                // ranura entre tablas y una junta de testa por fila
                float junta = smoothstep(0.0, 0.035, fy) * smoothstep(1.0, 0.965, fy);
                junta *= smoothstep(0.0015, 0.004, abs(fract(uv.x - r1 + 0.5) - 0.5));
                c *= mix(0.35, 1.0, junta);
                gl_FragColor = vec4(c, 1.0);
            }
        """
        /** Lo que se ve lejos por la ventana: cielo de invierno y tres cordilleras nevadas (un plano a 60 m). */
        private val GEN_LEJOS = """
            precision highp float;
            varying vec2 vUv;
            $RUIDO
            float cresta(float x, float s) {
                float r = 0.0; float a = 0.5; float fr = 1.0;
                for (int k = 0; k < 6; k++) {
                    float n = vn(vec2(x * fr + s, s * 3.1), vec2(10000.0));
                    r += a * (1.0 - abs(2.0 * n - 1.0)); a *= 0.5; fr *= 2.03;
                }
                return r;
            }
            float r2(vec2 p) {
                float r = 0.0; float a = 0.5;
                for (int k = 0; k < 5; k++) {
                    r += a * (1.0 - abs(2.0 * vn(p, vec2(10000.0)) - 1.0));
                    p = p * 2.07 + vec2(1.7, 9.2); a *= 0.5;
                }
                return r;
            }
            void main() {
                float x = mix(-15.0, 50.0, vUv.x); float y = mix(-20.0, 30.0, vUv.y);
                vec3 cielo = mix(vec3(0.82, 0.88, 0.95), vec3(0.36, 0.55, 0.85), smoothstep(-5.0, 30.0, y));
                vec3 c = cielo;
                for (int k = 0; k < 3; k++) {
                    float fk = float(k);
                    float fr = 0.045 + 0.03 * fk; float amp = 14.0 - 3.0 * fk; float s = 7.0 + fk * 13.0;
                    float base = 1.0 - 2.5 * fk - amp * 0.35;
                    float h = base + amp * cresta(x * fr, s);
                    if (y < h) {
                        // la luz sale de un relieve en 2D (no de la silueta: daría rayas verticales); el sol viene
                        // de la derecha
                        vec2 p = vec2(x * 0.11, y * 0.16) + vec2(fk * 31.0, fk * 17.0);
                        float e = 0.02;
                        float gx = r2(p - vec2(e, 0.0)) - r2(p + vec2(e, 0.0));
                        float gy = r2(p + vec2(0.0, e)) - r2(p - vec2(0.0, e));
                        float luz = clamp(0.5 + 16.0 * gx + 4.0 * gy, 0.0, 1.0);
                        vec3 nieve = mix(vec3(0.45, 0.53, 0.68), vec3(1.0, 0.98, 0.95), luz);
                        float roca = smoothstep(0.05, 0.11, abs(gx) + abs(gy))
                                   * smoothstep(0.35, 0.6, vn(vec2(x * 0.5, y * 0.8), vec2(10000.0)));
                        vec3 m = mix(nieve, vec3(0.26, 0.27, 0.31) * (0.6 + 0.6 * luz), roca * 0.85);
                        float bosque = smoothstep(h - 7.0, h - 9.0, y) * (0.5 + 0.5 * vn(vec2(x * 1.3, y * 0.7), vec2(10000.0)));
                        m = mix(m, vec3(0.16, 0.22, 0.24), bosque * 0.6);
                        c = mix(m, cielo, 0.32 - 0.12 * fk);
                    }
                }
                gl_FragColor = vec4(c, 1.0);
            }
        """
        /** Lo de cerca: una ladera nevada con abetos (un plano a 20 m, transparente arriba). */
        private val GEN_CERCA = """
            precision highp float;
            varying vec2 vUv;
            $RUIDO
            float suelo(float x) { return -2.6 + 0.05 * x + 0.6 * (fbm(vec2(x * 0.25, 1.7), vec2(10000.0)) - 0.5); }
            void main() {
                float x = mix(-2.0, 14.0, vUv.x); float y = mix(-6.0, 6.0, vUv.y);
                vec4 c = vec4(0.0);
                float sx = suelo(x);
                if (y < sx) {
                    float luz = 0.88 + 0.12 * fbm(vec2(x * 1.5, y * 3.0), vec2(10000.0));
                    c = vec4(mix(vec3(0.95, 0.96, 0.98) * luz, vec3(0.70, 0.76, 0.86), smoothstep(sx - 0.05, sx - 2.0, y) * 0.35), 1.0);
                }
                // abetos estrechos y oscuros, de borde irregular, con poca nieve
                float celda = floor(x / 1.1);
                for (int k = -1; k <= 1; k++) {
                    float ci = celda + float(k);
                    if (h12(vec2(ci, 5.3)) < 0.45) continue;
                    float xi = (ci + 0.2 + 0.6 * h12(vec2(ci, 1.1))) * 1.1;
                    float base = suelo(xi) - 0.15;
                    float altura = 2.5 + 3.0 * h12(vec2(ci, 8.8));
                    float t = (y - base) / altura;
                    if (t < 0.0 || t > 1.0) continue;
                    float ramas = vn(vec2(y * 9.0, ci * 7.0), vec2(10000.0));
                    float anchura = pow(1.0 - t, 1.15) * altura * 0.15 * (0.7 + 0.6 * ramas);
                    float dx = abs(x - xi);
                    if (dx < anchura || (dx < 0.04 && t < 0.08)) {
                        float nieve = smoothstep(0.72, 0.9, ramas) * step(0.65, h12(floor(vec2(x * 30.0, y * 30.0))));
                        vec3 verde = vec3(0.05, 0.10, 0.08) * (0.75 + 0.5 * h12(vec2(ci, 2.2))) * (0.8 + 0.4 * dx / max(anchura, 0.01));
                        c = vec4(mix(verde, vec3(0.85, 0.89, 0.95), nieve * 0.6), 1.0);
                    }
                }
                gl_FragColor = c;
            }
        """
        /** Horneado del mapa de luz: cada superficie se dibuja en su trozo del mapa con su posición y su normal. */
        private const val VS_HORNEAR = """
            attribute vec3 aPos;
            attribute vec3 aNrm;
            attribute vec2 aLm;
            varying vec3 vP;
            varying vec3 vN;
            void main() { vP = aPos; vN = aNrm; gl_Position = vec4(aLm * 2.0 - 1.0, 0.0, 1.0); }
        """
        private val FS_HORNEAR = """
            precision highp float;
            varying vec3 vP;
            varying vec3 vN;
            const float XL = ${f(XL)}; const float XR = ${f(XR)}; const float YF = ${f(YF)}; const float YC = ${f(YC)};
            const float ZIN = ${f(ZIN)}; const float ZOUT = ${f(ZOUT)}; const float ZV = ${f(ZV)};
            const float VX0 = ${f(VX0)}; const float VX1 = ${f(VX1)}; const float VY0 = ${f(VY0)}; const float VY1 = ${f(VY1)};
            const float MARCO = ${f(MARCO)}; const float PARTELUZ = ${f(PARTELUZ)}; const float TRAVESANO = ${f(TRAVESANO)};
            const vec3 S = vec3(${f(SOL.x)}, ${f(SOL.y)}, ${f(SOL.z)});
            const vec3 CIELO = vec3(0.70, 0.80, 1.00) * 4.0;     // lo que deja pasar el cristal (con el marco)
            const vec3 SOLC = vec3(1.00, 0.86, 0.68) * 5.5;
            const vec3 LAMPARA = vec3(1.00, 0.80, 0.58) * 6.0;
            const vec3 POS_LAMPARA = vec3(0.4, 1.1, 0.2);
            const vec3 REBOTE = vec3(0.23, 0.20, 0.17);
            bool enHueco(vec2 q) { return q.x > VX0 && q.x < VX1 && q.y > VY0 && q.y < VY1; }
            float dentroSuave(vec2 q, float w) {
                float d = min(min(q.x - VX0, VX1 - q.x), min(q.y - VY0, VY1 - q.y));
                return smoothstep(-w, w, d);
            }
            // 1 donde no hay madera del marco (en el plano del cristal), con borde suave de ancho w
            float sinBarras(vec2 q, float w) {
                float d = min(min(q.x - (VX0 + MARCO), (VX1 - MARCO) - q.x), min(q.y - (VY0 + MARCO), (VY1 - MARCO) - q.y));
                float v = smoothstep(-w, w, d);
                v *= smoothstep(PARTELUZ - w, PARTELUZ + w, abs(q.x - 0.5 * (VX0 + VX1)));
                float y0 = VY0 + MARCO; float h = (VY1 - MARCO) - y0;
                v *= smoothstep(TRAVESANO - w, TRAVESANO + w, abs(q.y - (y0 + h / 3.0)));
                v *= smoothstep(TRAVESANO - w, TRAVESANO + w, abs(q.y - (y0 + 2.0 * h / 3.0)));
                return v;
            }
            void main() {
                vec3 P = vP; vec3 N = normalize(vN);
                vec3 E = vec3(0.0);
                if (P.z > ZV + 0.005) {
                    E = CIELO * 1.5;                           // la parte de fuera del hueco
                } else {
                    // 1) el cielo por el cristal: 6x6 puntos del hueco, cada uno da luz hacia dentro (-z)
                    float A = (VX1 - VX0) * (VY1 - VY0) / 36.0;
                    for (int i = 0; i < 6; i++) {
                        for (int j = 0; j < 6; j++) {
                            vec3 Q = vec3(mix(VX0, VX1, (float(i) + 0.5) / 6.0), mix(VY0, VY1, (float(j) + 0.5) / 6.0), ZV);
                            vec3 w = Q - P; float d2 = dot(w, w); w *= inversesqrt(max(d2, 1e-6)); d2 = max(d2, 0.03);
                            float cr = dot(N, w); float ce = w.z;
                            if (cr <= 0.0 || ce <= 0.0) continue;
                            if (P.z < ZIN) {                           // tiene que pasar por el hueco de la pared
                                vec2 q = P.xy + w.xy * ((ZIN - P.z) / w.z);
                                if (!enHueco(q)) continue;
                            }
                            E += CIELO * cr * ce * A / d2;
                        }
                    }
                    // 2) el sol, con la sombra del hueco (dentro y fuera de la pared) y la del marco
                    float cs = dot(N, -S);
                    if (cs > 0.0) {
                        float vis = 1.0;
                        if (P.z < ZIN) { float t = (ZIN - P.z) / -S.z; vis *= dentroSuave(P.xy - S.xy * t, 0.004 + 0.006 * t); }
                        float tv = (ZV - P.z) / -S.z; vis *= sinBarras(P.xy - S.xy * tv, 0.003 + 0.006 * max(tv, 0.0));
                        float to = (ZOUT - P.z) / -S.z; vis *= dentroSuave(P.xy - S.xy * to, 0.004 + 0.006 * max(to, 0.0));
                        E += SOLC * cs * vis;
                    }
                }
                // 3) una lámpara cálida detrás de la cámara
                vec3 wl = POS_LAMPARA - P; float dl2 = dot(wl, wl); wl *= inversesqrt(dl2);
                E += LAMPARA * max(dot(N, wl), 0.0) / dl2;
                // 4) rebote de la madera, más oscuro en las esquinas
                float ao = 1.0;
                if (P.z <= ZIN + 0.001) {
                    if (abs(N.x) < 0.5) ao *= 1.0 - 0.45 * exp(-max(min(P.x - XL, XR - P.x), 0.0) / 0.22);
                    if (abs(N.y) < 0.5) ao *= 1.0 - 0.45 * exp(-max(min(P.y - YF, YC - P.y), 0.0) / 0.22);
                    if (abs(N.z) < 0.5) ao *= 1.0 - 0.45 * exp(-max(ZIN - P.z, 0.0) / 0.22);
                } else {
                    ao = 0.8;
                }
                E += REBOTE * 3.14159 * ao;
                E *= mix(1.0, ao, 0.35);
                vec3 L = E / 3.14159;
                gl_FragColor = vec4(sqrt(clamp(L / 4.0, 0.0, 1.0)), 1.0);
            }
        """
        /**
         * La sala en cada cuadro, con tono suave. Tres programas del mismo código: LUZ (material × luz horneada), sin
         * nada (lo de fuera, que ya trae su luz) y RECORTE (lo de fuera con transparencia). Solo el último lleva
         * discard: en las Mali un discard quita el descarte temprano a todo lo que dibuja su programa. En alta
         * precisión: en la Mali la media son 16 bits de verdad y las uv del mapa de luz de 2048 no cabrían.
         */
        private const val VS_SALA = """
            attribute vec3 aPos;
            attribute vec2 aUv;
            attribute vec2 aLm;
            uniform mat4 uVP;
            varying vec2 vUv;
            varying vec2 vLm;
            void main() { gl_Position = uVP * vec4(aPos, 1.0); vUv = aUv; vLm = aLm; }
        """
        private const val FS_SALA = """
            precision highp float;
            uniform sampler2D uAlb;
            uniform float uExpo;
            varying vec2 vUv;
            #ifdef LUZ
            uniform sampler2D uLm;
            uniform float uGanancia;  // la pintura blanca un poco más clara (el rebote que no se hornea)
            varying vec2 vLm;
            #else
            uniform float uEmisivo;   // la luz de lo de fuera
            #endif
            void main() {
                vec4 a = texture2D(uAlb, vUv);
                #ifdef RECORTE
                if (a.a < 0.5) discard;
                #endif
                #ifdef LUZ
                vec3 l = texture2D(uLm, vLm).rgb;
                vec3 lin = (a.rgb * a.rgb) * (l * l * 4.0) * uGanancia;
                #else
                vec3 lin = a.rgb * a.rgb * uEmisivo;
                #endif
                gl_FragColor = vec4(sqrt(1.0 - exp(-lin * uExpo)), 1.0);
            }
        """
        /**
         * La salida: rayo desde la cámara virtual; donde corta al cartel de la persona, la cámara y la máscara en ese
         * punto; si no, la sala. uv del cartel = coordenadas de la salida de la cámara de verdad (fila 0 abajo).
         */
        private const val FS_COMPONER = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uCam;
            uniform sampler2D uEscena;
            uniform sampler2D uMascara;
            uniform vec2 uTam;
            uniform vec3 uP; uniform vec3 uF; uniform vec3 uR; uniform vec3 uU;
            uniform vec2 uTan;
            uniform vec3 uCartel;     // distancia, ancho y alto del cartel
            uniform mat4 uST;
            uniform vec2 uC0; uniform vec2 uCx; uniform vec2 uCy;   // de uv de la salida a la textura de la cámara
            uniform vec4 uMas;
            uniform vec2 uCorte;
            uniform float uAfinada;
            uniform float uPersona;
            void main() {
                vec2 q = gl_FragCoord.xy / uTam;
                vec3 c = texture2D(uEscena, q).rgb;
                if (uPersona > 0.5) {
                    vec2 s = q * 2.0 - 1.0;
                    vec3 d = uF + s.x * uTan.x * uR + s.y * uTan.y * uU;
                    vec3 P = uP + d * ((uCartel.x - uP.z) / d.z);
                    vec2 uv = vec2(P.x / uCartel.y + 0.5, P.y / uCartel.z + 0.5);
                    if (uv.x >= 0.0 && uv.x <= 1.0 && uv.y >= 0.0 && uv.y <= 1.0) {
                        vec2 b = uC0 + uv.x * uCx + uv.y * uCy;
                        vec3 cam = texture2D(uCam, (uST * vec4(b, 0.0, 1.0)).xy).rgb;
                        float m;
                        if (uAfinada > 0.5) {
                            vec4 ab = texture2D(uMascara, uv);
                            m = clamp(dot(ab.rgb, cam - 0.5) + ab.a, 0.0, 1.0);
                        } else {
                            m = texture2D(uMascara, uMas.xy + vec2(uv.x, 1.0 - uv.y) * uMas.zw).r;
                        }
                        c = mix(c, cam, smoothstep(uCorte.x, uCorte.y, m));
                    }
                }
                gl_FragColor = vec4(c, 1.0);
            }
        """
    }

    // --- la cámara virtual ---
    private val txR: Float
    private val tyR: Float
    init {
        val a = ancho.toFloat() / alto
        if (a >= 1f) { txR = TAN_LARGO; tyR = TAN_LARGO / a } else { tyR = TAN_LARGO; txR = TAN_LARGO * a }
    }
    private val wb = 2f * D * txR
    private val hb = 2f * D * tyR
    /** Como poco algo de zoom: sin él la cámara no tendría hacia dónde moverse sin enseñar los bordes. */
    private val zMin = 1.15f
    private val zTope = max(zMin + 0.02f, zoomMax)
    private var lx = 0f; private var ly = 0f; private var zm = zMin
    private var vx = 0f; private var vy = 0f; private var vz = 0f
    private var gx = 0f; private var gy = 0f; private var gz = zMin
    private var ultimaPersona = 0L
    private var tAnterior = 0L
    private val tInicio = SystemClock.elapsedRealtime()
    private var cam = Cam(V(0f, 0f, 0f), V(0f, 0f, 1f), V(1f, 0f, 0f), V(0f, 1f, 0f), txR / zMin, tyR / zMin)
    private val vp = FloatArray(16)

    // --- GL ---
    private val ew = maxOf(16, (ancho * escenaPct / 100f).roundToInt())
    private val eh = maxOf(16, (alto * escenaPct / 100f).roundToInt())
    private var fboSala = 0; private var texSala = 0; private var rboProf = 0
    private val texAlb = IntArray(N_MAT)
    private var texLm = 0
    /** Un programa de la sala con sus ubicaciones (-1 si el compilador quitó algo que no usa). */
    private class ProgSala(val p: Int) {
        val vp = GLES20.glGetUniformLocation(p, "uVP"); val expo = GLES20.glGetUniformLocation(p, "uExpo")
        val emisivo = GLES20.glGetUniformLocation(p, "uEmisivo"); val ganancia = GLES20.glGetUniformLocation(p, "uGanancia")
        val aPos = GLES20.glGetAttribLocation(p, "aPos"); val aUv = GLES20.glGetAttribLocation(p, "aUv")
        val aLm = GLES20.glGetAttribLocation(p, "aLm")
        init {
            GLES20.glUseProgram(p)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "uAlb"), 0)
            GLES20.glGetUniformLocation(p, "uLm").let { if (it >= 0) GLES20.glUniform1i(it, 1) }
        }
    }
    private lateinit var pLuz: ProgSala; private lateinit var pLejos: ProgSala; private lateinit var pCerca: ProgSala
    private var pComp = 0
    private var vbo = 0
    private val primero = IntArray(N_MAT); private val cuantos = IntArray(N_MAT)
    private val plano = flotantes(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    // ubicaciones
    private var cAPos = 0; private var cTam = 0; private var cP = 0; private var cF = 0; private var cR = 0; private var cU = 0
    private var cTan = 0; private var cCartel = 0; private var cST = 0; private var cC0 = 0; private var cCx = 0; private var cCy = 0
    private var cMas = 0; private var cCorte = 0; private var cAfinada = 0; private var cPersona = 0

    // --- registro (cada 5 s) ---
    private var tramoDesde = 0L; private var tramoN = 0; private var nMascaras = 0; private var nConPersona = 0
    private var pX = Float.NaN; private var pCabeza = Float.NaN; private var pAncho = Float.NaN

    /** Genera texturas, hornea la luz y prepara la sala. En el hilo de la GPU, con el contexto ya hecho. */
    fun preparar() {
        val t0 = SystemClock.elapsedRealtimeNanos()
        val quads = sala()
        val dens = empaquetar(quads)
        // texturas de los materiales
        texAlb[MAT_MADERA] = generar(GEN_MADERA, ALB, ALB, repetir = true) { p -> GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uTipo"), 0f) }
        texAlb[MAT_SUELO] = generar(GEN_MADERA, ALB, ALB, repetir = true) { p -> GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uTipo"), 1f) }
        texAlb[MAT_PINTURA] = generar(GEN_MADERA, 256, 256, repetir = true) { p -> GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uTipo"), 2f) }
        texAlb[MAT_LEJOS] = generar(GEN_LEJOS, 2048, 1024, repetir = false)
        texAlb[MAT_CERCA] = generar(GEN_CERCA, 2048, 1024, repetir = false)
        hornear(quads)
        // la malla, agrupada por material, en un búfer de la GPU: posición, uv del material y uv del mapa de luz
        val porMat = Array(N_MAT) { ArrayList<Float>() }
        for (q in quads) vertices(q, porMat[q.mat])
        val todo = ArrayList<Float>()
        var n = 0
        for (m in 0 until N_MAT) {
            primero[m] = n; cuantos[m] = porMat[m].size / 7; n += cuantos[m]
            todo.addAll(porMat[m])
        }
        val b = flotantes(todo.toFloatArray())
        val ids = IntArray(1)
        GLES20.glGenBuffers(1, ids, 0); vbo = ids[0]
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo)
        GLES20.glBufferData(GLES20.GL_ARRAY_BUFFER, todo.size * 4, b, GLES20.GL_STATIC_DRAW)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        // el framebuffer de la sala, con profundidad
        texSala = textura(ew, eh, repetir = false)
        GLES20.glGenRenderbuffers(1, ids, 0); rboProf = ids[0]
        GLES20.glBindRenderbuffer(GLES20.GL_RENDERBUFFER, rboProf)
        GLES20.glRenderbufferStorage(GLES20.GL_RENDERBUFFER, GLES20.GL_DEPTH_COMPONENT16, ew, eh)
        GLES20.glGenFramebuffers(1, ids, 0); fboSala = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboSala)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texSala, 0)
        GLES20.glFramebufferRenderbuffer(GLES20.GL_FRAMEBUFFER, GLES20.GL_DEPTH_ATTACHMENT, GLES20.GL_RENDERBUFFER, rboProf)
        val estado = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        check(estado == GLES20.GL_FRAMEBUFFER_COMPLETE) { "framebuffer de la sala ${ew}x$eh: $estado" }
        // programas
        pLuz = ProgSala(programa(VS_SALA, "#define LUZ\n$FS_SALA"))
        pLejos = ProgSala(programa(VS_SALA, FS_SALA))
        pCerca = ProgSala(programa(VS_SALA, "#define RECORTE\n$FS_SALA"))
        pComp = programa(VS_PLANO, FS_COMPONER)
        cAPos = GLES20.glGetAttribLocation(pComp, "aPos")
        cTam = GLES20.glGetUniformLocation(pComp, "uTam"); cP = GLES20.glGetUniformLocation(pComp, "uP")
        cF = GLES20.glGetUniformLocation(pComp, "uF"); cR = GLES20.glGetUniformLocation(pComp, "uR")
        cU = GLES20.glGetUniformLocation(pComp, "uU"); cTan = GLES20.glGetUniformLocation(pComp, "uTan")
        cCartel = GLES20.glGetUniformLocation(pComp, "uCartel"); cST = GLES20.glGetUniformLocation(pComp, "uST")
        cC0 = GLES20.glGetUniformLocation(pComp, "uC0"); cCx = GLES20.glGetUniformLocation(pComp, "uCx")
        cCy = GLES20.glGetUniformLocation(pComp, "uCy"); cMas = GLES20.glGetUniformLocation(pComp, "uMas")
        cCorte = GLES20.glGetUniformLocation(pComp, "uCorte"); cAfinada = GLES20.glGetUniformLocation(pComp, "uAfinada")
        cPersona = GLES20.glGetUniformLocation(pComp, "uPersona")
        GLES20.glUseProgram(pComp)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pComp, "uCam"), 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pComp, "uEscena"), 1)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(pComp, "uMascara"), 2)
        GLES20.glFinish()
        Log.i(TAG, "sala lista en %.0f ms: %d rectángulos, %d vértices, mapa de luz %dx%d a %.0f px/m, sala %dx%d, cámara «%s» (zoom %.2f-%.2f)%s".format(
            (SystemClock.elapsedRealtimeNanos() - t0) / 1e6, quads.size, n, LM, LM, dens, ew, eh, camara, zMin, zTope,
            if (soloSala) ", SOLO LA SALA" else ""))
    }

    /** La geometría: paredes, suelo, techo, el hueco de la ventana con su grosor, el marco blanco y lo de fuera. */
    private fun sala(): List<Quad> {
        val q = ArrayList<Quad>()
        fun rect(o: V, eu: V, ev: V, n: V, mat: Int, tesela: Float = if (mat == MAT_PINTURA) 1f else 2f) {
            q.add(Quad(o, eu, ev, n, mat, tesela))
        }
        val ex = V(1f, 0f, 0f); val ey = V(0f, 1f, 0f); val ez = V(0f, 0f, 1f)
        val mx = V(-1f, 0f, 0f); val my = V(0f, -1f, 0f); val mz = V(0f, 0f, -1f)
        // pared del fondo, con el hueco (4 trozos), mirando a la cámara
        rect(V(XL, YF, ZIN), ex * (VX0 - XL), ey * (YC - YF), mz, MAT_MADERA)
        rect(V(VX1, YF, ZIN), ex * (XR - VX1), ey * (YC - YF), mz, MAT_MADERA)
        rect(V(VX0, YF, ZIN), ex * (VX1 - VX0), ey * (VY0 - YF), mz, MAT_MADERA)
        rect(V(VX0, VY1, ZIN), ex * (VX1 - VX0), ey * (YC - VY1), mz, MAT_MADERA)
        // paredes de los lados (tablas a lo largo), suelo (tarima hacia el fondo) y techo
        rect(V(XL, YF, ZF), ez * (ZIN - ZF), ey * (YC - YF), ex, MAT_MADERA)
        rect(V(XR, YF, ZF), ez * (ZIN - ZF), ey * (YC - YF), mx, MAT_MADERA)
        rect(V(XL, YF, ZF), ez * (ZIN - ZF), ex * (XR - XL), ey, MAT_SUELO)
        rect(V(XL, YC, ZF), ex * (XR - XL), ez * (ZIN - ZF), my, MAT_MADERA)
        // el grosor de la pared en el hueco (jambas y dintel, de madera); abajo va el alféizar
        rect(V(VX0, VY0, ZIN), ez * (ZOUT - ZIN), ey * (VY1 - VY0), ex, MAT_MADERA)
        rect(V(VX1, VY0, ZIN), ez * (ZOUT - ZIN), ey * (VY1 - VY0), mx, MAT_MADERA)
        rect(V(VX0, VY1, ZIN), ex * (VX1 - VX0), ez * (ZOUT - ZIN), my, MAT_MADERA)
        // alféizar blanco: sale 6 cm hacia dentro y 12 cm por cada lado
        val zs = ZIN - 0.06f; val ys = VY0 - 0.04f; val xs0 = VX0 - 0.12f; val xs1 = VX1 + 0.12f
        rect(V(VX0, VY0, zs), ex * (VX1 - VX0), ez * (ZOUT - zs), ey, MAT_PINTURA)
        rect(V(xs0, VY0, zs), ex * (VX0 - xs0), ez * (ZIN - zs), ey, MAT_PINTURA)
        rect(V(VX1, VY0, zs), ex * (xs1 - VX1), ez * (ZIN - zs), ey, MAT_PINTURA)
        rect(V(xs0, ys, zs), ex * (xs1 - xs0), ey * (VY0 - ys), mz, MAT_PINTURA)
        rect(V(xs0, ys, zs), ez * (ZIN - zs), ey * (VY0 - ys), mx, MAT_PINTURA)
        rect(V(xs1, ys, zs), ez * (ZIN - zs), ey * (VY0 - ys), ex, MAT_PINTURA)
        rect(V(xs0, ys, zs), ex * (xs1 - xs0), ez * (ZIN - zs), my, MAT_PINTURA)
        // tapajuntas blancos alrededor del hueco, 9 cm de ancho y 2 cm de grueso
        val zc = ZIN - 0.02f; val c = 0.09f
        caja(q, VX0 - c, VX0, VY0, VY1, zc, ZIN, "FID")
        caja(q, VX1, VX1 + c, VY0, VY1, zc, ZIN, "FID")
        caja(q, VX0 - c, VX1 + c, VY1, VY1 + c, zc, ZIN, "FBSID")
        // el marco de la ventana (dos hojas con tres cristales cada una), metido en el hueco; sin las caras que tocan
        caja(q, VX0, VX0 + MARCO, VY0, VY1, ZM0, ZM1, "FD")
        caja(q, VX1 - MARCO, VX1, VY0, VY1, ZM0, ZM1, "FI")
        caja(q, VX0 + MARCO, VX1 - MARCO, VY0, VY0 + MARCO, ZM0, ZM1, "FS")
        caja(q, VX0 + MARCO, VX1 - MARCO, VY1 - MARCO, VY1, ZM0, ZM1, "FB")
        val cx = 0.5f * (VX0 + VX1)
        caja(q, cx - PARTELUZ, cx + PARTELUZ, VY0 + MARCO, VY1 - MARCO, ZM0, ZM1, "FID")
        val y0 = VY0 + MARCO; val h = (VY1 - MARCO) - y0
        for (k in 1..2) {
            val yk = y0 + h * k / 3f
            caja(q, VX0 + MARCO, cx - PARTELUZ, yk - TRAVESANO, yk + TRAVESANO, ZM0 + 0.02f, ZM1 - 0.01f, "FBS")
            caja(q, cx + PARTELUZ, VX1 - MARCO, yk - TRAVESANO, yk + TRAVESANO, ZM0 + 0.02f, ZM1 - 0.01f, "FBS")
        }
        // lo de fuera: montañas a 60 m y la ladera con abetos a 20 m
        q.add(Quad(V(-15f, -20f, 60f), ex * 65f, ey * 50f, mz, MAT_LEJOS, 1f))
        q.add(Quad(V(-2f, -6f, 20f), ex * 16f, ey * 12f, mz, MAT_CERCA, 1f))
        return q
    }

    /** Una caja de pintura blanca con las caras pedidas: F delante (-z), I izquierda, D derecha, B abajo, S arriba. */
    private fun caja(q: MutableList<Quad>, x0: Float, x1: Float, y0: Float, y1: Float, z0: Float, z1: Float, caras: String) {
        val ex = V(1f, 0f, 0f); val ey = V(0f, 1f, 0f); val ez = V(0f, 0f, 1f)
        val m = MAT_PINTURA
        if ('F' in caras) q.add(Quad(V(x0, y0, z0), ex * (x1 - x0), ey * (y1 - y0), V(0f, 0f, -1f), m, 1f))
        if ('I' in caras) q.add(Quad(V(x0, y0, z0), ez * (z1 - z0), ey * (y1 - y0), V(-1f, 0f, 0f), m, 1f))
        if ('D' in caras) q.add(Quad(V(x1, y0, z0), ez * (z1 - z0), ey * (y1 - y0), V(1f, 0f, 0f), m, 1f))
        if ('B' in caras) q.add(Quad(V(x0, y0, z0), ex * (x1 - x0), ez * (z1 - z0), V(0f, -1f, 0f), m, 1f))
        if ('S' in caras) q.add(Quad(V(x0, y1, z0), ex * (x1 - x0), ez * (z1 - z0), V(0f, 1f, 0f), m, 1f))
    }

    /** Reparte el mapa de luz en estantes (de más alto a más bajo); si no cabe, baja la densidad. Devuelve px/m. */
    private fun empaquetar(quads: List<Quad>): Float {
        val conLuz = quads.filter { it.mat != MAT_LEJOS && it.mat != MAT_CERCA }.sortedByDescending { it.ev.largo() + it.eu.largo() * 1e-3f }
        var dens = PXM
        while (true) {
            for (q in conLuz) { q.lw = maxOf(2, ceil(q.eu.largo() * dens).toInt()); q.lh = maxOf(2, ceil(q.ev.largo() * dens).toInt()) }
            var x = 0; var y = 0; var alturaEstante = 0; var cabe = true
            for (q in conLuz.sortedByDescending { it.lh }) {
                val w = q.lw + 2 * PAD; val h = q.lh + 2 * PAD
                if (w > LM) { cabe = false; break }
                if (x + w > LM) { x = 0; y += alturaEstante; alturaEstante = 0 }
                if (y + h > LM) { cabe = false; break }
                q.lx = x; q.ly = y; x += w; alturaEstante = max(alturaEstante, h)
            }
            if (cabe) return dens
            dens *= 0.85f
        }
    }

    /** Los 6 vértices (2 triángulos) de un rectángulo para dibujarlo: posición, uv del material y uv del mapa de luz. */
    private fun vertices(q: Quad, out: MutableList<Float>) {
        val au = q.eu.unit(); val av = q.ev.unit()
        val externo = q.mat == MAT_LEJOS || q.mat == MAT_CERCA
        for ((s, t) in listOf(0f to 0f, 1f to 0f, 1f to 1f, 0f to 0f, 1f to 1f, 0f to 1f)) {
            val p = q.o + q.eu * s + q.ev * t
            out.add(p.x); out.add(p.y); out.add(p.z)
            if (externo) { out.add(s); out.add(t); out.add(0f); out.add(0f) }
            else {
                out.add((p dot au) / q.tesela); out.add((p dot av) / q.tesela)
                out.add((q.lx + PAD + s * q.lw) / LM); out.add((q.ly + PAD + t * q.lh) / LM)
            }
        }
    }

    /** Calcula la luz de cada superficie en su trozo del mapa (con el margen relleno, para que no se vean costuras). */
    private fun hornear(quads: List<Quad>) {
        val datos = ArrayList<Float>()
        for (q in quads) {
            if (q.mat == MAT_LEJOS || q.mat == MAT_CERCA) continue
            // el rectángulo agrandado hasta cubrir el margen: posición extrapolada a lo largo de sus lados
            val s0 = -PAD.toFloat() / q.lw; val s1 = 1f + PAD.toFloat() / q.lw
            val t0 = -PAD.toFloat() / q.lh; val t1 = 1f + PAD.toFloat() / q.lh
            for ((s, t) in listOf(s0 to t0, s1 to t0, s1 to t1, s0 to t0, s1 to t1, s0 to t1)) {
                val p = q.o + q.eu * s + q.ev * t
                datos.add(p.x); datos.add(p.y); datos.add(p.z)
                datos.add(q.n.x); datos.add(q.n.y); datos.add(q.n.z)
                datos.add((q.lx + PAD + s * q.lw) / LM); datos.add((q.ly + PAD + t * q.lh) / LM)
            }
        }
        texLm = textura(LM, LM, repetir = false)
        val ids = IntArray(1)
        GLES20.glGenFramebuffers(1, ids, 0)
        val fbo = ids[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, texLm, 0)
        check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) { "framebuffer del mapa de luz" }
        GLES20.glViewport(0, 0, LM, LM)
        GLES20.glClearColor(0.3f, 0.3f, 0.3f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val p = programa(VS_HORNEAR, FS_HORNEAR)
        GLES20.glUseProgram(p)
        val b = flotantes(datos.toFloatArray())
        val aPos = GLES20.glGetAttribLocation(p, "aPos"); val aNrm = GLES20.glGetAttribLocation(p, "aNrm")
        val aLm = GLES20.glGetAttribLocation(p, "aLm")
        b.position(0); GLES20.glVertexAttribPointer(aPos, 3, GLES20.GL_FLOAT, false, 32, b)
        b.position(3); GLES20.glVertexAttribPointer(aNrm, 3, GLES20.GL_FLOAT, false, 32, b)
        b.position(6); GLES20.glVertexAttribPointer(aLm, 2, GLES20.GL_FLOAT, false, 32, b)
        GLES20.glEnableVertexAttribArray(aPos); GLES20.glEnableVertexAttribArray(aNrm); GLES20.glEnableVertexAttribArray(aLm)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLES, 0, datos.size / 8)
        GLES20.glDisableVertexAttribArray(aPos); GLES20.glDisableVertexAttribArray(aNrm); GLES20.glDisableVertexAttribArray(aLm)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glDeleteFramebuffers(1, ids, 0)
        GLES20.glDeleteProgram(p)
    }

    /** Una textura RGBA de [w]x[h] pintada con el sombreador [fs] (una sola vez), con mipmaps. */
    private fun generar(fs: String, w: Int, h: Int, repetir: Boolean, uniformes: (Int) -> Unit = {}): Int {
        val t = textura(w, h, repetir = false)
        val ids = IntArray(1)
        GLES20.glGenFramebuffers(1, ids, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, ids[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t, 0)
        check(GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER) == GLES20.GL_FRAMEBUFFER_COMPLETE) { "framebuffer de textura ${w}x$h" }
        GLES20.glViewport(0, 0, w, h)
        val p = programa(VS_PLANO, fs)
        GLES20.glUseProgram(p)
        uniformes(p)
        val a = GLES20.glGetAttribLocation(p, "aPos")
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, plano)
        GLES20.glEnableVertexAttribArray(a)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(a)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        GLES20.glDeleteFramebuffers(1, ids, 0)
        GLES20.glDeleteProgram(p)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
        GLES20.glGenerateMipmap(GLES20.GL_TEXTURE_2D)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR_MIPMAP_LINEAR)
        val modo = if (repetir) GLES20.GL_REPEAT else GLES20.GL_CLAMP_TO_EDGE
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, modo)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, modo)
        return t
    }

    private fun textura(w: Int, h: Int, repetir: Boolean): Int {
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        val modo = if (repetir) GLES20.GL_REPEAT else GLES20.GL_CLAMP_TO_EDGE
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, modo)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, modo)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        return t[0]
    }

    // ------------------------------------------------------------------------------------------------------------
    // Seguimiento

    /**
     * Una máscara nueva (256x144, 0-255, la salida dentro de [mx],[my] [mw]x[mh]): dónde está la persona, dónde tiene
     * la cabeza y lo ancha que sale. Solo números; en el hilo de la GPU (el mismo que dibuja).
     */
    fun mascara(b: ByteBuffer, mx: Int, my: Int, mw: Int, mh: Int) {
        nMascaras++
        val w = Segmentador.ANCHO
        val porColumna = IntArray(w)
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
        if (n < 0.02f * mw * mh || cabeza < 0) return       // nadie: se queda donde está (y a los 1,5 s, al centro)
        var x0 = -1; var x1 = -1
        for (x in mx until mx + mw) if (porColumna[x] >= 3) { if (x0 < 0) x0 = x; x1 = x }
        if (x0 < 0) return
        nConPersona++
        ultimaPersona = SystemClock.elapsedRealtime()
        val ux = (sumaX.toFloat() / n - mx) / mw                  // 0-1, de izquierda a derecha
        val alturaCabeza = 1f - (cabeza - my).toFloat() / mh     // 0-1, de abajo a arriba
        val anchoP = (x1 - x0 + 1).toFloat() / mw
        pX = ux; pCabeza = alturaCabeza; pAncho = anchoP
        if (camara != "sigue") return
        // que ocupe algo más de la mitad del ancho (encuadre de cabeza y hombros), con la cabeza un poco por debajo
        // del borde de arriba
        val zt = (ENCUADRE / max(anchoP, 0.05f)).coerceIn(zMin, zTope)
        val hh = D * tyR / zt
        val xt = (ux - 0.5f) * wb
        val yt = (alturaCabeza - 0.5f) * hb - 0.76f * hh
        // zona muerta: los movimientos pequeños (y el ruido de la máscara) no mueven la cámara
        val vista = D * txR / zm
        if (abs(xt - gx) > 0.06f * vista || abs(yt - gy) > 0.06f * vista || abs(zt - gz) > 0.05f) { gx = xt; gy = yt; gz = zt }
    }

    private fun camaraEn(lx: Float, ly: Float, z: Float): Cam {
        val p = V(0.3f * lx, 0.2f * ly, 0f)                     // se desplaza un poco hacia donde mira (da relieve)
        val f = (V(lx, ly, D) - p).unit()
        val r = V(f.z, 0f, -f.x).unit()
        return Cam(p, f, r, f cruz r, txR / z, tyR / z)
    }

    /** ¿Lo que ve [c] a la distancia de la persona cae entero dentro de lo que ve la cámara de verdad? */
    private fun dentro(c: Cam): Boolean {
        for (sx in intArrayOf(-1, 1)) for (sy in intArrayOf(-1, 1)) {
            val d = c.f + c.r * (sx * c.tx) + c.u * (sy * c.ty)
            if (d.z <= 1e-3f) return false
            val t = (D - c.p.z) / d.z
            if (abs(c.p.x + t * d.x) > wb / 2 || abs(c.p.y + t * d.y) > hb / 2) return false
        }
        return true
    }

    /**
     * El punto (x, y), acercado al centro lo justo para que se vea la imagen entera con ese zoom. Cada eje por su
     * lado: si se pasa por arriba, no se recorta también el movimiento a los lados.
     */
    private fun ajustar(x: Float, y: Float, z: Float): Pair<Float, Float> {
        var ax = x
        for (i in 0 until 30) { if (dentro(camaraEn(ax, 0f, z))) break; ax = if (i == 29) 0f else ax * 0.85f }
        var ay = y
        for (i in 0 until 30) { if (dentro(camaraEn(ax, ay, z))) break; ay = if (i == 29) 0f else ay * 0.85f }
        if (!dentro(camaraEn(ax, ay, z))) {
            var k = 1f
            repeat(30) { k *= 0.85f; if (dentro(camaraEn(ax * k, ay * k, z))) return (ax * k) to (ay * k) }
            return 0f to 0f
        }
        return ax to ay
    }

    private fun mover(ahora: Long) {
        val dt = if (tAnterior == 0L) 0f else ((ahora - tAnterior) / 1000f).coerceIn(0f, 0.1f)
        tAnterior = ahora
        when (camara) {
            "fija" -> { gx = 0f; gy = 0f; gz = zMin }
            "barrido" -> {
                val t = (ahora - tInicio) / 1000f
                val dos = 2f * PI.toFloat()
                zm = zMin + (zTope - zMin) * (0.5f + 0.5f * sin(dos * t / 7f))
                val (ax, ay) = ajustar((wb / 2f) * sin(dos * t / 5f), (hb / 2f) * sin(dos * t / 3.7f), zm)
                lx = ax; ly = ay
                cam = camaraEn(lx, ly, zm)
                return
            }
            else -> if (ultimaPersona == 0L || ahora - ultimaPersona > 1500) { gx = 0f; gy = 0f; gz = zMin }
        }
        val (ax, ay) = ajustar(gx, gy, gz)
        // muelles con amortiguamiento crítico (llegan sin pasarse ni rebotar)
        val w = 3.5f; val wz = 2.0f   // llega en ~1 s (comprobado con máscaras sintéticas: con 2,5 tardaba ~2 s)
        vx += (w * w * (ax - lx) - 2f * w * vx) * dt; lx += vx * dt
        vy += (w * w * (ay - ly) - 2f * w * vy) * dt; ly += vy * dt
        vz += (wz * wz * (gz - zm) - 2f * wz * vz) * dt; zm = (zm + vz * dt).coerceIn(zMin, zTope)
        val (bx, by) = ajustar(lx, ly, zm)
        if (bx != lx || by != ly) { lx = bx; ly = by; vx = 0f; vy = 0f }
        cam = camaraEn(lx, ly, zm)
    }

    // ------------------------------------------------------------------------------------------------------------
    // Dibujo

    /** Mueve la cámara virtual y dibuja la sala en su framebuffer (con profundidad). */
    fun dibujarSala() {
        val ahora = SystemClock.elapsedRealtime()
        mover(ahora)
        val c = cam
        val cerca = 0.1f; val lejos = 100f
        val a = (lejos + cerca) / (lejos - cerca); val bb = -2f * lejos * cerca / (lejos - cerca)
        vp[0] = c.r.x / c.tx; vp[4] = c.r.y / c.tx; vp[8] = c.r.z / c.tx; vp[12] = -(c.r dot c.p) / c.tx
        vp[1] = c.u.x / c.ty; vp[5] = c.u.y / c.ty; vp[9] = c.u.z / c.ty; vp[13] = -(c.u dot c.p) / c.ty
        vp[2] = a * c.f.x; vp[6] = a * c.f.y; vp[10] = a * c.f.z; vp[14] = -a * (c.f dot c.p) + bb
        vp[3] = c.f.x; vp[7] = c.f.y; vp[11] = c.f.z; vp[15] = -(c.f dot c.p)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fboSala)
        GLES20.glViewport(0, 0, ew, eh)
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
        GLES20.glEnable(GLES20.GL_DEPTH_TEST)
        GLES20.glDepthFunc(GLES20.GL_LESS)
        GLES20.glDepthMask(true)
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, vbo)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texLm)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        // de cerca a lejos: lo de fuera, que queda casi todo tapado por las paredes, se descarta antes de pintarlo
        var actual: ProgSala? = null
        for (m in intArrayOf(MAT_MADERA, MAT_SUELO, MAT_PINTURA, MAT_CERCA, MAT_LEJOS)) {
            if (cuantos[m] == 0) continue
            val pr = when (m) { MAT_CERCA -> pCerca; MAT_LEJOS -> pLejos; else -> pLuz }
            if (pr !== actual) { actual?.let { soltarAtributos(it) }; usar(pr); actual = pr }
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texAlb[m])
            if (pr.emisivo >= 0) GLES20.glUniform1f(pr.emisivo, if (m == MAT_LEJOS) 1.5f else 1.4f)
            if (pr.ganancia >= 0) GLES20.glUniform1f(pr.ganancia, if (m == MAT_PINTURA) 1.4f else 1f)
            GLES20.glDrawArrays(GLES20.GL_TRIANGLES, primero[m], cuantos[m])
        }
        actual?.let { soltarAtributos(it) }
        GLES20.glBindBuffer(GLES20.GL_ARRAY_BUFFER, 0)
        GLES20.glDisable(GLES20.GL_DEPTH_TEST)
        registrar(ahora)
    }

    /** Pone [pr] con la matriz de este cuadro y la malla (con el búfer de la sala ya enlazado). */
    private fun usar(pr: ProgSala) {
        GLES20.glUseProgram(pr.p)
        GLES20.glUniformMatrix4fv(pr.vp, 1, false, vp, 0)
        GLES20.glUniform1f(pr.expo, 1.7f)
        if (pr.aPos >= 0) { GLES20.glVertexAttribPointer(pr.aPos, 3, GLES20.GL_FLOAT, false, 28, 0); GLES20.glEnableVertexAttribArray(pr.aPos) }
        if (pr.aUv >= 0) { GLES20.glVertexAttribPointer(pr.aUv, 2, GLES20.GL_FLOAT, false, 28, 12); GLES20.glEnableVertexAttribArray(pr.aUv) }
        if (pr.aLm >= 0) { GLES20.glVertexAttribPointer(pr.aLm, 2, GLES20.GL_FLOAT, false, 28, 20); GLES20.glEnableVertexAttribArray(pr.aLm) }
    }

    private fun soltarAtributos(pr: ProgSala) {
        for (a in intArrayOf(pr.aPos, pr.aUv, pr.aLm)) if (a >= 0) GLES20.glDisableVertexAttribArray(a)
    }

    /**
     * La salida (en lo que esté enlazado, a [ancho]x[alto]): la sala y, encima, la persona vista desde la cámara
     * virtual. [esq]: las coordenadas de textura de las 4 esquinas de la salida de la cámara de verdad (abajo-izq.,
     * abajo-der., arriba-izq., arriba-der.), antes de la matriz [st]. [mas]: dónde cae la salida en la máscara.
     */
    fun componer(texCam: Int, texMascara: Int, afinada: Boolean, st: FloatArray, esq: FloatBuffer, mas: FloatArray,
                 bajo: Float, alto: Float) {
        val c = cam
        GLES20.glUseProgram(pComp)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, texCam)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texSala)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texMascara)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform2f(cTam, ancho.toFloat(), this.alto.toFloat())
        GLES20.glUniform3f(cP, c.p.x, c.p.y, c.p.z)
        GLES20.glUniform3f(cF, c.f.x, c.f.y, c.f.z)
        GLES20.glUniform3f(cR, c.r.x, c.r.y, c.r.z)
        GLES20.glUniform3f(cU, c.u.x, c.u.y, c.u.z)
        GLES20.glUniform2f(cTan, c.tx, c.ty)
        GLES20.glUniform3f(cCartel, D, wb, hb)
        GLES20.glUniformMatrix4fv(cST, 1, false, st, 0)
        val x0 = esq.get(0); val y0 = esq.get(1)
        GLES20.glUniform2f(cC0, x0, y0)
        GLES20.glUniform2f(cCx, esq.get(2) - x0, esq.get(3) - y0)
        GLES20.glUniform2f(cCy, esq.get(4) - x0, esq.get(5) - y0)
        GLES20.glUniform4f(cMas, mas[0], mas[1], mas[2], mas[3])
        GLES20.glUniform2f(cCorte, bajo, alto)
        GLES20.glUniform1f(cAfinada, if (afinada) 1f else 0f)
        GLES20.glUniform1f(cPersona, if (soloSala) 0f else 1f)
        GLES20.glVertexAttribPointer(cAPos, 2, GLES20.GL_FLOAT, false, 0, plano)
        GLES20.glEnableVertexAttribArray(cAPos)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(cAPos)
    }

    private fun registrar(ahora: Long) {
        if (tramoDesde == 0L) tramoDesde = ahora
        tramoN++
        if (ahora - tramoDesde < 5000) return
        Log.i(TAG, ("sala: %.1f cuadros/s; persona %s; cámara mira a (%.2f, %.2f) m con zoom %.2f; %d máscaras, %d con persona").format(
            tramoN * 1000f / (ahora - tramoDesde),
            if (pX.isNaN()) "sin ver" else "en x %.2f, cabeza a %.2f, ancho %.2f".format(pX, pCabeza, pAncho),
            lx, ly, zm, nMascaras, nConPersona))
        tramoDesde = ahora; tramoN = 0; nMascaras = 0; nConPersona = 0
    }

    private fun programa(vs: String, fs: String): Int {
        fun sombreador(tipo: Int, src: String): Int {
            val s = GLES20.glCreateShader(tipo)
            GLES20.glShaderSource(s, src); GLES20.glCompileShader(s)
            val ok = IntArray(1); GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
            check(ok[0] != 0) { "sombreador: ${GLES20.glGetShaderInfoLog(s)}" }
            return s
        }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, sombreador(GLES20.GL_VERTEX_SHADER, vs))
        GLES20.glAttachShader(p, sombreador(GLES20.GL_FRAGMENT_SHADER, fs))
        GLES20.glLinkProgram(p)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        check(ok[0] != 0) { "programa: ${GLES20.glGetProgramInfoLog(p)}" }
        return p
    }

    private fun flotantes(v: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }
}
