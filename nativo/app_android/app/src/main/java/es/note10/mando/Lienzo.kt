package es.note10.mando

import android.graphics.SurfaceTexture
import android.opengl.EGL14
import android.opengl.EGLConfig
import android.opengl.EGLContext
import android.opengl.EGLDisplay
import android.opengl.EGLExt
import android.opengl.EGLSurface
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLES30
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.util.Log
import android.util.Size
import android.view.Surface
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt

/**
 * La GPU del móvil prepara la imagen de la webcam (8-12-2026, a petición del usuario: «que todo el cómputo lo haga el
 * móvil», el portátil solo decodifica y copia). La cámara escribe en una textura y aquí se dibuja en la superficie
 * del codificador ya girada, en espejo si toca, recortada al formato de la imagen pedida y escalada a su tamaño
 * exacto.
 *
 * Geometría: la textura de la cámara (con su matriz de SurfaceTexture) sale «derecha para el móvil en vertical» (lo
 * que se ve en la vista previa: la imagen del sensor girada según el montaje del sensor y, en la delantera, en
 * espejo). Sobre eso se gira [giro] grados en el sentido del reloj, se recorta lo que sobre (como «center crop») y
 * se escala a ancho x alto. Todo con la GPU; el procesador del móvil solo calcula 4 esquinas por cuadro.
 *
 * Fondo (0.9.4): con [fondo] «desenfocar», antes del dibujo final se hacen unas pasadas pequeñas, todas en la GPU:
 * la imagen ya girada y recortada se reduce (lado corto 270), de ahí sale la imagen de 256x144 que se lee para el
 * recorte de la persona ([Segmentador], en su hilo) y una más pequeña (lado corto 90) que se desenfoca. El dibujo
 * final mezcla la cámara y el fondo desenfocado con la última máscara. Hasta que llega la primera máscara (o si el
 * recorte no arranca) la máscara vale 0: sale todo desenfocado, nunca la habitación sin querer. Sin fondo no se hace
 * nada de esto (el camino es el de la 0.9.3).
 */
