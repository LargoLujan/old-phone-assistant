# Genera el icono de la app «Mando»: una gráfica que se dispara hacia la singularidad.
# Saca a la vez la vista previa (SVG dentro de un HTML) y los vectores de Android, con la misma geometría.
# Lienzo de icono adaptativo: 108 x 108; se ve el centro de 72 x 72 y la zona segura es un círculo de radio 33.
import math
import os
import sys

SALIDA = sys.argv[1] if len(sys.argv) > 1 else os.path.dirname(os.path.abspath(__file__))

# --- geometría ---
X0, BASE = 32.0, 77.0          # eje vertical y línea base
EJE_ARRIBA, EJE_DCHA = 35.0, 78.0
XA = 69.0                      # asíntota (la singularidad)
XC = X0 + 3.5                  # donde empieza la curva (sin pisar el eje)
Y_TOPE = 31.0
# altura sobre la base: h = A / (XA - x) + B, con 4 al empezar y 44 a 2 de la asíntota
A = 40.0 / (1 / 2.0 - 1 / (XA - XC))
B = 4.0 - A / (XA - XC)


def altura(x):
    return A / (XA - x) + B


x_fin = XA - A / (BASE - Y_TOPE - B)
d0, d1 = XA - XC, XA - x_fin
puntos = []
N = 70
for i in range(N + 1):
    t = i / N
    d = d0 * (d1 / d0) ** t          # más puntos cerca de la asíntota
    x = XA - d
    puntos.append((round(x, 2), round(BASE - altura(x), 2)))
PUNTA = puntos[-1]

curva = "M" + " L".join(f"{x},{y}" for x, y in puntos)
area = curva + f" L{PUNTA[0]},{BASE} L{puntos[0][0]},{BASE} Z"
ejes = f"M{X0},{EJE_ARRIBA} L{X0},{BASE} L{EJE_DCHA},{BASE}"
# la asíntota a trazos (VectorDrawable no tiene trazos discontinuos: cada trozo es un segmento)
trozos = []
y = Y_TOPE + 1
while y < BASE - 2:
    trozos.append(f"M{XA},{round(y, 1)} L{XA},{round(min(y + 3.2, BASE - 2), 1)}")
    y += 6.0
asintota = " ".join(trozos)
rejilla = " ".join([f"M18,{v} L90,{v}" for v in (40, 52, 64)] + [f"M{v},18 L{v},90" for v in (43, 55)])
px, py = PUNTA
destello = (f"M{px},{py - 7.5} L{px + 1.3},{py - 1.3} L{px + 7.5},{py} L{px + 1.3},{py + 1.3} "
            f"L{px},{py + 7.5} L{px - 1.3},{py + 1.3} L{px - 7.5},{py} L{px - 1.3},{py - 1.3} Z")

# --- colores (los de la app: Tema en Iconos.kt) ---
VIOLETA, CIAN, CIAN_CLARO, BLANCO = "#8B5CF6", "#22D3EE", "#A5F3FC", "#F0FDFF"


CONTADOR = [0]


