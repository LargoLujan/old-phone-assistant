#!/usr/bin/env python3
"""
Asistente Note 10+: arranca con Windows y vigila el cable USB.

Al conectar el Note 10+:
  1. En el móvil sale un aviso y se abre una página con el botón «Usar como webcam».
  2. Copia solas al Escritorio («Fotos Note 10+») las fotos y vídeos nuevos, sin tocar el móvil.
Con «Usar como webcam», Windows ve una cámara nativa «Note 10+» (Teams, la app Cámara, el navegador…).
La cámara del móvil solo se enciende mientras alguna aplicación la está mirando, al tamaño que pida
(hasta 4K a 30 fps). Al desconectar el cable, la cámara desaparece de Windows.

La página se sirve solo en 127.0.0.1:8797 y llega al móvil por el propio cable (adb reverse):
no usa la WiFi ni abre nada en el cortafuegos.

Uso:  pythonw asistente_note10.py       (lo lanza el acceso directo de Inicio)
      python  asistente_note10.py --consola   (con mensajes en pantalla, para pruebas)
"""
from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import json
import os
import re
import secrets
import shlex
import socket
import subprocess
import sys
import threading
import time
import traceback
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

CARPETA = Path(__file__).resolve().parent
sys.path.insert(0, str(CARPETA / "webcam"))
sys.path.insert(0, str(CARPETA / "fotos"))

import webcam_note as wn  # noqa: E402
import copiar_fotos as cf  # noqa: E402
from camara_nativa import CamaraNativa  # noqa: E402

VERSION = "1.4.3"
PUERTO = 8797
CONTROL = Path(os.environ.get("ProgramFiles", r"C:\Program Files")) / "Note10Cam" / "note10cam.exe"
REGISTRO = CARPETA / "asistente.log"
AJUSTES = CARPETA / "asistente_ajustes.json"
SIN_VENTANA = 0x08000000
ETIQUETA_AVISO = "note10"
ETIQUETA_FOTOS = "note10fotos"
PUERTO_ADB_WIFI = 5555    # depuración por WiFi del Note (activada con `adb tcpip 5555`)
GRACIA = 120             # s que la cámara sigue en Windows tras un corte del cable, esperando al móvil
CONGELAR_TRAS = 0.8      # s sin cuadros del móvil antes de enseñar la imagen congelada
FOTOS_ESTABLE = 20       # s de conexión estable antes de buscar fotos nuevas
FOTOS_CADA = 15 * 60     # no se vuelven a buscar si la última búsqueda buena fue hace menos

# Lentes del Note 10+ y los tamaños de vídeo que sirven (de `webcam_note.py --listar`, 7-12-2026). Por encima
# de 4K el móvil los anuncia (12 MP la principal, 16 MP el gran angular) pero sus codificadores H.264 y HEVC
# fallan: el máximo real es 3840x2160 a 30 fps en las tres.
# «sensor»: cómo está montado el sensor de cada cámara (android.sensor.orientation, de dumpsys media.camera).
LENTES = {
    "back": {"id": 0, "nombre": "principal", "sensor": 90, "frontal": False,
             "tamanos": [(3840, 2160), (1920, 1440), (1920, 1080), (1440, 1080), (1280, 720), (960, 720), (640, 480)]},
    "wide": {"id": 2, "nombre": "gran angular", "sensor": 90, "frontal": False,
             "tamanos": [(3840, 2160), (1920, 1440), (1920, 1080), (1440, 1080), (1280, 720), (960, 720), (640, 480)]},
    "front": {"id": 1, "nombre": "delantera", "sensor": 270, "frontal": True,
              "tamanos": [(3840, 2160), (1920, 1440), (1920, 1080), (1440, 1080), (1280, 720), (960, 720), (640, 480)]},
}


def elegir_captura(lente: str, ancho: int, alto: int) -> tuple[int, int]:
    """Tamaño al que se enciende la cámara del móvil para lo que pide la aplicación: la misma proporción y
    lo más pequeño que no sea menor (el portátil lo reduce después); si no hay, lo más grande de esa forma."""
    tamanos = LENTES.get(lente, LENTES["back"])["tamanos"]
    misma = [t for t in tamanos if abs(t[0] * alto - t[1] * ancho) <= 0.02 * ancho * t[1]]
    if not misma:
        return min(tamanos, key=lambda t: abs(t[0] * t[1] - ancho * alto))
    mayores = [t for t in misma if t[0] >= ancho and t[1] >= alto]
    return min(mayores, key=lambda t: t[0] * t[1]) if mayores else max(misma, key=lambda t: t[0] * t[1])


# Surface.ROTATION_x (lo que da Android: 1 = móvil girado a la izquierda) → grados que está girado el móvil en
# el sentido del reloj.
ROTACION_GRADOS = {0: 0, 1: 270, 2: 180, 3: 90}
ESTABLE_GIRO = 0.8     # s que la orientación nueva tiene que mantenerse antes de girar la imagen
CAMBIO_POSTURA = 4.0   # s quieta en la postura nueva antes de cambiar el tamaño de captura (rehacer la sesión)
# Calidad según la WiFi (nivel 0 normal, 1 menos Mbit/s, 2 captura de 720p y 3 Mbit/s). Se baja si llegan
# menos de BAJAR_FPS cuadros por segundo y se sube tras SUBIR_TRAS s seguidos a SUBIR_FPS o más.
BAJAR_FPS, SUBIR_FPS, SUBIR_TRAS = 12, 26, 45


def giro_imagen(lente: str, rotacion: int) -> int:
    """Grados (en el sentido del reloj) que hay que girar la imagen de la lente para que salga derecha, según
    cómo esté el móvil. Fórmula de Android (CaptureRequest.JPEG_ORIENTATION): trasera = sensor + giro del
    móvil, delantera = sensor - giro. Comprobado el 7-12-2026 con la principal en vertical (90) y apaisada con
    ROTATION_90 (0; con el signo al revés salía boca abajo)."""
    datos = LENTES.get(lente, LENTES["back"])
    g = ROTACION_GRADOS.get(rotacion, 0)
    return (datos["sensor"] - g) % 360 if datos["frontal"] else (datos["sensor"] + g) % 360