class Lienzo(private val salida: Surface, val ancho: Int, val alto: Int, private val frontal: Boolean,
             /**
              * «ninguno», «desenfocar», «plano» (un color liso detrás: deja ver los fallos del borde, que con una
              * imagen o el 3D se verían igual), «mascara» (prueba: la máscara en gris en vez de la imagen) o
              * «habitacion» (0.9.7: la sala 3D con la cámara virtual que sigue a la persona, en [Habitacion]).
              */
             private val fondo: String = "ninguno",
             /** El recorte de la persona; solo con un fondo o un efecto que lo necesite. */
             private val seg: Segmentador? = null,
             private val ajustes: AjustesFondo = AjustesFondo(),
             private val efectos: Efectos = Efectos()) {

    /**
     * Efectos de estudio (9-12-2026). Ninguno toca la imagen si no hay persona: sin máscara no hay zoom (imagen
     * entera) ni luz. [encuadre]: la imagen sigue a la persona con zoom suave ([Encuadre]). [luz]: luz de relleno
     * en la cara, 0-1. [ruido]: menos ruido entre cuadros (cada punto se mezcla con el del cuadro anterior si casi no
     * ha cambiado). [prueba]: una persona de mentira (cabeza y hombros que se mueven y cambian de tamaño) en vez del
     * recorte de MediaPipe y un punto de luz en la imagen, para probar el encuadre, la luz y el desenfoque «réflex»
     * sin nadie delante.
     */
    data class Efectos(val encuadre: Boolean = false, val luz: Float = 0f, val ruido: Boolean = false,
                       val prueba: Boolean = false)

    /**
     * Lo que se puede afinar sin reinstalar (llega en la línea de opciones). [bajo]-[alto]: la transición de la
     * máscara (por debajo, fondo; por encima, persona). [afinar]: el filtro guiado (0.9.6), que rehace el borde con
     * los colores de la imagen y lo aplica a la resolución de la salida; [radio] (en píxeles de la imagen del
     * filtro, lado corto 135, par: 4 son ~32 píxeles en 1080p) y [eps] (cuánto se fía de los colores: más pequeño,
     * borde más pegado al color) lo ajustan.
     * [recortesPorS]: tope de recortes por segundo. [medir]: tiempos de cada pasada en la GPU (con glFinish, que
     * frena un poco: solo para medir).
     */
    data class AjustesFondo(val bajo: Float = 0.3f, val alto: Float = 0.7f, val afinar: Boolean = true,
                            val recortesPorS: Int = 20, val radio: Int = 4, val eps: Float = 1e-3f,
                            val medir: Boolean = false,
                            /** Solo con «habitacion»: ver [Habitacion]. */
                            val camara: String = "sigue", val escena: Int = 100, val zoomMax: Float = 1.5f,
                            val soloSala: Boolean = false)
    companion object {
        private const val TAG = "Lienzo"
        private const val EGL_RECORDABLE_ANDROID = 0x3142
        private const val VERTICES = """
            attribute vec4 aPos;
            attribute vec4 aTex;
            uniform mat4 uST;
            varying vec2 vTex;
            void main() { gl_Position = aPos; vTex = (uST * aTex).xy; }
        """
        private const val FRAGMENTOS = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            uniform samplerExternalOES uCam;
            uniform sampler2D uDesen;     // el fondo desenfocado (pequeño; fila 0 abajo, como la salida)
            uniform sampler2D uMascara;   // la persona, 0-1 (256x144; fila 0 arriba)
            uniform sampler2D uPrev;      // la salida del cuadro anterior (menos ruido)
            uniform float uPatron;
            uniform float uFondo;         // 0 nada, 1 desenfocar, 2 la máscara en gris (prueba), 3 color liso, 4 réflex
            uniform float uMasc;          // 1: hay máscara (por el fondo o por un efecto)
            uniform float uAncho;
            uniform float uAlto;
            uniform vec4 uMas;            // dónde cae la salida dentro de la máscara: origen (xy) y tamaño (zw)
            uniform vec2 uCorte;          // transición de la máscara (smoothstep)
            uniform float uAfinada;       // 1: uMascara son los coeficientes del filtro guiado (a.rgb, b), en el sentido de la salida
            uniform vec4 uRec;            // el encuadre: lo que se enseña dentro de la imagen entera (y hacia arriba), origen y tamaño
            uniform vec3 uCara;           // la cara en la imagen entera (y hacia arriba) y su radio en altos
            uniform float uLuz;           // luz de relleno, 0-1
            uniform float uAspecto;       // ancho / alto
            uniform float uRuido;         // 1: mezclar con el cuadro anterior donde casi no cambia
            uniform float uPrueba;        // 1: un punto de luz en la imagen (para probar el réflex)
            varying vec2 vTex;
            void main() {
                if (uPatron > 0.5) {
                    // prueba del rango de color: mitad izquierda negra y derecha blanca
                    gl_FragColor = vec4(vec3(step(0.5, gl_FragCoord.x / uAncho)), 1.0);
                } else {
                    vec3 c = texture2D(uCam, vTex).rgb;
                    if (uPrueba > 0.5) c = mix(c, vec3(1.0), smoothstep(0.014, 0.010, length(vTex - vec2(0.18, 0.22))));
                    // p: este punto en la salida; q: el mismo en la imagen entera (sin encuadre, q = p)
                    vec2 p = gl_FragCoord.xy / vec2(uAncho, uAlto);
                    vec2 q = uRec.xy + p * uRec.zw;
                    if (uMasc > 0.5) {
                        float m;
                        if (uAfinada > 0.5) {
                            // filtro guiado: la máscara es una función lineal del color de ESTE píxel, a la resolución de la salida
                            vec4 ab = texture2D(uMascara, q);
                            m = clamp(dot(ab.rgb, c - 0.5) + ab.a, 0.0, 1.0);
                        } else {
                            vec2 s = vec2(q.x, 1.0 - q.y);
                            m = texture2D(uMascara, uMas.xy + s * uMas.zw).r;
                        }
                        float ms = smoothstep(uCorte.x, uCorte.y, m);
                        if (uLuz > 0.0) {
                            // luz de relleno: solo en la persona, más fuerte en la cara y apagándose hacia fuera; sube
                            // los medios tonos y las sombras sin quemar las luces (el blanco se queda en blanco)
                            vec2 d = (q - uCara.xy) * vec2(uAspecto, 1.0);
                            float l = uLuz * ms * exp(-dot(d, d) / (2.0 * uCara.z * uCara.z));
                            c = 1.0 - pow(max(1.0 - c, vec3(0.0)), vec3(1.0 + 0.8 * l));
                        }
                        if (uFondo > 3.5) {
                            vec4 r = texture2D(uDesen, q);   // réflex: premultiplicado (la persona no se mezcla en el fondo)
                            c = mix(r.rgb / max(r.a, 0.004), c, ms);
                        } else if (uFondo > 2.5) {
                            c = mix(vec3(0.0, 0.69, 0.25), c, ms);
                        } else if (uFondo > 1.5) {
                            c = vec3(m);
                        } else if (uFondo > 0.5) {
                            vec3 d = texture2D(uDesen, q).rgb;
                            c = mix(d, c, ms);
                        }
                    }
                    if (uRuido > 0.5) {
                        vec3 pr = texture2D(uPrev, p).rgb;
                        vec3 dd = abs(c - pr);
                        float dif = max(dd.r, max(dd.g, dd.b));
                        c = mix(c, pr, 0.6 * (1.0 - smoothstep(0.025, 0.09, dif)));
                    }
                    gl_FragColor = vec4(c, 1.0);
                }
            }
        """
        /** Copia una textura tal cual (la salida con menos ruido, a la superficie del codificador). */
        private const val COPIAR = """
            precision mediump float;
            uniform sampler2D uTex;
            varying vec2 vUv;
            void main() { gl_FragColor = texture2D(uTex, vUv); }
        """
        /**
         * Réflex, paso 1: reduce como [REDUCIR] y guarda el color multiplicado por un peso que es casi 0 donde está la
         * persona, con el peso en alfa: al desenfocar, la persona no tiñe el fondo de alrededor (sin halo).
         */
        private const val REDUCIR_PESO = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform sampler2D uMasc;    // la máscara 256x144 (fila 0 arriba)
            uniform vec4 uMas;
            uniform vec2 uTexel;
            varying vec2 vUv;
            void main() {
                vec2 d = uTexel * 0.5;
                vec3 c = 0.25 * (texture2D(uTex, vUv + vec2(-d.x, -d.y)) + texture2D(uTex, vUv + vec2(d.x, -d.y))
                               + texture2D(uTex, vUv + vec2(-d.x, d.y)) + texture2D(uTex, vUv + vec2(d.x, d.y))).rgb;
                float m = texture2D(uMasc, uMas.xy + vec2(vUv.x, 1.0 - vUv.y) * uMas.zw).r;
                float w = 1.0 - 0.98 * smoothstep(0.3, 0.7, m);
                gl_FragColor = vec4(c * w, w);
            }
        """
        /**
         * Réflex, paso 2: desenfoque en disco (48 lecturas en espiral, como el diafragma de un objetivo) en el que lo
         * casi blanco pesa algo más (como las luces en una foto con poca profundidad de campo).
         * 1.0.2 (10-12-2026): El usuario vio que «desenfoca raro». Dos fallos, vistos en una simulación con la habitación
         * vacía: (1) con el disco a lado corto 135 y radio 9, las 48 lecturas quedaban a ~2,3 puntos unas de otras y
         * cada luz pequeña salía como una nube de puntitos en espiral (el dibujo de las lecturas), no como un círculo;
         * (2) todo lo que pasaba de 0,6 de brillo pesaba hasta 9 veces más, y en una habitación clara eso es casi
         * todo: la ventana se desparramaba y salían rayas junto a lo brillante. Ahora el disco va a lado corto 68
         * (mismo radio de verdad, ~7 % del alto), las lecturas quedan a ~1,1 puntos y cubren el disco entero, y solo
         * lo que pasa de 0,85 pesa más (hasta 4 veces).
         */
        private const val DISCO = """
            precision highp float;
            uniform sampler2D uTex;     // premultiplicado (color · peso, peso)
            uniform vec2 uRadio;        // radio del disco en coordenadas de textura
            varying vec2 vUv;
            void main() {
                vec4 acc = vec4(0.0);
                float suma = 0.0;
                for (int i = 0; i < 48; i++) {
                    float f = (float(i) + 0.5) / 48.0;
                    float a = float(i) * 2.39996323;
                    vec4 s = texture2D(uTex, vUv + vec2(cos(a), sin(a)) * sqrt(f) * uRadio);
                    vec3 col = s.rgb / max(s.a, 0.004);
                    float l = max(dot(col, vec3(0.299, 0.587, 0.114)) - 0.85, 0.0) / 0.15;
                    float h = 1.0 + 3.0 * l * l;
                    acc += s * h;
                    suma += h;
                }
                gl_FragColor = acc / suma;
            }
        """
        /** Pasadas pequeñas: un rectángulo entero; con [uVoltear] = -1 sale boca abajo (para leerlo con la fila 0 arriba). */
        private const val VERTICES_2D = """
            attribute vec4 aPos;
            uniform float uVoltear;
            varying vec2 vUv;
            void main() { vUv = aPos.xy * 0.5 + 0.5; gl_Position = vec4(aPos.x, aPos.y * uVoltear, 0.0, 1.0); }
        """
        /** Reduce sin dejarse píxeles: media de 4 lecturas (cada una ya mezcla 2x2). */
        private const val REDUCIR = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform vec2 uTexel;
            varying vec2 vUv;
            void main() {
                vec2 d = uTexel * 0.5;
                gl_FragColor = 0.25 * (texture2D(uTex, vUv + vec2(-d.x, -d.y)) + texture2D(uTex, vUv + vec2(d.x, -d.y))
                                     + texture2D(uTex, vUv + vec2(-d.x, d.y)) + texture2D(uTex, vUv + vec2(d.x, d.y)));
            }
        """
        /** Desenfoque gaussiano (sigma 2) de 9 lecturas en una dirección; [uDir] = un píxel en esa dirección. */
        private const val DESENFOCAR = """
            precision mediump float;
            uniform sampler2D uTex;
            uniform vec2 uDir;
            varying vec2 vUv;
            void main() {
                vec4 s = texture2D(uTex, vUv) * 0.2042;
                s += (texture2D(uTex, vUv + uDir) + texture2D(uTex, vUv - uDir)) * 0.1802;
                s += (texture2D(uTex, vUv + 2.0 * uDir) + texture2D(uTex, vUv - 2.0 * uDir)) * 0.1238;
                s += (texture2D(uTex, vUv + 3.0 * uDir) + texture2D(uTex, vUv - 3.0 * uDir)) * 0.0663;
                s += (texture2D(uTex, vUv + 4.0 * uDir) + texture2D(uTex, vUv - 4.0 * uDir)) * 0.0276;
                gl_FragColor = s;
            }
        """
        /*
         * Afinado (0.9.6, 8-12 por la tarde): filtro guiado rápido en color (He y Sun). En cada ventana de la imagen
         * reducida se ajusta la máscara como una función lineal del color (m ≈ a·color + b); a y b se promedian y en
         * la pasada final se aplican al color de cada píxel de la salida, a su resolución entera. Así el borde sigue
         * al de la imagen (pelo, dedos) y no a los cuadros de la máscara de 256x144.
         * Se calcula solo cuando llega una máscara nueva (~12 veces por segundo, no en cada cuadro) y con la imagen
         * del MISMO instante que la máscara: al aplicarlo a la imagen de ahora, el borde sigue al color de ahora
         * aunque la máscara llegue 2-3 cuadros tarde. Pide OpenGL ES 3 (texturas de media precisión y varias
         * salidas a la vez); sin él, la máscara va sin afinar.
         * Límite: si el modelo marca entero como persona un hueco (entre el brazo y la cara), el filtro solo lo
         * abre si en la misma ventana hay fondo del mismo color que el modelo sí marca como fondo.
         */
        private val VERTICES_3 = """
            #version 300 es
            in vec4 aPos;
            uniform float uVoltear;
            out vec2 vUv;
            void main() { vUv = aPos.xy * 0.5 + 0.5; gl_Position = vec4(aPos.x, aPos.y * uVoltear, 0.0, 1.0); }
        """.trimIndent()
        /** Los momentos de cada punto: color (centrado en 0,5), máscara, y sus productos (13 valores en 4 texturas). */
        private val MOMENTOS = """
            #version 300 es
            precision highp float;
            uniform sampler2D uT0;   // la imagen del recorte, reducida (fila 0 abajo, como la salida)
            uniform sampler2D uT1;   // la máscara 256x144 (fila 0 arriba)
            uniform vec4 uMas;
            in vec2 vUv;
            layout(location = 0) out vec4 o0;
            layout(location = 1) out vec4 o1;
            layout(location = 2) out vec4 o2;
            layout(location = 3) out vec4 o3;
            void main() {
                vec3 i = texture(uT0, vUv).rgb - 0.5;
                float p = texture(uT1, uMas.xy + vec2(vUv.x, 1.0 - vUv.y) * uMas.zw).r;
                o0 = vec4(i, p);
                o1 = vec4(i.r * i.r, i.r * i.g, i.r * i.b, i.g * i.g);
                o2 = vec4(i.g * i.b, i.b * i.b, p * i.r, p * i.g);
                o3 = vec4(p * i.b, 0.0, 0.0, 0.0);
            }
        """.trimIndent()
        /** Media en caja (2r+1 píxeles) en una dirección, de 4 texturas a la vez; cada lectura junta 2 píxeles. */
        private val CAJA4 = """
            #version 300 es
            precision highp float;
            uniform sampler2D uT0;
            uniform sampler2D uT1;
            uniform sampler2D uT2;
            uniform sampler2D uT3;
            uniform vec2 uDir;       // un píxel en la dirección de la pasada
            uniform int uPares;      // r / 2
            uniform float uNorma;    // 1 / (2r + 1)
            in vec2 vUv;
            layout(location = 0) out vec4 o0;
            layout(location = 1) out vec4 o1;
            layout(location = 2) out vec4 o2;
            layout(location = 3) out vec4 o3;
            void main() {
                vec4 s0 = texture(uT0, vUv); vec4 s1 = texture(uT1, vUv);
                vec4 s2 = texture(uT2, vUv); vec4 s3 = texture(uT3, vUv);
                for (int k = 0; k < 8; k++) {
                    if (k >= uPares) break;
                    vec2 d = uDir * (2.0 * float(k) + 1.5);
                    s0 += 2.0 * (texture(uT0, vUv + d) + texture(uT0, vUv - d));
                    s1 += 2.0 * (texture(uT1, vUv + d) + texture(uT1, vUv - d));
                    s2 += 2.0 * (texture(uT2, vUv + d) + texture(uT2, vUv - d));
                    s3 += 2.0 * (texture(uT3, vUv + d) + texture(uT3, vUv - d));
                }
                o0 = s0 * uNorma; o1 = s1 * uNorma; o2 = s2 * uNorma; o3 = s3 * uNorma;
            }
        """.trimIndent()
        /** La misma media en caja, de una sola textura (los coeficientes). */
        private val CAJA1 = """
            #version 300 es
            precision highp float;
            uniform sampler2D uT0;
            uniform vec2 uDir;
            uniform int uPares;
            uniform float uNorma;
            in vec2 vUv;
            out vec4 o0;
            void main() {
                vec4 s0 = texture(uT0, vUv);
                for (int k = 0; k < 8; k++) {
                    if (k >= uPares) break;
                    vec2 d = uDir * (2.0 * float(k) + 1.5);
                    s0 += 2.0 * (texture(uT0, vUv + d) + texture(uT0, vUv - d));
                }
                o0 = s0 * uNorma;
            }
        """.trimIndent()
        /** a = (Σ + eps·I)⁻¹ · cov(color, máscara) y b = media de la máscara − a · media del color, en cada ventana. */
        private val COEFICIENTES = """
            #version 300 es
            precision highp float;
            uniform sampler2D uT0;
            uniform sampler2D uT1;
            uniform sampler2D uT2;
            uniform sampler2D uT3;
            uniform float uEps;
            in vec2 vUv;
            out vec4 o0;
            void main() {
                vec4 m0 = texture(uT0, vUv); vec4 m1 = texture(uT1, vUv); vec4 m2 = texture(uT2, vUv);
                float m3 = texture(uT3, vUv).r;
                vec3 mi = m0.rgb; float mp = m0.a;
                float rr = m1.r - mi.r * mi.r + uEps; float rg = m1.g - mi.r * mi.g; float rb = m1.b - mi.r * mi.b;
                float gg = m1.a - mi.g * mi.g + uEps; float gb = m2.r - mi.g * mi.b; float bb = m2.g - mi.b * mi.b + uEps;
                vec3 cip = vec3(m2.b, m2.a, m3) - mi * mp;
                // inversa de la matriz simétrica por sus adjuntos
                float c00 = gg * bb - gb * gb; float c01 = rb * gb - rg * bb; float c02 = rg * gb - rb * gg;
                float c11 = rr * bb - rb * rb; float c12 = rb * rg - rr * gb; float c22 = rr * gg - rg * rg;
                float det = rr * c00 + rg * c01 + rb * c02;
                vec3 a = vec3(c00 * cip.r + c01 * cip.g + c02 * cip.b,
                              c01 * cip.r + c11 * cip.g + c12 * cip.b,
                              c02 * cip.r + c12 * cip.g + c22 * cip.b) / det;
                o0 = vec4(a, mp - dot(a, mi));
            }
        """.trimIndent()
    }

    /** Grados (sentido del reloj) que se gira la imagen «derecha en vertical»; se puede cambiar en marcha. */
    @Volatile var giro = 0
    @Volatile var espejo = false
    @Volatile var patron = false
    /** Cuadros dibujados (para el registro). */
    @Volatile var cuadros = 0L; private set

    private val hilo = HandlerThread("webcam-gpu").apply { start() }
    private val manejador = Handler(hilo.looper)
    private var dpy: EGLDisplay = EGL14.EGL_NO_DISPLAY
    private var ctx: EGLContext = EGL14.EGL_NO_CONTEXT
    private var sup: EGLSurface = EGL14.EGL_NO_SURFACE
    private var programa = 0
    private var tex = 0
    private var aPos = 0; private var aTex = 0; private var uST = 0; private var uPatron = 0; private var uAncho = 0
    private var uAlto = 0; private var uFondo = 0; private var uMas = 0; private var uCorte = 0; private var uAfinada = 0
    private var uMasc = 0; private var uRec = 0; private var uCara = 0; private var uLuz = 0; private var uAspecto = 0
    private var uRuido = 0; private var uPrueba = 0
    private val st = FloatArray(16)
    private val posiciones = floatBuffer(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f))
    /** Las esquinas de lo que se enseña (con el encuadre) y las de la imagen entera (para las pasadas del fondo). */
    private val coords = floatBuffer(FloatArray(8))
    private val coordsTodo = floatBuffer(FloatArray(8))
    /** El encuadre de ahora (x, y, ancho, alto; y hacia abajo). */
    private val rec = floatArrayOf(0f, 0f, 1f, 1f)
    // --- efectos ---
    /** Algo necesita la máscara de la persona: un fondo o un efecto. */
    private val conMascara = (fondo != "ninguno") || efectos.encuadre || efectos.luz > 0f
    /** Encuadre y dónde está la cara (con máscara). */
    private val enc: Encuadre? = if (efectos.encuadre || efectos.luz > 0f)
        Encuadre(efectos.encuadre, ajustes.zoomMax, ancho.toFloat() / alto) else null
    /** Menos ruido: la salida se dibuja en una textura (para leerla en el cuadro siguiente) y se copia a la superficie. */
    private var salA: Capa? = null; private var salB: Capa? = null
    private var pCopiar = 0
    private var hayPrevia = false
    // réflex: el fondo premultiplicado (lado corto 68) y su desenfoque en disco
    private lateinit var reflexA: Capa; private lateinit var reflexB: Capa
    private var pReducirPeso = 0; private var pDisco = 0
    // la persona de mentira (con [Efectos.prueba])
    private val falsa: ByteBuffer by lazy { ByteBuffer.allocateDirect(Segmentador.ANCHO * Segmentador.ALTO) }
    private var ultimaFalsa = 0L
    private val inicio = SystemClock.elapsedRealtime()
    private var camara = Size(1920, 1080)
    private lateinit var textura: SurfaceTexture
    /** Donde tiene que escribir la cámara. */
    lateinit var entrada: Surface; private set

    // --- fondo y máscara (solo si [conMascara]) ---
    /** La sala 3D (con «habitacion»; si no se pudo preparar, se queda en null y sale el fondo liso). */
    private var hab: Habitacion? = null
    private val masUv = FloatArray(4)
    /** Una textura con su framebuffer. */
    private class Capa(val tex: Int, val fbo: Int, val w: Int, val h: Int)
    private lateinit var reducida: Capa      // la imagen ya girada y recortada, lado corto 270
    private lateinit var paraRecorte: Capa   // 256x144 para MediaPipe (fila 0 arriba)
    private lateinit var desenA: Capa        // lado corto 90: el fondo desenfocado
    private lateinit var desenB: Capa        // la pasada intermedia del desenfoque
    private var texMascara = 0
    private var pReducir = 0; private var pDesen = 0
    // --- filtro guiado (con [AjustesFondo.afinar] y OpenGL ES 3) ---
    /** Contexto OpenGL ES 3 (si no, 2 y sin filtro guiado). */
    private var es3 = false
    /** El filtro guiado está en marcha. */
    private var guiado = false
    /** Varias texturas de media precisión (RGBA16F) en un mismo framebuffer. */
    private class Mrt(val tex: IntArray, val fbo: Int, val w: Int, val h: Int)
    private lateinit var momA: Mrt; private lateinit var momB: Mrt     // los momentos (4 texturas) y su ida y vuelta
    private lateinit var coefA: Mrt; private lateinit var coefB: Mrt   // a y b (1 textura); coefA es la que se usa
    /** La imagen reducida del instante que se manda a recortar, y la de la máscara que está subida. */
    private lateinit var guiaPendiente: Capa
    private lateinit var guiaMascara: Capa
    private var pMomentos = 0; private var pCaja4 = 0; private var pCaja1 = 0; private var pCoef = 0
    /** Hay máscara nueva (o ceros): rehacer los coeficientes. */
    private var recalcular = false
    // tiempos de la GPU con [AjustesFondo.medir]: lectura, reducir, guiado, desenfoque, final
    private val gpuNs = LongArray(5)
    private var marcaNs = 0L
    private var tramoGuiado = 0
    // dónde cae la salida dentro de la imagen de 256x144 (sin deformarla: con bandas si el formato no es 16:9)
    private var masX = 0; private var masY = 0; private var masW = Segmentador.ANCHO; private var masH = Segmentador.ALTO
    // tiempo de dibujo con fondo (para el registro, cada 5 s)
    private var tramoDesde = 0L; private var tramoN = 0; private var tramoNs = 0L; private var tramoMax = 0L
    private var tramoPasadas = 0L; private var tramoLectura = 0L
    /** La imagen para el recorte está dibujada y se puede leer en el cuadro siguiente. */
    private var porLeer = false
    private var ultimaLectura = 0L
    private var ultimaMascara = 0L
    private var mascaraVieja = false
    private val ceros: ByteBuffer by lazy { ByteBuffer.allocateDirect(Segmentador.ANCHO * Segmentador.ALTO) }

    /** Prepara EGL, el programa y la textura para una cámara de [tamCamara]; espera a que esté listo. */
    fun preparar(tamCamara: Size) {
        camara = tamCamara
        val listo = CountDownLatch(1)
        var error: Exception? = null
        manejador.post {
            try { prepararYa() } catch (e: Exception) { error = e }
            listo.countDown()
        }
        // la sala 3D genera sus texturas y hornea la luz al preparar: más margen (en vez de seguir sin estar listo)
        val aTiempo = listo.await(if (fondo == "habitacion") 15L else 5L, TimeUnit.SECONDS)
        error?.let { throw it }
        check(aTiempo) { "el lienzo no estuvo listo a tiempo" }
    }

    private fun prepararYa() {
        dpy = EGL14.eglGetDisplay(EGL14.EGL_DEFAULT_DISPLAY)
        val v = IntArray(2)
        check(EGL14.eglInitialize(dpy, v, 0, v, 1)) { "eglInitialize" }
        // OpenGL ES 3 si se puede (el filtro guiado lo necesita); si no, el 2 de siempre. Los sombreadores de antes
        // (GLSL ES 1.00) valen igual con los dos.
        fun elegir(bit: Int): EGLConfig? {
            val atributos = intArrayOf(
                EGL14.EGL_RED_SIZE, 8, EGL14.EGL_GREEN_SIZE, 8, EGL14.EGL_BLUE_SIZE, 8, EGL14.EGL_ALPHA_SIZE, 8,
                EGL14.EGL_RENDERABLE_TYPE, bit, EGL_RECORDABLE_ANDROID, 1, EGL14.EGL_NONE)
            val cfgs = arrayOfNulls<EGLConfig>(1); val n = IntArray(1)
            return if (EGL14.eglChooseConfig(dpy, atributos, 0, cfgs, 0, 1, n, 0) && n[0] > 0) cfgs[0] else null
        }
        var cfg = elegir(EGLExt.EGL_OPENGL_ES3_BIT_KHR)
        if (cfg != null) {
            ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 3, EGL14.EGL_NONE), 0)
            es3 = ctx != EGL14.EGL_NO_CONTEXT
        }
        if (!es3) {
            cfg = checkNotNull(elegir(EGL14.EGL_OPENGL_ES2_BIT)) { "eglChooseConfig" }
            ctx = EGL14.eglCreateContext(dpy, cfg, EGL14.EGL_NO_CONTEXT, intArrayOf(EGL14.EGL_CONTEXT_CLIENT_VERSION, 2, EGL14.EGL_NONE), 0)
        }
        check(ctx != EGL14.EGL_NO_CONTEXT) { "eglCreateContext" }
        sup = EGL14.eglCreateWindowSurface(dpy, cfg, salida, intArrayOf(EGL14.EGL_NONE), 0)
        check(EGL14.eglMakeCurrent(dpy, sup, sup, ctx)) { "eglMakeCurrent" }
        programa = programa(VERTICES, FRAGMENTOS)
        aPos = GLES20.glGetAttribLocation(programa, "aPos")
        aTex = GLES20.glGetAttribLocation(programa, "aTex")
        uST = GLES20.glGetUniformLocation(programa, "uST")
        uPatron = GLES20.glGetUniformLocation(programa, "uPatron")
        uAncho = GLES20.glGetUniformLocation(programa, "uAncho")
        uAlto = GLES20.glGetUniformLocation(programa, "uAlto")
        uFondo = GLES20.glGetUniformLocation(programa, "uFondo")
        uMas = GLES20.glGetUniformLocation(programa, "uMas")
        uAfinada = GLES20.glGetUniformLocation(programa, "uAfinada")
        uCorte = GLES20.glGetUniformLocation(programa, "uCorte")
        uMasc = GLES20.glGetUniformLocation(programa, "uMasc")
        uRec = GLES20.glGetUniformLocation(programa, "uRec")
        uCara = GLES20.glGetUniformLocation(programa, "uCara")
        uLuz = GLES20.glGetUniformLocation(programa, "uLuz")
        uAspecto = GLES20.glGetUniformLocation(programa, "uAspecto")
        uRuido = GLES20.glGetUniformLocation(programa, "uRuido")
        uPrueba = GLES20.glGetUniformLocation(programa, "uPrueba")
        GLES20.glUseProgram(programa)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(programa, "uCam"), 0)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(programa, "uDesen"), 1)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(programa, "uMascara"), 2)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(programa, "uPrev"), 3)
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0); tex = t[0]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        if (conMascara) prepararFondo()
        if (efectos.ruido) {
            salA = capa(ancho, alto); salB = capa(ancho, alto)
            pCopiar = programa(VERTICES_2D, COPIAR)
        }
        textura = SurfaceTexture(tex).apply {
            setDefaultBufferSize(camara.width, camara.height)
            setOnFrameAvailableListener({ dibujar() }, manejador)
        }
        entrada = Surface(textura)
    }

    private fun prepararFondo() {
        val corto = minOf(ancho, alto)
        fun lado(l: Int, c: Int) = maxOf(1, (l.toFloat() * minOf(c, corto) / corto).roundToInt())
        reducida = capa(lado(ancho, 270), lado(alto, 270))
        desenA = capa(lado(ancho, 90), lado(alto, 90))
        desenB = capa(desenA.w, desenA.h)
        paraRecorte = capa(Segmentador.ANCHO, Segmentador.ALTO)
        val gpu = "${GLES20.glGetString(GLES20.GL_RENDERER)} · ${GLES20.glGetString(GLES20.GL_VERSION)}"
        if (ajustes.afinar && !es3) Log.w(TAG, "sin OpenGL ES 3: la máscara va sin afinar")
        if (fondo == "reflex") {
            reflexA = capaF(lado(ancho, 68), lado(alto, 68)); reflexB = capaF(reflexA.w, reflexA.h)
            pReducirPeso = programa(VERTICES_2D, REDUCIR_PESO)
            pDisco = programa(VERTICES_2D, DISCO)
        }
        // con la persona de mentira, sin filtro guiado (seguiría los colores de la habitación, no los de la máscara)
        if (ajustes.afinar && es3 && !efectos.prueba) {
            try {
                // a la mitad de la reducida (lado corto 135): a y b varían despacio y el detalle lo pone la pasada
                // final, a la resolución de la salida (a 480x270 costaba ~11 ms cada vez)
                val gw = maxOf(1, reducida.w / 2); val gh = maxOf(1, reducida.h / 2)
                momA = capa16(gw, gh, 4); momB = capa16(gw, gh, 4)
                coefA = capa16(gw, gh, 1); coefB = capa16(gw, gh, 1)
                guiaPendiente = capa(gw, gh); guiaMascara = capa(gw, gh)
                pMomentos = programa(VERTICES_3, MOMENTOS)
                pCaja4 = programa(VERTICES_3, CAJA4)
                pCaja1 = programa(VERTICES_3, CAJA1)
                pCoef = programa(VERTICES_3, COEFICIENTES)
                guiado = true
            } catch (e: Exception) {
                Log.w(TAG, "el filtro guiado no se pudo preparar (va sin afinar): ${e.message}")
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
            }
        }
        // la salida dentro de 256x144 sin deformar: apaisada 16:9 la llena; otro formato deja bandas negras
        val sa = Segmentador.ANCHO.toFloat() / Segmentador.ALTO
        val a = ancho.toFloat() / alto
        if (a >= sa) { masW = Segmentador.ANCHO; masH = (Segmentador.ANCHO / a).roundToInt().coerceIn(1, Segmentador.ALTO) }
        else { masH = Segmentador.ALTO; masW = (Segmentador.ALTO * a).roundToInt().coerceIn(1, Segmentador.ANCHO) }
        masX = (Segmentador.ANCHO - masW) / 2; masY = (Segmentador.ALTO - masH) / 2
        // la máscara empieza a 0: todo fondo (desenfocado) hasta que llegue la primera de verdad
        val t = IntArray(1)
        GLES20.glGenTextures(1, t, 0); texMascara = t[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texMascara)
        parametros2D()
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_LUMINANCE, Segmentador.ANCHO, Segmentador.ALTO, 0,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, ByteBuffer.allocateDirect(Segmentador.ANCHO * Segmentador.ALTO))
        pReducir = programa(VERTICES_2D, REDUCIR)
        pDesen = programa(VERTICES_2D, DESENFOCAR)
        masUv[0] = masX.toFloat() / Segmentador.ANCHO; masUv[1] = masY.toFloat() / Segmentador.ALTO
        masUv[2] = masW.toFloat() / Segmentador.ANCHO; masUv[3] = masH.toFloat() / Segmentador.ALTO
        if (fondo == "habitacion") {
            try {
                hab = Habitacion(ancho, alto, ajustes.camara, ajustes.escena, ajustes.zoomMax, ajustes.soloSala)
                    .also { it.preparar() }
            } catch (e: Exception) {
                hab = null
                Log.w(TAG, "la habitación no se pudo preparar (sale el fondo liso): ${e.message}")
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glDisable(GLES20.GL_DEPTH_TEST)
            }
        }
        Log.i(TAG, "efectos: encuadre ${efectos.encuadre} (zoom hasta %.2f), luz %.2f, menos ruido ${efectos.ruido}%s".format(
            ajustes.zoomMax, efectos.luz, if (efectos.prueba) ", PERSONA DE MENTIRA" else ""))
        Log.i(TAG, "fondo «$fondo»: reducida ${reducida.w}x${reducida.h}, desenfoque ${desenA.w}x${desenA.h}, " +
            "recorte ${masW}x$masH en ${Segmentador.ANCHO}x${Segmentador.ALTO}, " +
            (if (guiado) "filtro guiado ${momA.w}x${momA.h} (radio ${ajustes.radio}, eps %g)".format(ajustes.eps)
             else "sin afinar") +
            ", transición %.2f-%.2f, tope %d recortes/s%s · %s".format(ajustes.bajo, ajustes.alto, ajustes.recortesPorS,
                if (ajustes.medir) ", midiendo la GPU" else "", gpu))
    }

    /** [n] texturas RGBA16F de [w]x[h] en un framebuffer (salidas 0..n-1), a cero. Pide OpenGL ES 3. */
    private fun capa16(w: Int, h: Int, n: Int): Mrt {
        val t = IntArray(n); val f = IntArray(1)
        GLES20.glGenTextures(n, t, 0)
        for (i in 0 until n) {
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[i])
            parametros2D()
            GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA16F, w, h, 0, GLES20.GL_RGBA, GLES30.GL_HALF_FLOAT, null)
        }
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        for (i in 0 until n) {
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES30.GL_COLOR_ATTACHMENT0 + i, GLES20.GL_TEXTURE_2D, t[i], 0)
        }
        GLES30.glDrawBuffers(n, IntArray(n) { GLES30.GL_COLOR_ATTACHMENT0 + it }, 0)
        val estado = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        if (estado == GLES20.GL_FRAMEBUFFER_COMPLETE) {
            GLES20.glViewport(0, 0, w, h)
            GLES20.glClearColor(0f, 0f, 0f, 0f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)   // a = 0 y b = 0: máscara 0 (todo fondo) hasta la primera
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        check(estado == GLES20.GL_FRAMEBUFFER_COMPLETE) { "framebuffer RGBA16F ${w}x$h x$n: $estado" }
        return Mrt(t, f[0], w, h)
    }

    /** Una capa de media precisión (RGBA16F) si hay OpenGL ES 3; si no, la normal. */
    private fun capaF(w: Int, h: Int): Capa {
        if (!es3) return capa(w, h)
        val m = capa16(w, h, 1)
        return Capa(m.tex[0], m.fbo, w, h)
    }

    private fun capa(w: Int, h: Int): Capa {
        val t = IntArray(1); val f = IntArray(1)
        GLES20.glGenTextures(1, t, 0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t[0])
        parametros2D()
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, w, h, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null)
        GLES20.glGenFramebuffers(1, f, 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, f[0])
        GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, t[0], 0)
        val estado = GLES20.glCheckFramebufferStatus(GLES20.GL_FRAMEBUFFER)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        check(estado == GLES20.GL_FRAMEBUFFER_COMPLETE) { "framebuffer ${w}x$h: $estado" }
        return Capa(t[0], f[0], w, h)
    }

    private fun parametros2D() {
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
    }

    private fun dibujar() {
        if (sup == EGL14.EGL_NO_SURFACE) return
        val medirDibujo = conMascara || efectos.ruido
        try {
            val t0 = if (medirDibujo) SystemClock.elapsedRealtimeNanos() else 0L
            if (conMascara && ajustes.medir) { GLES20.glFinish(); marcaNs = SystemClock.elapsedRealtimeNanos() }
            textura.updateTexImage()
            textura.getTransformMatrix(st)
            val mascaraAhora = conMascara && !patron
            // la imagen entera (para las pasadas del fondo y el recorte de la persona) y lo que se enseña (encuadre)
            esquinas(coordsTodo, 0f, 0f, 1f, 1f)
            if (mascaraAhora) pasadasFondo()
            val e = enc
            if (e != null && mascaraAhora) { e.paso(SystemClock.elapsedRealtime()); e.rect(rec) }
            else { rec[0] = 0f; rec[1] = 0f; rec[2] = 1f; rec[3] = 1f }
            esquinas(coords, rec[0], rec[1], rec[2], rec[3])
            val sala = if (mascaraAhora) hab else null
            if (sala != null) { sala.dibujarSala(); marca(3) }
            val t1 = if (medirDibujo) SystemClock.elapsedRealtimeNanos() else 0L
            // con menos ruido, la salida va a una textura (se lee en el cuadro siguiente) y luego a la superficie
            val dest = if (efectos.ruido && !patron) salA else null
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, dest?.fbo ?: 0)
            GLES20.glViewport(0, 0, ancho, alto)
            if (sala != null) {
                sala.componer(tex, if (guiado) coefA.tex[0] else texMascara, guiado, st, coords, masUv, ajustes.bajo, ajustes.alto)
            } else {
                val modo = if (!mascaraAhora) 0f else when (fondo) {
                    "mascara" -> 2f; "plano", "habitacion" -> 3f; "reflex" -> 4f; "desenfocar" -> 1f; else -> 0f
                }
                camaraCon(modo, patron, coords, final = true, mascara = mascaraAhora, previa = if (dest != null && hayPrevia) salB else null)
            }
            if (dest != null) {
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
                GLES20.glViewport(0, 0, ancho, alto)
                pasada2D(pCopiar, dest, 1f) { }
                salA = salB; salB = dest; hayPrevia = true
            }
            if (mascaraAhora) marca(4)
            EGLExt.eglPresentationTimeANDROID(dpy, sup, textura.timestamp)
            EGL14.eglSwapBuffers(dpy, sup)
            cuadros++
            if (medirDibujo) contar(t1 - t0, SystemClock.elapsedRealtimeNanos() - t0)
        } catch (e: Exception) {
            Log.w(TAG, "dibujar: ${e.message}")
        }
    }

    /**
     * Dibuja la cámara (girada y recortada, con las esquinas [cs]) en lo que esté enlazado, con el modo de fondo
     * [modo]. [final]: es la pasada que se enseña (con la máscara si [mascara], la luz, el encuadre y, si hay
     * [previa], menos ruido); si no, una pasada del fondo, solo la cámara.
     */
    private fun camaraCon(modo: Float, conPatron: Boolean, cs: FloatBuffer = coordsTodo, final: Boolean = false,
                          mascara: Boolean = false, previa: Capa? = null) {
        GLES20.glUseProgram(programa)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, tex)
        val conM = final && mascara
        if (conM) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, when (fondo) { "reflex" -> reflexB.tex; else -> desenA.tex })
            GLES20.glActiveTexture(GLES20.GL_TEXTURE2)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, if (guiado) coefA.tex[0] else texMascara)
            GLES20.glUniform4f(uMas, masX.toFloat() / Segmentador.ANCHO, masY.toFloat() / Segmentador.ALTO,
                masW.toFloat() / Segmentador.ANCHO, masH.toFloat() / Segmentador.ALTO)
            GLES20.glUniform2f(uCorte, ajustes.bajo, ajustes.alto)
            GLES20.glUniform1f(uAfinada, if (guiado) 1f else 0f)
        }
        if (previa != null) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE3)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, previa.tex)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        val e = enc
        val luz = if (conM && e != null && e.hayCara) efectos.luz else 0f
        GLES20.glUniform1f(uMasc, if (conM) 1f else 0f)
        GLES20.glUniform1f(uLuz, luz)
        if (luz > 0f && e != null) GLES20.glUniform3f(uCara, e.caraX, 1f - e.caraY, e.caraR)
        GLES20.glUniform1f(uAspecto, ancho.toFloat() / alto)
        if (final) GLES20.glUniform4f(uRec, rec[0], 1f - rec[1] - rec[3], rec[2], rec[3])
        else GLES20.glUniform4f(uRec, 0f, 0f, 1f, 1f)
        GLES20.glUniform1f(uRuido, if (final && previa != null) 1f else 0f)
        GLES20.glUniform1f(uPrueba, if (efectos.prueba) 1f else 0f)
        GLES20.glUniform1f(uAlto, alto.toFloat())
        GLES20.glUniform1f(uFondo, if (conM) modo else 0f)
        GLES20.glUniformMatrix4fv(uST, 1, false, st, 0)
        GLES20.glUniform1f(uPatron, if (conPatron) 1f else 0f)
        GLES20.glUniform1f(uAncho, ancho.toFloat())
        GLES20.glEnableVertexAttribArray(aPos)
        GLES20.glVertexAttribPointer(aPos, 2, GLES20.GL_FLOAT, false, 0, posiciones)
        GLES20.glEnableVertexAttribArray(aTex)
        GLES20.glVertexAttribPointer(aTex, 2, GLES20.GL_FLOAT, false, 0, cs)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Las pasadas pequeñas del fondo: máscara nueva, imagen reducida, lectura para el recorte y desenfoque. */
    private fun pasadasFondo() {
        var nueva = false
        val ahoraP = SystemClock.elapsedRealtime()
        if (efectos.prueba) {
            // la persona de mentira, 15 veces por segundo (como el recorte de verdad)
            if (ahoraP - ultimaFalsa >= 66) {
                ultimaFalsa = ahoraP
                personaFalsa((ahoraP - inicio) / 1000f)
                subirMascara(falsa); enc?.persona(falsa, masX, masY, masW, masH, ahoraP); nueva = true
            }
        } else {
            seg?.conMascara { b ->
                subirMascara(b); hab?.mascara(b, masX, masY, masW, masH); enc?.persona(b, masX, masY, masW, masH, ahoraP)
                nueva = true
            }
        }
        // si el recorte deja de dar máscaras (se atasca o falla), no se queda la última congelada (una persona que se
        // mueve dejaría ver la habitación por el hueco): pasado 1 s sin máscara nueva, todo desenfocado otra vez
        val ahoraM = SystemClock.elapsedRealtime()
        if (nueva) {
            ultimaMascara = ahoraM; mascaraVieja = false
            // la imagen que se mandó a recortar pasa a ser la de esta máscara (solo hay un recorte a la vez)
            if (guiado) { val g = guiaMascara; guiaMascara = guiaPendiente; guiaPendiente = g; recalcular = true }
        } else if (!mascaraVieja && ultimaMascara > 0 && ahoraM - ultimaMascara > 1000) {
            subirMascara(ceros); mascaraVieja = true; recalcular = true
            Log.w(TAG, "1 s sin máscara nueva: todo desenfocado hasta la siguiente")
        }
        val s = seg
        // 0) la imagen para el recorte se dibuja en cada cuadro y se lee en el siguiente: para entonces la GPU ya la ha
        //    terminado y leerla no la espera (leerla en el mismo cuadro costaba ~12 ms de espera). Se lee cuando el
        //    recorte está libre, como mucho [AjustesFondo.recortesPorS] veces por segundo (que el móvil no se caliente).
        val ahoraMs = SystemClock.elapsedRealtime()
        if (s != null && porLeer && ahoraMs - ultimaLectura >= 1000L / ajustes.recortesPorS && s.tomar()) {
            ultimaLectura = ahoraMs
            var mandada = false
            try {
                val t = SystemClock.elapsedRealtimeNanos()
                GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, paraRecorte.fbo)
                s.entrada.rewind()
                GLES20.glReadPixels(0, 0, paraRecorte.w, paraRecorte.h, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, s.entrada)
                tramoLectura += SystemClock.elapsedRealtimeNanos() - t
                if (guiado) {
                    // la reducida aún es la del cuadro anterior, de la que salió la imagen que se acaba de leer:
                    // se guarda (a la mitad, media de 2x2) para hacer el filtro con la imagen del mismo instante que
                    // la máscara
                    GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, guiaPendiente.fbo)
                    GLES20.glViewport(0, 0, guiaPendiente.w, guiaPendiente.h)
                    pasada2D(pReducir, reducida, 1f) { p ->
                        GLES20.glUniform2f(GLES20.glGetUniformLocation(p, "uTexel"), 1f / reducida.w, 1f / reducida.h)
                    }
                }
                s.segmentar(); mandada = true
            } finally {
                if (!mandada) s.soltar()   // que no se quede «ocupado» para siempre si algo falla aquí
            }
        }
        marca(0)
        // 1) la cámara ya girada y recortada, en pequeño (lado corto 270)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, reducida.fbo)
        GLES20.glViewport(0, 0, reducida.w, reducida.h)
        camaraCon(0f, false)
        // 2) la de 256x144 para el cuadro siguiente, boca abajo (al leerla, la fila 0 queda arriba, como espera MediaPipe)
        if (s != null) {
            porLeer = false
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, paraRecorte.fbo)
            GLES20.glViewport(0, 0, paraRecorte.w, paraRecorte.h)
            GLES20.glClearColor(0f, 0f, 0f, 1f)
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            GLES20.glViewport(masX, masY, masW, masH)
            pasada2D(pReducir, reducida, -1f) { p ->
                GLES20.glUniform2f(GLES20.glGetUniformLocation(p, "uTexel"), 1f / reducida.w, 1f / reducida.h)
            }
            porLeer = true
        }
        marca(1)
        // 2b) filtro guiado: solo cuando cambia la máscara, con la imagen de su mismo instante
        if (guiado && recalcular) {
            recalcular = false
            filtroGuiado()
            tramoGuiado++
            marca(2)
        }
        if (fondo == "reflex") {
            // 3') réflex: reducir a lado corto 68 sin la persona (premultiplicado) y desenfocar en disco. De 270 a 68 es
            //    ~1/4: las 4 lecturas van a 1 punto del centro (no a medio) y cada una mezcla 2x2, así que entran los
            //    4x4 puntos de la reducida y no solo los 2x2 del centro (que daban un fondo que parpadea)
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, reflexA.fbo)
            GLES20.glViewport(0, 0, reflexA.w, reflexA.h)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texMascara)
            pasada2D(pReducirPeso, reducida, 1f) { p ->
                GLES20.glUniform2f(GLES20.glGetUniformLocation(p, "uTexel"), 2f / reducida.w, 2f / reducida.h)
                GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "uMasc"), 1)
                GLES20.glUniform4f(GLES20.glGetUniformLocation(p, "uMas"), masUv[0], masUv[1], masUv[2], masUv[3])
            }
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, reflexB.fbo)
            pasada2D(pDisco, reflexA, 1f) { p ->
                // radio: ~6,7 % del lado corto (4,5 puntos de 68: unos 72 píxeles en 1080p, como antes)
                val r = 0.0667f * minOf(reflexA.w, reflexA.h)
                GLES20.glUniform2f(GLES20.glGetUniformLocation(p, "uRadio"), r / reflexA.w, r / reflexA.h)
            }
            GLES20.glActiveTexture(GLES20.GL_TEXTURE1)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            marca(3)
            return
        }
        if (fondo != "desenfocar") return
        // 3) el fondo: reducir a lado corto 90 y desenfocar en horizontal y en vertical
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, desenA.fbo)
        GLES20.glViewport(0, 0, desenA.w, desenA.h)
        pasada2D(pReducir, reducida, 1f) { p ->
            GLES20.glUniform2f(GLES20.glGetUniformLocation(p, "uTexel"), 1f / reducida.w, 1f / reducida.h)
        }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, desenB.fbo)
        pasada2D(pDesen, desenA, 1f) { p -> GLES20.glUniform2f(GLES20.glGetUniformLocation(p, "uDir"), 1f / desenA.w, 0f) }
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, desenA.fbo)
        pasada2D(pDesen, desenB, 1f) { p -> GLES20.glUniform2f(GLES20.glGetUniformLocation(p, "uDir"), 0f, 1f / desenB.h) }
        marca(3)
    }

    /**
     * Momentos → media en caja (horizontal y vertical) → coeficientes a y b → media en caja de a y b, todo a la
     * resolución de la reducida. El resultado queda en [coefA], que la pasada final aplica al color de cada píxel.
     */
    private fun filtroGuiado() {
        val w = momA.w; val h = momA.h
        val r = ajustes.radio
        val norma = 1f / (2 * r + 1)
        fun caja(p: Int, de: Mrt, a: Mrt, dx: Float, dy: Float) = pasadaGuiado(p, a, de.tex) { q ->
            GLES20.glUniform2f(GLES20.glGetUniformLocation(q, "uDir"), dx, dy)
            GLES20.glUniform1i(GLES20.glGetUniformLocation(q, "uPares"), r / 2)
            GLES20.glUniform1f(GLES20.glGetUniformLocation(q, "uNorma"), norma)
        }
        pasadaGuiado(pMomentos, momA, intArrayOf(guiaMascara.tex, texMascara)) { q ->
            GLES20.glUniform4f(GLES20.glGetUniformLocation(q, "uMas"), masX.toFloat() / Segmentador.ANCHO,
                masY.toFloat() / Segmentador.ALTO, masW.toFloat() / Segmentador.ANCHO, masH.toFloat() / Segmentador.ALTO)
        }
        caja(pCaja4, momA, momB, 1f / w, 0f)
        caja(pCaja4, momB, momA, 0f, 1f / h)
        pasadaGuiado(pCoef, coefA, momA.tex) { q -> GLES20.glUniform1f(GLES20.glGetUniformLocation(q, "uEps"), ajustes.eps) }
        caja(pCaja1, coefA, coefB, 1f / w, 0f)
        caja(pCaja1, coefB, coefA, 0f, 1f / h)
        // que ninguna textura de las de ida y vuelta se quede enlazada mientras se escribe en ella
        for (i in 3 downTo 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, 0)
        }
    }

    /** Una pasada del filtro guiado: [entradas] en las unidades 0.. («uT0»..), escribe en [destino]. */
    private fun pasadaGuiado(p: Int, destino: Mrt, entradas: IntArray, uniformes: (Int) -> Unit) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, destino.fbo)
        GLES20.glViewport(0, 0, destino.w, destino.h)
        GLES20.glUseProgram(p)
        for (i in entradas.indices) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + i)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, entradas[i])
            GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "uT$i"), i)
        }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uVoltear"), 1f)
        uniformes(p)
        val a = GLES20.glGetAttribLocation(p, "aPos")
        GLES20.glEnableVertexAttribArray(a)
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, posiciones)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** Con [AjustesFondo.medir]: espera a la GPU y apunta lo que tardó desde la marca anterior en el tramo [i]. */
    private fun marca(i: Int) {
        if (!ajustes.medir) return
        GLES20.glFinish()
        val t = SystemClock.elapsedRealtimeNanos()
        gpuNs[i] += t - marcaNs
        marcaNs = t
    }

    /**
     * La persona de mentira ([Efectos.prueba]): cabeza y hombros que van de un lado a otro (10 s) y se acercan y
     * alejan (17 s), dentro de la zona de la salida en los 256x144. Solo para probar sin nadie delante.
     */
    private fun personaFalsa(t: Float) {
        val dos = 2f * Math.PI.toFloat()
        val cu = 0.5f + 0.2f * kotlin.math.sin(dos * t / 10f)
        val s = 1f + 0.3f * kotlin.math.sin(dos * t / 17f)
        val asp = ancho.toFloat() / alto
        val hr = 0.13f * s; val hv = 0.42f - 0.10f * s
        val w = Segmentador.ANCHO
        for (y in 0 until Segmentador.ALTO) for (x in 0 until w) {
            val dentro = x in masX until masX + masW && y in masY until masY + masH
            var v = 0
            if (dentro) {
                val u = (x - masX + 0.5f) / masW; val vv = (y - masY + 0.5f) / masH
                val du = (u - cu) * asp
                val cabeza = du * du + (vv - hv) * (vv - hv) < hr * hr
                val bu = (u - cu) / (0.25f * s); val bv = (vv - 1.05f) / (0.55f - 0.10f * s)
                if (cabeza || bu * bu + bv * bv < 1f) v = 255
            }
            falsa.put(y * w + x, v.toByte())
        }
        falsa.rewind()
    }

    private fun subirMascara(b: ByteBuffer) {
        b.rewind()
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, texMascara)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
        GLES20.glTexSubImage2D(GLES20.GL_TEXTURE_2D, 0, 0, 0, Segmentador.ANCHO, Segmentador.ALTO,
            GLES20.GL_LUMINANCE, GLES20.GL_UNSIGNED_BYTE, b)
    }

    private fun pasada2D(p: Int, origen: Capa, voltear: Float, uniformes: (Int) -> Unit) {
        GLES20.glUseProgram(p)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, origen.tex)
        GLES20.glUniform1i(GLES20.glGetUniformLocation(p, "uTex"), 0)
        GLES20.glUniform1f(GLES20.glGetUniformLocation(p, "uVoltear"), voltear)
        uniformes(p)
        val a = GLES20.glGetAttribLocation(p, "aPos")
        GLES20.glEnableVertexAttribArray(a)
        GLES20.glVertexAttribPointer(a, 2, GLES20.GL_FLOAT, false, 0, posiciones)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
    }

    /** [pasadas]: hasta acabar las pasadas del fondo (con la lectura para el recorte); [ns]: el cuadro entero (con la entrega al codificador). */
    private fun contar(pasadas: Long, ns: Long) {
        val ahora = SystemClock.elapsedRealtime()
        if (tramoDesde == 0L) tramoDesde = ahora
        tramoN++; tramoNs += ns; tramoPasadas += pasadas; if (ns > tramoMax) tramoMax = ns
        if (ahora - tramoDesde >= 5000) {
            Log.i(TAG, "dibujo con fondo: %.1f cuadros/s, %.2f ms de media (máx %.1f; pasadas del fondo %.2f, de ellas lectura %.2f)".format(
                tramoN * 1000f / (ahora - tramoDesde), tramoNs / 1e6 / tramoN, tramoMax / 1e6, tramoPasadas / 1e6 / tramoN,
                tramoLectura / 1e6 / tramoN))
            enc?.let { e ->
                Log.i(TAG, "encuadre: zoom %.2f, centro (%.2f, %.2f); cara %s (%.2f, %.2f, radio %.2f); %d máscaras, %d con persona".format(
                    e.z, e.cx, e.cy, if (e.hayCara) "sí" else "no", e.caraX, e.caraY, e.caraR, e.mascaras, e.conPersona))
            }
            if (ajustes.medir) {
                Log.i(TAG, ("GPU por cuadro (con glFinish): lectura y copia %.2f, reducir %.2f, filtro guiado %.2f " +
                    "(%d veces; %.2f cada una), ${if (fondo == "habitacion") "sala 3D" else "desenfoque"} %.2f, pasada final %.2f ms").format(
                    gpuNs[0] / 1e6 / tramoN, gpuNs[1] / 1e6 / tramoN, gpuNs[2] / 1e6 / tramoN, tramoGuiado,
                    if (tramoGuiado > 0) gpuNs[2] / 1e6 / tramoGuiado else 0.0, gpuNs[3] / 1e6 / tramoN, gpuNs[4] / 1e6 / tramoN))
            }
            gpuNs.fill(0L); tramoGuiado = 0
            tramoDesde = ahora; tramoN = 0; tramoNs = 0; tramoMax = 0; tramoPasadas = 0; tramoLectura = 0
        }
    }

    /**
     * Coordenadas de textura (antes de la matriz de SurfaceTexture) de las 4 esquinas de la salida, en el orden de
     * [posiciones]: abajo-izquierda, abajo-derecha, arriba-izquierda, arriba-derecha. Se trabaja en píxeles con el
     * eje y hacia abajo y al final se pasa a [0,1] con y hacia arriba (lo que espera la matriz).
     */
    private fun esquinas(buf: FloatBuffer, ex: Float, ey: Float, ew: Float, eh: Float) {
        // la imagen «derecha en vertical»: el búfer apaisado de la cámara, girado (ancho y alto cambiados)
        val ws = camara.height.toFloat(); val hs = camara.width.toFloat()
        val g = ((giro % 360) + 360) % 360
        val rw = if (g == 90 || g == 270) hs else ws
        val rh = if (g == 90 || g == 270) ws else hs
        val k = maxOf(ancho / rw, alto / rh)
        // con el encuadre ([ex],[ey] [ew]x[eh], fracciones de la salida entera), las esquinas de lo que se enseña
        for (i in 0 until 4) {
            // en el orden de [posiciones]: abajo-izquierda, abajo-derecha, arriba-izquierda, arriba-derecha
            var xo = (if (i % 2 == 0) ex else ex + ew) * ancho
            val yo = (if (i < 2) ey + eh else ey) * alto
            if (espejo) xo = ancho - xo
            val xr = rw / 2 + (xo - ancho / 2f) / k
            val yr = rh / 2 + (yo - alto / 2f) / k
            var xs: Float; val ys: Float
            when (g) {
                90 -> { xs = yr; ys = hs - xr }
                180 -> { xs = ws - xr; ys = hs - yr }
                270 -> { xs = ws - yr; ys = xr }
                else -> { xs = xr; ys = yr }
            }
            if (frontal) xs = ws - xs   // la delantera llega en espejo (como en la vista previa): se deshace
            buf.put(i * 2, xs / ws)
            buf.put(i * 2 + 1, 1f - ys / hs)
        }
    }

    /** Suelta EGL y la textura (en su hilo) y acaba el hilo. Llamar con la cámara ya cerrada. */
    fun cerrar() {
        val hecho = CountDownLatch(1)
        manejador.post {
            runCatching { textura.setOnFrameAvailableListener(null) }
            runCatching { entrada.release() }
            runCatching { textura.release() }
            if (dpy != EGL14.EGL_NO_DISPLAY) {
                EGL14.eglMakeCurrent(dpy, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_SURFACE, EGL14.EGL_NO_CONTEXT)
                if (sup != EGL14.EGL_NO_SURFACE) EGL14.eglDestroySurface(dpy, sup)
                if (ctx != EGL14.EGL_NO_CONTEXT) EGL14.eglDestroyContext(dpy, ctx)   // con él, sus texturas y framebuffers
                EGL14.eglReleaseThread()
                EGL14.eglTerminate(dpy)
            }
            sup = EGL14.EGL_NO_SURFACE; ctx = EGL14.EGL_NO_CONTEXT; dpy = EGL14.EGL_NO_DISPLAY
            hecho.countDown()
        }
        hecho.await(3, TimeUnit.SECONDS)
        hilo.quitSafely()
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

    private fun floatBuffer(v: FloatArray): FloatBuffer =
        ByteBuffer.allocateDirect(v.size * 4).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(v); position(0) }
}