def svg(mascara=None, tam=216):
    CONTADOR[0] += 1
    m = f"m{CONTADOR[0]}"
    clip = ""
    attr = ""
    if mascara == "circulo":
        clip = f'<clipPath id="{m}"><circle cx="54" cy="54" r="36"/></clipPath>'
        attr = f'clip-path="url(#{m})"'
    elif mascara == "squircle":
        clip = f'<clipPath id="{m}"><rect x="18" y="18" width="72" height="72" rx="24"/></clipPath>'
        attr = f'clip-path="url(#{m})"'
    caja = "18 18 72 72" if mascara else "0 0 108 108"
    return f'''<svg xmlns="http://www.w3.org/2000/svg" width="{tam}" height="{tam}" viewBox="{caja}">
<defs>{clip}
<radialGradient id="fondo" gradientUnits="userSpaceOnUse" cx="70" cy="30" r="82">
 <stop offset="0" stop-color="#1E3A5F"/><stop offset="0.5" stop-color="#0B1220"/><stop offset="1" stop-color="#060A14"/></radialGradient>
<linearGradient id="trazo" gradientUnits="userSpaceOnUse" x1="{X0}" y1="0" x2="{px}" y2="0">
 <stop offset="0" stop-color="{VIOLETA}"/><stop offset="0.7" stop-color="{CIAN}"/><stop offset="1" stop-color="{BLANCO}"/></linearGradient>
<linearGradient id="area" gradientUnits="userSpaceOnUse" x1="0" y1="{py}" x2="0" y2="{BASE}">
 <stop offset="0" stop-color="{CIAN}" stop-opacity="0.45"/><stop offset="1" stop-color="{VIOLETA}" stop-opacity="0"/></linearGradient>
<radialGradient id="halo" gradientUnits="userSpaceOnUse" cx="{px}" cy="{py}" r="13">
 <stop offset="0" stop-color="{CIAN}" stop-opacity="0.85"/><stop offset="1" stop-color="{CIAN}" stop-opacity="0"/></radialGradient>
</defs>
<g {attr}>
<rect width="108" height="108" fill="url(#fondo)"/>
<path d="{rejilla}" stroke="{CIAN}" stroke-opacity="0.09" stroke-width="0.6" fill="none"/>
<path d="{area}" fill="url(#area)"/>
<path d="{ejes}" stroke="{CIAN_CLARO}" stroke-opacity="0.55" stroke-width="2.2" fill="none" stroke-linecap="round" stroke-linejoin="round"/>
<path d="{asintota}" stroke="{CIAN_CLARO}" stroke-opacity="0.45" stroke-width="1.4" fill="none" stroke-linecap="round"/>
<path d="{curva}" stroke="{CIAN}" stroke-opacity="0.2" stroke-width="8" fill="none" stroke-linecap="round" stroke-linejoin="round"/>
<path d="{curva}" stroke="url(#trazo)" stroke-width="4" fill="none" stroke-linecap="round" stroke-linejoin="round"/>
<circle cx="{px}" cy="{py}" r="13" fill="url(#halo)"/>
<path d="{destello}" fill="{BLANCO}"/>
<circle cx="{px}" cy="{py}" r="2.4" fill="#FFFFFF"/>
</g></svg>'''


def color(hexa, alfa=1.0):
    return "#%02X%s" % (round(alfa * 255), hexa[1:])


CAB = ('<vector xmlns:android="http://schemas.android.com/apk/res/android"\n'
       '    xmlns:aapt="http://schemas.android.com/aapt"\n'
       '    android:width="108dp" android:height="108dp"\n'
       '    android:viewportWidth="108" android:viewportHeight="108">\n')

fondo_xml = CAB + f'''    <!-- Fondo del icono de Mando: el azul noche de la app con un brillo arriba a la derecha y una rejilla tenue. -->
    <path android:pathData="M0,0 L108,0 L108,108 L0,108 Z">
        <aapt:attr name="android:fillColor">
            <gradient android:type="radial" android:centerX="70" android:centerY="30" android:gradientRadius="82">
                <item android:offset="0" android:color="#FF1E3A5F" />
                <item android:offset="0.5" android:color="#FF0B1220" />
                <item android:offset="1" android:color="#FF060A14" />
            </gradient>
        </aapt:attr>
    </path>
    <path android:pathData="{rejilla}" android:strokeColor="{color(CIAN, 0.09)}" android:strokeWidth="0.6" />
</vector>
'''

frente_xml = CAB + f'''    <!-- Icono de Mando: una gráfica que se dispara hacia la singularidad (la asíntota a trazos), con un destello
         en la punta. Generado por generar_icono.py, con la misma geometría que la vista previa. -->
    <path android:pathData="{area}">
        <aapt:attr name="android:fillColor">
            <gradient android:type="linear" android:startX="0" android:startY="{py}" android:endX="0" android:endY="{BASE}">
                <item android:offset="0" android:color="{color(CIAN, 0.45)}" />
                <item android:offset="1" android:color="{color(VIOLETA, 0)}" />
            </gradient>
        </aapt:attr>
    </path>
    <path android:pathData="{ejes}" android:strokeColor="{color(CIAN_CLARO, 0.55)}" android:strokeWidth="2.2"
        android:strokeLineCap="round" android:strokeLineJoin="round" />
    <path android:pathData="{asintota}" android:strokeColor="{color(CIAN_CLARO, 0.45)}" android:strokeWidth="1.4"
        android:strokeLineCap="round" />
    <path android:pathData="{curva}" android:strokeColor="{color(CIAN, 0.2)}" android:strokeWidth="8"
        android:strokeLineCap="round" android:strokeLineJoin="round" />
    <path android:pathData="{curva}" android:strokeWidth="4" android:strokeLineCap="round" android:strokeLineJoin="round">
        <aapt:attr name="android:strokeColor">
            <gradient android:type="linear" android:startX="{X0}" android:startY="0" android:endX="{px}" android:endY="0">
                <item android:offset="0" android:color="#FF8B5CF6" />
                <item android:offset="0.7" android:color="#FF22D3EE" />
                <item android:offset="1" android:color="#FFF0FDFF" />
            </gradient>
        </aapt:attr>
    </path>
    <path android:pathData="M{px - 13},{py} A13,13 0 1,0 {px + 13},{py} A13,13 0 1,0 {px - 13},{py} Z">
        <aapt:attr name="android:fillColor">
            <gradient android:type="radial" android:centerX="{px}" android:centerY="{py}" android:gradientRadius="13">
                <item android:offset="0" android:color="{color(CIAN, 0.85)}" />
                <item android:offset="1" android:color="{color(CIAN, 0)}" />
            </gradient>
        </aapt:attr>
    </path>
    <path android:pathData="{destello}" android:fillColor="#FFF0FDFF" />
    <path android:pathData="M{px - 2.4},{py} A2.4,2.4 0 1,0 {px + 2.4},{py} A2.4,2.4 0 1,0 {px - 2.4},{py} Z"
        android:fillColor="#FFFFFFFF" />
</vector>
'''