# Modo rápido (cámara de alta velocidad, medido el 7-12-2026): el móvil graba a 120 fps y codifica 60.
# Trasera principal solo a 1280x720 (o 960x540); delantera hasta 1920x1080. El gran angular no tiene.
# Con poca luz sale bastante más oscuro (exposición de 1/120 s como mucho).
RAPIDA = {"back": [(1280, 720), (960, 540)], "front": [(1920, 1080), (1280, 720)]}


def elegir_modo(lente: str, ancho: int, alto: int, fps: int = 30,
                permitir_rapida: bool = True, vertical: bool = False) -> tuple[int, int, bool]:
    """(ancho, alto, rápida) con que se enciende la cámara del móvil. Si la aplicación pide 50 fps o más, el
    modo de 60 fps está encendido y la lente lo tiene, se usa el rápido (lo más pequeño que no sea menor; si no
    hay, lo más grande). Si no, la máxima calidad a 30 fps (la cámara de Windows repite cada cuadro).
    Con el móvil en vertical la imagen se gira y se recorta su franja central, que mide el ALTO del cuadro del
    móvil: hace falta que ese alto llegue al ancho pedido (para 1080p, grabar en 4K), y siempre a 30 fps."""
    if vertical:
        tamanos = LENTES.get(lente, LENTES["back"])["tamanos"]
        altos = [t for t in tamanos if t[1] >= ancho]
        t = min(altos, key=lambda t: t[0] * t[1]) if altos else max(tamanos, key=lambda t: t[0] * t[1])
        return t[0], t[1], False
    if fps >= 50 and permitir_rapida and lente in RAPIDA:
        tamanos = RAPIDA[lente]
        mayores = [t for t in tamanos if t[0] >= ancho and t[1] >= alto]
        t = min(mayores, key=lambda t: t[0] * t[1]) if mayores else max(tamanos, key=lambda t: t[0] * t[1])
        return t[0], t[1], True
    return (*elegir_captura(lente, ancho, alto), False)


def franja_vertical(cw: int, ch: int, ancho: int, alto: int) -> tuple[int, int, int, int]:
    """(ancho, alto, x, y) de la franja central del cuadro del móvil que, girada, llena la imagen pedida
    (ancho x alto) cuando el móvil está en vertical. Ancho múltiplo de 16 para el codificador."""
    sw = min(cw, ((ch * alto + ancho - 1) // ancho + 15) // 16 * 16)
    return sw, ch, (cw - sw) // 4 * 2, 0


def bitrate_vertical(sw: int, sh: int) -> int:
    """Mbit/s para la franja vertical: la misma densidad que el 1080p a 16 Mbit/s (~7,7 por megapíxel)."""
    return max(4, min(20, round(sw * sh * 7.7 / 1_000_000)))


def bitrate_para(ancho: int, alto: int, rapida: bool = False) -> int:
    """Mbit/s para el vídeo del móvil según los píxeles (por cable sobra; por la WiFi de casa 45 van bien)."""
    px = ancho * alto
    if rapida:  # 60 fps: el doble de cuadros
        return 32 if px > 1_000_000 else 24
    return 16 if px <= 2_100_000 else 50

_k32 = ctypes.WinDLL("kernel32", use_last_error=True)
_k32.CreateMutexW.restype = wt.HANDLE
_k32.CreateMutexW.argtypes = [ctypes.c_void_p, wt.BOOL, wt.LPCWSTR]
_k32.OpenEventW.restype = wt.HANDLE
_k32.OpenEventW.argtypes = [wt.DWORD, wt.BOOL, wt.LPCWSTR]
_k32.SetEvent.argtypes = [wt.HANDLE]
_k32.CloseHandle.argtypes = [wt.HANDLE]

_lock_log = threading.Lock()
_CONSOLA = "--consola" in sys.argv


def log(mensaje: str) -> None:
    linea = f"[{time.strftime('%Y-%m-%d %H:%M:%S')}] {mensaje}"
    with _lock_log:
        if _CONSOLA:
            try:
                print(linea, flush=True)
            except (OSError, ValueError):
                pass
        try:
            if REGISTRO.exists() and REGISTRO.stat().st_size > 2 * 1024 * 1024:
                REGISTRO.replace(REGISTRO.with_suffix(".log.1"))
            with open(REGISTRO, "a", encoding="utf-8") as f:
                f.write(linea + "\n")
        except OSError:
            pass


# Los módulos de la webcam y de las fotos escriben en este mismo registro
wn.log = log
cf.log = log


def adb_shell(*partes: str, timeout: float = 20.0) -> subprocess.CompletedProcess:
    return wn.adb("shell", " ".join(shlex.quote(p) for p in partes), timeout=timeout)


# --------------------------------------------------------------------------
# Ajustes (cámara, girar, espejo y la clave de la página)
# --------------------------------------------------------------------------
class Ajustes:
    def __init__(self) -> None:
        self.datos = {"camara": "back", "girar": 0, "espejo": False, "clave": secrets.token_urlsafe(18),
                      "ip_movil": "", "serie_movil": "", "fps60": False,
                      "giro_auto": True}
        try:
            self.datos.update(json.loads(AJUSTES.read_text(encoding="utf-8")))
        except (OSError, ValueError):
            pass
        self.guardar()

    def __getitem__(self, k):
        return self.datos[k]

    def cambiar(self, **valores) -> None:
        self.datos.update(valores)
        self.guardar()

    def guardar(self) -> None:
        try:
            AJUSTES.write_text(json.dumps(self.datos, indent=1), encoding="utf-8")
        except OSError as e:
            log(f"No pude guardar los ajustes: {e}")


# --------------------------------------------------------------------------
# La webcam: cámara virtual de Windows + cámara del móvil bajo demanda
# --------------------------------------------------------------------------
class Orientacion:
    """Cómo está el móvil (vertical, apaisado…), leído mientras la cámara está en uso: la orientación que
    calcula Android para girar la pantalla (mProposedRotation), que existe aunque el giro automático esté
    bloqueado. Solo se actualiza con la pantalla del móvil encendida; con ella apagada se queda la última."""
    BUSCAR = "dumpsys window | grep -m1 -o 'mProposedRotation=[A-Z_0-9-]*'"

    def __init__(self) -> None:
        self.rotacion: int | None = None   # 0-3 como Surface.ROTATION_x
        self.desde = 0.0                   # cuándo cambió por última vez
        self._p: subprocess.Popen | None = None

    def _anotar(self, linea: str) -> None:
        m = re.search(r"ROTATION_(\d+)", linea)
        if m:  # boca arriba sobre la mesa no hay propuesta: se queda la última
            r = int(m.group(1)) // 90
            if r != self.rotacion:
                self.rotacion, self.desde = r, time.monotonic()

    def leer_ya(self) -> None:
        try:
            self._anotar(adb_shell("sh", "-c", self.BUSCAR, timeout=4).stdout)
        except Exception:
            pass

    def iniciar(self) -> None:
        """Una orden que se queda leyendo en el móvil cada segundo (si se corta, se vuelve a lanzar)."""
        if self._p and self._p.poll() is None:
            return
        self._p = subprocess.Popen([str(wn.ADB), "shell", f"while true; do {self.BUSCAR}; sleep 1; done"],
                                   stdout=subprocess.PIPE, stderr=subprocess.DEVNULL, text=True,
                                   encoding="utf-8", errors="replace", creationflags=SIN_VENTANA)
        threading.Thread(target=self._leer, args=(self._p,), daemon=True, name="orientacion").start()

    def _leer(self, p: subprocess.Popen) -> None:
        for linea in p.stdout:
            self._anotar(linea)

    def parar(self) -> None:
        p, self._p = self._p, None
        if p and p.poll() is None:
            p.kill()


class Webcam:
    def __init__(self, ajustes: Ajustes) -> None:
        self.ajustes = ajustes
        self.proceso: subprocess.Popen | None = None
        self.estado = "apagada"      # apagada | arrancando | lista | en_uso | error
        self.detalle = ""
        self.pedido: dict = {}
        self.modo = ""               # cómo graba el móvil ahora (para la página)
        self.orientacion = Orientacion()
        self.giro = 0                # grados que se gira la imagen ahora (0, 90, 180 o 270)
        self.nivel = 0               # calidad según la WiFi: 0 normal, 1 y 2 rebajada
        self.por_wifi = False        # el vídeo va por la WiFi (no por el cable): Mbit/s con tope
        self._cuadros = 0            # cuadros reales entregados (para medir si la WiFi da)
        self._texto_congelado = "Reconectando cámara…"
        self._parar = threading.Event()
        self._hilo: threading.Thread | None = None
        self._lock = threading.Lock()
        self._reiniciar = threading.Event()

    @staticmethod
    def instalada() -> bool:
        return CONTROL.exists()

    def encendida(self) -> bool:
        return self.proceso is not None and self.proceso.poll() is None

    def usar(self) -> str:
        with self._lock:
            if self.proceso and self.proceso.poll() is None:
                return "ya estaba"
            if not self.instalada():
                self.estado, self.detalle = "error", "La cámara nativa aún no está instalada en Windows."
                return self.detalle
            self.estado, self.detalle = "arrancando", ""
            self.proceso = subprocess.Popen([str(CONTROL), "sesion", "--padre", str(os.getpid())],
                                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                                            creationflags=SIN_VENTANA)
            linea: list[bytes] = []
            lector = threading.Thread(target=lambda: linea.append(self.proceso.stdout.readline()), daemon=True)
            lector.start()
            lector.join(20)
            primera = linea[0].decode("utf-8", errors="replace").strip() if linea else ""
            if not primera.startswith("OK"):
                try:
                    self.proceso.wait(5)
                except subprocess.TimeoutExpired:
                    self.proceso.kill()
                self.estado, self.detalle = "error", f"Windows no creó la cámara: {primera or 'sin respuesta'}"
                log(self.detalle)
                self.proceso = None
                return self.detalle
            threading.Thread(target=self._mensajes_control, daemon=True).start()
            log("Cámara «Note 10+» presente en Windows.")
            self.estado = "lista"
            self._parar.clear()
            self._hilo = threading.Thread(target=self._bucle, daemon=True, name="webcam")
            self._hilo.start()
            return "ok"

    def _mensajes_control(self) -> None:
        p = self.proceso
        if p and p.stdout:
            for linea in p.stdout:
                log(f"note10cam: {linea.decode('utf-8', errors='replace').strip()}")

    def dejar(self) -> None:
        with self._lock:
            self._parar.set()
            if self._hilo:
                self._hilo.join(15)
                self._hilo = None
            p, self.proceso = self.proceso, None
            if p and p.poll() is None:
                h = _k32.OpenEventW(0x0002, False, "Local\\Note10Cam_Salir")  # EVENT_MODIFY_STATE
                if h:
                    _k32.SetEvent(h)
                    _k32.CloseHandle(h)
                try:
                    p.wait(8)
                except subprocess.TimeoutExpired:
                    p.kill()
                log("Cámara «Note 10+» quitada de Windows.")
            self.estado, self.detalle, self.pedido = "apagada", "", {}

    def reiniciar_movil(self) -> None:
        """Tras cambiar de cámara (trasera/delantera): rehace la sesión del móvil."""
        self._reiniciar.set()

    def _lente(self) -> str:
        return self.ajustes["camara"] if self.ajustes["camara"] in LENTES else "back"

    def _calcular_giro(self) -> int:
        """Giro de la imagen: el automático (según cómo esté el móvil) o el manual de la página (0 o 180)."""
        if not self.ajustes["giro_auto"]:
            return int(self.ajustes["girar"])
        o = self.orientacion
        if o.rotacion is None or time.monotonic() - o.desde < ESTABLE_GIRO:
            return self.giro  # sin dato todavía, o recién cambiado: se espera a que se asiente
        return giro_imagen(self._lente(), o.rotacion)

    def _modo(self, ancho: int, alto: int, fps: int, vertical: bool) -> tuple[int, int, bool, int]:
        """(ancho, alto, rápida, Mbit/s) con que se enciende la cámara del móvil, según lo que pide la
        aplicación, la postura y el nivel de calidad que permite la WiFi."""
        lente = self._lente()
        if self.nivel >= 2:
            # en vertical el móvil recorta la franja: con 1080p de captura queda de 608x1080 (mejor que 720p)
            cw, ch = elegir_captura(lente, *((1920, 1080) if vertical else (1280, 720)))
            return cw, ch, False, 3
        cw, ch, rapida = elegir_modo(lente, ancho, alto, fps, bool(self.ajustes["fps60"]), vertical)
        # en vertical el móvil solo codifica la franja que se usa (antes, el 4K entero a 50 Mbit/s: la WiFi no
        # podía y caía a 12 fps, 7-12-2026 12:18)
        bitrate = (bitrate_vertical(*franja_vertical(cw, ch, ancho, alto)[:2]) if vertical
                   else bitrate_para(cw, ch, rapida))
        if self.por_wifi:
            # la WiFi de casa llega floja al Note (−79 dBm el 7-12): con 16 Mbit/s en 1080p había bajones de
            # vez en cuando y cada cambio de nivel cuesta ~2 s de imagen congelada. 10 en 1080p se ve igual de bien
            tope = 12 if vertical else 16 if rapida else 20 if cw * ch > 2_100_000 else 10
            bitrate = min(bitrate, tope)
        if self.nivel == 1:
            bitrate = max(4, round(bitrate * 0.4))
        return cw, ch, rapida, bitrate

    def _bucle(self) -> None:
        cam = CamaraNativa()
        gestor: wn.Gestor | None = None
        clave_actual = None          # (lente, modo de captura): si cambia, se rehace la sesión del móvil
        vertical_sesion = False
        ultimo_uso = 0.0
        giro_desde = sesion_desde = ajuste_desde = 0.0
        ventana_desde, ventana_cuadros, bien_desde = 0.0, 0, None
        self._ultimo_cuadro = 0.0
        try:
            while not self._parar.is_set():
                if self.proceso is None or self.proceso.poll() is not None:
                    self.estado, self.detalle = "error", "El programa de la cámara se cerró."
                    break
                if not cam.abrir():  # la sección aparece la primera vez que una app abre la cámara
                    self._parar.wait(0.3)
                    continue
                p = cam.pedido()
                self.pedido = p
                activo = p["en_marcha"] and p["ms_desde_consumo"] is not None and p["ms_desde_consumo"] < 3000
                ahora = time.monotonic()
                if activo:
                    ultimo_uso = ahora
                    if self.ajustes["giro_auto"]:
                        if gestor is None:
                            self.orientacion.leer_ya()  # al empezar, sin esperar a la lectura de cada segundo
                            if self.orientacion.rotacion is not None:
                                self.orientacion.desde = 0.0
                        self.orientacion.iniciar()
                    giro = self._calcular_giro()
                    if giro != self.giro:
                        log(f"El móvil cambió de postura: giro la imagen {giro}°.")
                        self.giro, giro_desde = giro, ahora
                    # La imagen se gira al momento con la sesión que haya. Cambiar el tamaño de captura (por
                    # ejemplo a 4K para el vertical) rehace la sesión del móvil (~2 s sin imagen nueva): solo
                    # cuando la postura lleva un rato quieta, para no cortar mientras se mueve el móvil.
                    vertical = self.giro in (90, 270)
                    if gestor is not None and vertical != vertical_sesion and (
                            ahora - giro_desde < CAMBIO_POSTURA or ahora - sesion_desde < CAMBIO_POSTURA):
                        vertical = vertical_sesion
                    fps = p.get("fps") or 30
                    modo = self._modo(p["ancho"], p["alto"], fps, vertical)
                    clave = (self._lente(), modo)
                    if gestor is None or clave != clave_actual or self._reiniciar.is_set():
                        if gestor:
                            gestor.detener()
                            if vertical != vertical_sesion:
                                self._texto_congelado = "Girando la imagen…"
                            elif clave_actual and clave[0] == clave_actual[0] and modo[3] != clave_actual[1][3]:
                                self._texto_congelado = "Ajustando a la WiFi…"
                        self._reiniciar.clear()
                        if self._texto_congelado == "Reconectando cámara…":
                            self._ultimo_cuadro = 0.0  # sesión nueva: nada de imagen vieja mientras arranca
                        gestor = self._abrir_movil(cam, (p["ancho"], p["alto"], fps, vertical), modo)
                        clave_actual, vertical_sesion = clave, vertical
                        sesion_desde = ventana_desde = ahora
                        ventana_cuadros = self._cuadros
                    elif ahora - ventana_desde >= 4:
                        # WiFi floja: si llegan pocos cuadros se baja la calidad (y se sube sola cuando va bien)
                        fps_real = (self._cuadros - ventana_cuadros) / (ahora - ventana_desde)
                        ventana_desde, ventana_cuadros = ahora, self._cuadros
                        if ahora - sesion_desde > 8:
                            if fps_real < BAJAR_FPS and self.nivel < 2 and ahora - ajuste_desde > 10:
                                self.nivel += 1
                                ajuste_desde, bien_desde = ahora, None
                                log(f"Solo llegan {fps_real:.0f} cuadros por segundo (WiFi floja): bajo la calidad "
                                    f"(nivel {self.nivel}).")
                            elif fps_real >= SUBIR_FPS and self.nivel > 0:
                                bien_desde = bien_desde or ahora
                                if ahora - bien_desde > SUBIR_TRAS:
                                    self.nivel -= 1
                                    ajuste_desde, bien_desde = ahora, None
                                    log(f"La WiFi va bien otra vez: subo la calidad (nivel {self.nivel}).")
                            elif fps_real < SUBIR_FPS:
                                bien_desde = None
                    self.estado = "en_uso"
                    # cable flojo: si el móvil deja de mandar, la app ve la última imagen congelada con un aviso
                    sin_cuadros = ahora - self._ultimo_cuadro > CONGELAR_TRAS
                    if sin_cuadros and self._ultimo_cuadro and cam.enviar_congelado(self._texto_congelado):
                        if self.detalle != self._texto_congelado:
                            log("El móvil dejó de mandar imagen: enseño la última congelada mientras vuelve.")
                        self.detalle = self._texto_congelado
                    elif not sin_cuadros:
                        self.detalle = ""
                        self._texto_congelado = "Reconectando cámara…"
                else:
                    if gestor and ahora - ultimo_uso > 8:
                        log("Ninguna aplicación mira la cámara: apago la del móvil.")
                        gestor.detener()
                        gestor = None
                        self.orientacion.parar()
                        self.nivel = 0  # la próxima vez se vuelve a probar con la calidad normal
                    self.estado = "lista"
                    self.detalle = ""
                self._parar.wait(0.2)
        except Exception:
            log("Fallo en la webcam:\n" + traceback.format_exc())
            self.estado, self.detalle = "error", "Fallo interno (mira asistente.log)."
        finally:
            self.orientacion.parar()
            parado = gestor.detener() if gestor else True
            if parado:
                cam.cerrar()

    def _abrir_movil(self, cam: CamaraNativa, tam: tuple[int, int, int, bool],
                     modo: tuple[int, int, bool, int]) -> wn.Gestor:
        lente = self._lente()
        ancho, alto, fps, vertical = tam
        cw, ch, rapida, bitrate = modo
        opciones = ["--id", str(LENTES[lente]["id"]), "--tamano", f"{cw}x{ch}", "--bitrate", str(bitrate)]
        if rapida:
            opciones += ["--rapida", "--fps", "120", "--max-fps", "60"]
        franja = franja_vertical(cw, ch, ancho, alto) if vertical else None
        if franja:
            opciones += ["--recorte", ":".join(map(str, franja))]
        args = wn.leer_argumentos(opciones)
        texto = "a 60 fps (modo rápido)" if rapida else "a 30 fps"
        log(f"Una aplicación pide {ancho}x{alto} a {fps} fps: enciendo la cámara {LENTES[lente]['nombre']} "
            f"del móvil a {cw}x{ch} {texto} ({bitrate} Mbit/s"
            + (f", calidad rebajada por la WiFi: nivel {self.nivel}" if self.nivel else "") + ").")
        if vertical:
            log(f"Móvil en vertical: el móvil recorta la franja central ({franja[0]}x{franja[1]}) y aquí la giro "
                f"{self.giro}°.")
        if fps >= 50 and not rapida and not self.nivel:
            motivo = ("el móvil está en vertical" if vertical and self.ajustes["fps60"] else
                      f"la lente {LENTES[lente]['nombre']} no tiene modo rápido" if self.ajustes["fps60"]
                      else "el modo de 60 fps está apagado en la página")
            log(f"Pide 60 fps pero {motivo}: el móvil graba a 30 (la aplicación recibe 30 cuadros por segundo).")
        self.modo = (f"{LENTES[lente]['nombre']} a {cw}x{ch}, {60 if rapida else 30} fps"
                     + (", en vertical (recortada)" if vertical else "")
                     + (", calidad rebajada porque la WiFi va floja" if self.nivel else ""))
        # Tras un corte el servidor de scrcpy puede seguir vivo en el móvil (el 7-12 quedó uno de las 01:45).
        # Se paran los servidores, no su «CleanUp», que así devuelve los ajustes del móvil a como estaban.
        # El [c] evita que pkill se mate a sí mismo (su propia orden también contiene el texto).
        try:
            adb_shell("pkill", "-f", "[c]om.genymobile.scrcpy.Server", timeout=5)
        except Exception:
            pass

        def al_cuadro(frame):
            if cam.enviar_frame(frame, girar=self.giro, espejo=bool(self.ajustes["espejo"])):
                self._ultimo_cuadro = time.monotonic()
                self._cuadros += 1

        g = wn.Gestor(args, al_cuadro, threading.Event())
        g.iniciar()
        return g


# --------------------------------------------------------------------------
# Fotos nuevas
# --------------------------------------------------------------------------
class Fotos:
    def __init__(self) -> None:
        self.estado = "sin_mirar"
        self.texto = "Aún no se han buscado fotos nuevas."
        self._hilo: threading.Thread | None = None
        self.ultima_ok: float | None = None

    def buscar(self, avisar_movil) -> None:
        if self._hilo and self._hilo.is_alive():
            return
        self._hilo = threading.Thread(target=self._copiar, args=(avisar_movil,), daemon=True, name="fotos")
        self._hilo.start()

    def _copiar(self, avisar_movil) -> None:
        self.estado, self.texto = "buscando", "Buscando fotos nuevas…"

        def aviso(t: str) -> None:
            self.estado, self.texto = "copiando", t
            log(f"Fotos: {t}")
        try:
            r = cf.copiar_nuevas(aviso)
            hora = time.strftime("%H:%M")
            if r["nuevas"]:
                self.texto = f"{r['nuevas']} nuevas copiadas al Escritorio a las {hora} ({cf.gb(r['bytes'])})."
                avisar_movil(f"{r['nuevas']} fotos o vídeos nuevos copiados al portátil.")
            else:
                self.texto = f"Al día: no había fotos nuevas ({hora})."
            if r["fallos"]:
                self.texto += f" {len(r['fallos'])} no se pudieron copiar (se reintentará)."
            self.estado = "al_dia"
            self.ultima_ok = time.monotonic()
            log(f"Fotos: {self.texto}")
        except BaseException as e:  # copiar_fotos usa SystemExit si el móvil no está listo
            self.estado, self.texto = "error", f"No pude copiar las fotos: {e}"
            log(f"Fotos: {self.texto}")


# --------------------------------------------------------------------------
# El asistente
# --------------------------------------------------------------------------
class Asistente:
    def __init__(self) -> None:
        self.ajustes = Ajustes()
        self.webcam = Webcam(self.ajustes)
        self.fotos = Fotos()
        self.movil = "desconectado"
        self.serie = ""
        self.desconectado_desde: float | None = None
        self.conectado_desde = 0.0
        self.fotos_pendiente = False
        self._tunel_visto = 0.0
        self._reinicios_adb = 0
        self.via = ""                  # "cable" | "wifi": por dónde se habla con el móvil ahora
        self.dejada_a_mano = False     # «Dejar de usarla» manda hasta que se vuelva a pulsar «Usar»
        self._ip_vista = 0.0
        self._aviso_wifi = 0.0
        self._aviso_llegada = -1e9
        threading.Thread(target=self._conector_wifi, daemon=True, name="wifi").start()

    def url(self) -> str:
        return f"http://localhost:{PUERTO}/t/{self.ajustes['clave']}/"

    # ---- móvil
    def vigilar(self) -> None:
        while True:
            try:
                estado, detalle = self._elegir_transporte()
            except Exception as e:
                estado, detalle = "desconectado", str(e)
            if estado == "ok" and self.movil != "conectado":
                self.movil, self.serie = "conectado", detalle
                self.al_conectar()
            elif estado != "ok" and self.movil == "conectado":
                self.movil = estado
                self.al_desconectar()
            elif estado != "ok" and estado != self.movil:
                self.movil = estado
                if estado == "sin_permiso":
                    log("El móvil pide permiso de depuración USB: acéptalo en su pantalla.")
            self._tareas()
            time.sleep(1)

    def _tareas(self) -> None:
        ahora = time.monotonic()
        if self.movil != "conectado" and self.desconectado_desde is not None:
            # tras ciertos cortes ADB se queda atascado y no vuelve a ver el móvil aunque esté enchufado
            # (visto el 7-12-2026): a los 15 s y al minuto se reinicia su servidor
            fuera = ahora - self.desconectado_desde
            if (self._reinicios_adb == 0 and fuera > 15) or (self._reinicios_adb == 1 and fuera > 60):
                self._reinicios_adb += 1
                log("El móvil no vuelve: reinicio ADB por si se quedó atascado tras el corte.")
                try:
                    wn.adb("kill-server", timeout=15)
                except Exception:
                    pass
        if (self.movil != "conectado" and self.desconectado_desde is not None and self.webcam.encendida()
                and ahora - self.desconectado_desde > GRACIA):
            log(f"El móvil lleva {GRACIA // 60} min sin volver: quito la cámara de Windows.")
            self.webcam.dejar()
        if self.movil == "conectado" and ahora - self._tunel_visto > 15:
            # un corte más corto que la vigilancia (1 s) no pasa por al_conectar, pero se lleva el túnel
            # de la página: si falta, se rehace
            self._tunel_visto = ahora
            try:
                r = wn.adb("reverse", "--list", timeout=10)
                if r.returncode == 0 and f"tcp:{PUERTO}" not in r.stdout:
                    wn.adb("reverse", f"tcp:{PUERTO}", f"tcp:{PUERTO}", timeout=15)
                    log("El túnel de la página se había perdido (corte corto del cable): rehecho.")
            except Exception:
                pass
        if self.movil == "conectado" and ahora - self._ip_vista > 30:
            self._ip_vista = ahora
            self._aprender_ip()
        if self.movil == "conectado" and self.fotos_pendiente and ahora - self.conectado_desde > FOTOS_ESTABLE:
            self.fotos_pendiente = False
            self.fotos.buscar(lambda t: self.aviso(ETIQUETA_FOTOS, "Fotos copiadas", t))

    # ---- cable o WiFi
    @staticmethod
    def _transportes() -> dict[str, str]:
        r = wn.adb("devices", timeout=15)
        return dict(l.split("\t", 1) for l in r.stdout.splitlines()[1:] if "\t" in l)

    def _serie_wifi(self) -> str:
        ip = self.ajustes["ip_movil"]
        return f"{ip}:{PUERTO_ADB_WIFI}" if ip else ""

    def _elegir_transporte(self) -> tuple[str, str]:
        """Elige por dónde hablar con el Note: se queda con el que está usando mientras funcione (un cable
        flojo no hace saltar de uno a otro) y, si cae, pasa al otro. Fija ANDROID_SERIAL para todo adb."""
        t = self._transportes()
        wifi = self._serie_wifi()
        cable = [s for s, e in t.items() if e == "device" and ":" not in s and not s.startswith("adb-")]
        if self.ajustes["serie_movil"] in cable:
            cable = [self.ajustes["serie_movil"]]
        actual = os.environ.get("ANDROID_SERIAL", "")
        if actual and t.get(actual) == "device" and (actual == wifi or actual in cable):
            elegido = actual
        elif cable:
            elegido = cable[0]
        elif wifi and t.get(wifi) == "device":
            elegido = wifi
        else:
            elegido = ""
        if not elegido:
            os.environ.pop("ANDROID_SERIAL", None)
            return ("sin_permiso" if "unauthorized" in t.values() else "desconectado"), ""
        via = "wifi" if elegido == wifi else "cable"
        if elegido != actual:
            os.environ["ANDROID_SERIAL"] = elegido
            if self.movil == "conectado" and via != self.via:
                log(f"Sigo con el móvil por {via}.")
                self._tunel_visto = 0.0  # el túnel de la página es de cada conexión: rehacerlo ya
            if via == "cable" and not self.ajustes["serie_movil"]:
                self.ajustes.cambiar(serie_movil=elegido)
        self.via = via
        self.webcam.por_wifi = via == "wifi"
        return "ok", self.ajustes["serie_movil"] or elegido

    def _aprender_ip(self) -> None:
        try:
            r = adb_shell("ip", "-f", "inet", "addr", "show", "wlan0", timeout=10)
            m = re.search(r"inet (\d+\.\d+\.\d+\.\d+)/", r.stdout)
        except Exception:
            return
        if m and m.group(1) != self.ajustes["ip_movil"]:
            log(f"IP del Note en la WiFi: {m.group(1)} (antes: {self.ajustes['ip_movil'] or 'ninguna'}).")
            self.ajustes.cambiar(ip_movil=m.group(1))

    def _conector_wifi(self) -> None:
        """Mantiene abierta la conexión por WiFi con el Note (también con el cable puesto: si el cable se
        corta, se sigue por WiFi sin parar la cámara). Solo la IP guardada, y comprueba el número de serie."""
        fallos = 0
        while True:
            time.sleep(5)
            serie = self._serie_wifi()
            if not serie:
                continue
            try:
                estado = self._transportes().get(serie)
                if estado == "device":
                    fallos = 0
                    continue
                if estado:  # offline o atascada
                    wn.adb("disconnect", serie, timeout=10)
                with socket.socket() as s:
                    s.settimeout(1.5)
                    abierto = s.connect_ex((self.ajustes["ip_movil"], PUERTO_ADB_WIFI)) == 0
                if not abierto:
                    fallos += 1
                    if fallos in (12, 360):  # 1 min y 30 min sin respuesta
                        log(f"El Note no responde por WiFi en {serie} (¿fuera de casa, apagado, otra IP o se "
                            "reinició?). Con el cable puesto se vuelve a aprender la IP.")
                    continue
                r = wn.adb("connect", serie, timeout=10)  # sale con 0 aunque falle: mirar el texto
                if "connected to" not in r.stdout:
                    fallos += 1
                    if fallos in (12, 360):
                        log(f"adb connect {serie}: {(r.stdout + r.stderr).strip()[:150]}")
                    continue
                prop = wn.adb("-s", serie, "shell", "getprop", "ro.serialno", timeout=10).stdout.strip()
                if self.ajustes["serie_movil"] and prop != self.ajustes["serie_movil"]:
                    log(f"En {serie} hay otro aparato ({prop or 'sin número'}): no es el Note, me desconecto.")
                    wn.adb("disconnect", serie, timeout=10)
                    fallos += 1
                    continue
                fallos = 0
                if time.monotonic() - self._aviso_wifi > 600:
                    log(f"Conexión por WiFi con el Note abierta ({serie}).")
                self._aviso_wifi = time.monotonic()
            except Exception as e:
                log(f"Conector WiFi: {e}")

    def al_conectar(self) -> None:
        ahora = time.monotonic()
        # ¿vuelve tras un corte corto del cable (puerto flojo)? Entonces nada de avisos ni página otra vez
        vuelta = self.desconectado_desde is not None and ahora - self.desconectado_desde < GRACIA
        self.desconectado_desde = None
        self.conectado_desde = ahora
        self._reinicios_adb = 0
        try:
            wn.adb("reverse", f"tcp:{PUERTO}", f"tcp:{PUERTO}", timeout=15)
            if vuelta:
                log(f"El móvil vuelve tras un corte ({self.via})" +
                    (": la cámara sigue en Windows." if self.webcam.encendida() else "."))
            else:
                log(f"Note 10+ conectado por {self.via} ({self.serie}).")
                if self.via == "cable":
                    self.aviso(ETIQUETA_AVISO, "Note 10+ conectado al portátil",
                               "La cámara «Note 10+» ya está en el portátil: elígela en Teams o en la app Cámara. "
                               "Lente y giro, en la página que se ha abierto.")
                    adb_shell("input", "keyevent", "224")  # despertar la pantalla
                    self.abrir_pagina()
                elif ahora - self._aviso_llegada > 6 * 3600:
                    # por WiFi llega solo (al volver a casa, al despertar): sin pantalla ni página, y como
                    # mucho un aviso cada 6 horas
                    self._aviso_llegada = ahora
                    self.aviso(ETIQUETA_AVISO, "Cámara del Note lista en el portátil",
                               "Elige «Note 10+» en Teams o en la app Cámara: la del móvil se enciende sola.")
            if self.via == "cable":
                tcp = adb_shell("getprop", "service.adb.tcp.port", timeout=10).stdout.strip()
                if tcp != str(PUERTO_ADB_WIFI):
                    log("La depuración por WiFi está apagada (¿se reinició el móvil?): sin cable no se conectará "
                        "hasta reactivarla (adb tcpip 5555, con su permiso).")
        except Exception as e:
            log(f"No pude preparar el móvil: {e}")
        # la cámara está en Windows siempre que el móvil esté al alcance (salvo que se dejara a mano)
        if not self.dejada_a_mano and self.webcam.instalada() and not self.webcam.encendida():
            threading.Thread(target=self.webcam.usar, daemon=True, name="usar").start()
        # fotos: cuando lleve un rato estable, y no en cada microcorte
        if self.fotos.ultima_ok is None or ahora - self.fotos.ultima_ok > FOTOS_CADA:
            self.fotos_pendiente = True

    def al_desconectar(self) -> None:
        self.desconectado_desde = time.monotonic()
        if self.webcam.encendida():
            log(f"Se perdió el móvil: la cámara sigue en Windows hasta {GRACIA // 60} min mientras vuelve.")
        else:
            log("Note 10+ desconectado.")

    @staticmethod
    def clave_aviso(etiqueta: str) -> str:
        return f"0|com.android.shell|2020|{etiqueta}|2000"

    def aviso(self, etiqueta: str, titulo: str, texto: str) -> None:
        # Un aviso «quitado» queda pospuesto (snooze) y los siguientes con la misma etiqueta también
        # saldrían pospuestos: primero se recupera y luego se publica encima.
        adb_shell("cmd", "notification", "unsnooze", self.clave_aviso(etiqueta))
        r = adb_shell("cmd", "notification", "post", "-S", "bigtext", "-t", titulo, etiqueta, texto)
        if r.returncode != 0:
            log(f"Aviso en el móvil falló: {(r.stderr or r.stdout).strip()[:200]}")

    def quitar_aviso(self, etiqueta: str = ETIQUETA_AVISO) -> None:
        # el shell no puede borrar avisos: se pospone una semana (el siguiente aviso lo recupera)
        adb_shell("cmd", "notification", "snooze", "--for", str(7 * 86400000), self.clave_aviso(etiqueta))

    def abrir_pagina(self) -> None:
        adb_shell("am", "start", "-a", "android.intent.action.VIEW", "-d", self.url(),
                  "--es", "com.android.browser.application_id", "note10")

    # ---- página
    def estado(self) -> dict:
        w = self.webcam
        return {
            "version": VERSION, "movil": self.movil, "via": self.via if self.movil == "conectado" else "",
            "webcam": {"estado": w.estado, "detalle": w.detalle, "instalada": w.instalada(),
                       "pedido": w.pedido if w.estado == "en_uso" else {},
                       "modo": w.modo if w.estado == "en_uso" else "",
                       "giro": w.giro},
            "fotos": {"estado": self.fotos.estado, "texto": self.fotos.texto},
            "ajustes": {k: self.ajustes[k] for k in ("camara", "girar", "espejo", "fps60", "giro_auto")},
        }

    def accion(self, datos: dict) -> dict:
        a = datos.get("accion")
        log(f"Página: {a}")
        if a == "usar":
            self.dejada_a_mano = False
            self.quitar_aviso()
            return {"resultado": self.webcam.usar()}
        if a == "dejar":
            self.dejada_a_mano = True
            self.webcam.dejar()
            return {"resultado": "ok"}
        if a == "visto":
            self.quitar_aviso()
            return {"resultado": "ok"}
        if a == "apagar_pantalla":
            adb_shell("input", "keyevent", "223")
            return {"resultado": "ok"}
        if a == "fotos":
            self.fotos.buscar(lambda t: self.aviso(ETIQUETA_FOTOS, "Fotos copiadas", t))
            return {"resultado": "ok"}
        if a == "ajustes":
            cambios = {}
            if datos.get("camara") in LENTES:
                cambios["camara"] = datos["camara"]
            if datos.get("girar") in (0, 180):
                cambios["girar"] = datos["girar"]
            if isinstance(datos.get("espejo"), bool):
                cambios["espejo"] = datos["espejo"]
            if isinstance(datos.get("fps60"), bool):
                cambios["fps60"] = datos["fps60"]
            if isinstance(datos.get("giro_auto"), bool):
                cambios["giro_auto"] = datos["giro_auto"]
            cambio_camara = any(k in cambios and cambios[k] != self.ajustes[k] for k in ("camara", "fps60"))
            self.ajustes.cambiar(**cambios)
            if cambio_camara:
                self.webcam.reiniciar_movil()
            return {"resultado": "ok"}
        return {"resultado": "acción desconocida"}


PAGINA = (CARPETA / "asistente_pagina.html")
# la página como app del móvil (se añade a la pantalla de inicio): manifiesto, iconos y service worker
APP_MOVIL = CARPETA / "app_movil"
TIPOS_APP = {"manifest.webmanifest": "application/manifest+json", "sw.js": "text/javascript; charset=utf-8",
             "icono-180.png": "image/png", "icono-192.png": "image/png", "icono-512.png": "image/png"}


def servidor(asistente: Asistente) -> ThreadingHTTPServer:
    prefijo = f"/t/{asistente.ajustes['clave']}/"
    anfitriones = {f"localhost:{PUERTO}", f"127.0.0.1:{PUERTO}"}

    class Manejador(BaseHTTPRequestHandler):
        def log_message(self, *a):  # sin ruido en el registro
            pass

        def _permitido(self) -> bool:
            # solo el móvil por el cable: anfitrión local y la clave en la ruta
            return self.headers.get("Host", "") in anfitriones and self.path.startswith(prefijo)

        def _enviar(self, codigo: int, cuerpo: bytes, tipo: str) -> None:
            self.send_response(codigo)
            self.send_header("Content-Type", tipo)
            self.send_header("Cache-Control", "no-store")
            self.send_header("Content-Length", str(len(cuerpo)))
            self.end_headers()
            self.wfile.write(cuerpo)

        def do_GET(self):
            if not self._permitido():
                return self._enviar(404, "Página caducada: desconecta y vuelve a conectar el cable.".encode(),
                                    "text/plain; charset=utf-8")
            resto = self.path[len(prefijo):]
            if resto in ("", "index.html"):
                return self._enviar(200, PAGINA.read_bytes(), "text/html; charset=utf-8")
            if resto == "estado":
                return self._enviar(200, json.dumps(asistente.estado()).encode(), "application/json")
            if resto in TIPOS_APP and (APP_MOVIL / resto).is_file():
                return self._enviar(200, (APP_MOVIL / resto).read_bytes(), TIPOS_APP[resto])
            self._enviar(404, b"", "text/plain")

        def do_POST(self):
            # cabecera propia: un navegador no la manda desde otra web sin permiso (CORS)
            if not self._permitido() or self.headers.get("X-Note10") != "1":
                return self._enviar(403, b"", "text/plain")
            try:
                largo = min(int(self.headers.get("Content-Length", "0")), 4096)
                datos = json.loads(self.rfile.read(largo) or b"{}")
                r = asistente.accion(datos if isinstance(datos, dict) else {})
            except Exception as e:
                log("Fallo en la página:\n" + traceback.format_exc())
                r = {"resultado": f"error: {e}"}
            self._enviar(200, json.dumps(r).encode(), "application/json")

    return ThreadingHTTPServer(("127.0.0.1", PUERTO), Manejador)


def main() -> int:
    _k32.CreateMutexW(None, False, "Local\\Note10Asistente")
    if ctypes.get_last_error() == 183:  # ERROR_ALREADY_EXISTS
        log("Ya hay un asistente funcionando; este se cierra.")
        return 0
    log(f"=== Asistente Note 10+ {VERSION} (pid {os.getpid()}) ===")
    asistente = Asistente()
    try:
        http = servidor(asistente)
    except OSError as e:
        log(f"No pude abrir el puerto {PUERTO}: {e}")
        return 1
    threading.Thread(target=http.serve_forever, daemon=True, name="pagina").start()
    try:
        asistente.vigilar()
    except KeyboardInterrupt:
        pass
    finally:
        asistente.webcam.dejar()
    return 0


if __name__ == "__main__":
    sys.exit(main())