mono_xml = CAB + f'''    <!-- Versión de un solo color (iconos temáticos de Android 13 en adelante). -->
    <path android:pathData="{ejes}" android:strokeColor="#FF000000" android:strokeWidth="2.6"
        android:strokeLineCap="round" android:strokeLineJoin="round" />
    <path android:pathData="{asintota}" android:strokeColor="#FF000000" android:strokeWidth="1.6" android:strokeLineCap="round" />
    <path android:pathData="{curva}" android:strokeColor="#FF000000" android:strokeWidth="4.6"
        android:strokeLineCap="round" android:strokeLineJoin="round" />
    <path android:pathData="{destello}" android:fillColor="#FF000000" />
</vector>
'''

adaptativo = '''<?xml version="1.0" encoding="utf-8"?>
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
    <background android:drawable="@drawable/ic_launcher_background" />
    <foreground android:drawable="@drawable/ic_launcher_foreground" />
    <monochrome android:drawable="@drawable/ic_launcher_monochrome" />
</adaptive-icon>
'''

html = f'''<!DOCTYPE html><html><head><meta charset="utf-8"><style>
body{{margin:0;background:#1a1f2b;font-family:Segoe UI,sans-serif;color:#cbd5e1}}
.f{{display:flex;gap:44px;align-items:flex-end;padding:36px 40px 18px}}
.c{{text-align:center;font-size:15px}} .c svg{{display:block;margin-bottom:10px;filter:drop-shadow(0 6px 14px #0009)}}
.claro{{background:#e8edf3;color:#334155}}
</style></head><body>
<div class="f"><div class="c">{svg("squircle", 216)}Samsung (One UI)</div><div class="c">{svg("circulo", 216)}Redondo</div>
<div class="c">{svg("squircle", 96)}En la rejilla</div><div class="c">{svg("squircle", 56)}Pequeño</div>
<div class="c">{svg(None, 216)}Lienzo entero (108)</div></div>
<div class="f claro"><div class="c">{svg("squircle", 120)}Fondo claro</div><div class="c">{svg("circulo", 72)}</div></div>
</body></html>'''

os.makedirs(os.path.join(SALIDA, "res", "drawable"), exist_ok=True)
os.makedirs(os.path.join(SALIDA, "res", "mipmap-anydpi-v26"), exist_ok=True)
for nombre, texto in (("res/drawable/ic_launcher_background.xml", fondo_xml),
                      ("res/drawable/ic_launcher_foreground.xml", frente_xml),
                      ("res/drawable/ic_launcher_monochrome.xml", mono_xml),
                      ("res/mipmap-anydpi-v26/ic_launcher.xml", adaptativo),
                      ("res/mipmap-anydpi-v26/ic_launcher_round.xml", adaptativo),
                      ("vista_previa.html", html)):
    with open(os.path.join(SALIDA, nombre), "w", encoding="utf-8", newline="\n") as f:
        f.write(texto if nombre.endswith(".html") or texto.startswith("<?xml") else '<?xml version="1.0" encoding="utf-8"?>\n' + texto)

# comprobación: todo lo importante dentro de la zona visible (círculo de radio 36) y casi todo en la segura (33)
lejos = max(math.dist((54, 54), p) for p in puntos + [(X0, EJE_ARRIBA), (EJE_DCHA, BASE), (X0, BASE), (PUNTA[0], PUNTA[1] - 7.5)])
print(f"punta {PUNTA}, distancia máxima al centro {lejos:.1f} (visible 36, segura 33)")
