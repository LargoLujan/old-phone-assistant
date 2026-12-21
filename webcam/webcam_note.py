#!/usr/bin/env python3
"""
Webcam Note 10+: la cámara trasera del Samsung Galaxy Note 10+ como webcam de Windows, por cable USB.

Cómo funciona: arranca en el móvil el servidor de scrcpy 5.0.1 (código abierto) en modo cámara,
recibe el vídeo H.264 por el cable con ADB, lo decodifica con PyAV y lo publica en la
«OBS Virtual Camera» con pyvirtualcam. No usa la WiFi ni el cortafuegos, y no instala nada en el móvil.

Uso:
  python webcam_note.py                 webcam a 1920x1080 y 30 fps (lo máximo que usa Teams)
  python webcam_note.py --listar        cámaras, tamaños y fps que declara el móvil
  python webcam_note.py --diagnostico   prueba de 20 s; guarda diagnostico.png y registro.txt
Opciones: --camara back|front, --id N, --tamano 1920x1080, --fps 30, --bitrate 12 (Mbit/s),
          --girar 0|90|180|270, --espejo, --zoom 1.0, --salida 1920x1080
"""
from __future__ import annotations

import argparse
import os
import secrets
import socket
import struct
import subprocess
import sys
import threading
import time
from pathlib import Path

import av
import numpy as np

VERSION = "1.2.0"
VERSION_SCRCPY = "5.0.1"
CARPETA = Path(__file__).resolve().parent
SCRCPY = CARPETA.parent / f"scrcpy-win64-v{VERSION_SCRCPY}"
ADB = SCRCPY / "adb.exe"
SERVIDOR_LOCAL = SCRCPY / "scrcpy-server"
SERVIDOR_MOVIL = "/data/local/tmp/scrcpy-server-note10.jar"
FICHERO_REGISTRO = CARPETA / "registro.txt"
SIN_VENTANA = 0x08000000  # CREATE_NO_WINDOW: que adb no abra consolas
CODECS = {0x68323634: "h264", 0x68323635: "hevc"}
BANDERA_CONFIG = 1 << 62

_PARAR = threading.Event()
_REGISTRO = None


def log(mensaje: str) -> None:
    linea = f"[{time.strftime('%H:%M:%S')}] {mensaje}"
    print(linea, flush=True)
    if _REGISTRO is not None:
        try:
            _REGISTRO.write(linea + "\n")
            _REGISTRO.flush()
        except (OSError, ValueError):
            pass


def adb(*argumentos: str, timeout: float = 30.0) -> subprocess.CompletedProcess:
    return subprocess.run([str(ADB), *argumentos], capture_output=True, text=True, encoding="utf-8",
                          errors="replace", timeout=timeout, creationflags=SIN_VENTANA)


# --------------------------------------------------------------------------
# El móvil
# --------------------------------------------------------------------------
def estado_movil() -> tuple[str, str]:
    """('ok' | 'sin_permiso' | 'desconectado' | 'varios', detalle)."""
    r = adb("devices", timeout=15)
    lineas = [l.split("\t") for l in r.stdout.splitlines()[1:] if "\t" in l]
    elegido = os.environ.get("ANDROID_SERIAL")  # el asistente elige cable o WiFi cuando están los dos
    if elegido:
        lineas = [l for l in lineas if l[0] == elegido]
    if not lineas:
        return "desconectado", ""
    if len(lineas) > 1:
        return "varios", ", ".join(s for s, _ in lineas)
    serie, estado = lineas[0]
    if estado == "unauthorized":
        return "sin_permiso", serie
    if estado != "device":
        return "desconectado", estado
    return "ok", serie


def datos_movil() -> dict:
    def prop(nombre: str) -> str:
        return adb("shell", "getprop", nombre, timeout=10).stdout.strip()
    return {"modelo": prop("ro.product.model"), "nombre": prop("ro.product.marketname") or prop("ro.product.name"),
            "android": prop("ro.build.version.release"), "sdk": int(prop("ro.build.version.sdk") or 0)}


def esperar_movil(parar: threading.Event | None = None) -> bool:
    parar = parar or _PARAR
    avisado = ""
    while not parar.is_set():
        estado, detalle = estado_movil()
        if estado == "ok":
            return True
        if estado != avisado:
            avisado = estado
            if estado == "sin_permiso":
                log("El móvil pide permiso: en su pantalla acepta «¿Permitir depuración USB?» (Permitir siempre).")
            elif estado == "varios":
                log(f"Hay varios dispositivos Android conectados ({detalle}); deja solo el Note.")
            else:
                log("Esperando al Note 10+ (por cable o por la WiFi de casa)…")
        parar.wait(1.5)
    return False


def subir_servidor() -> None:
    r = adb("push", str(SERVIDOR_LOCAL), SERVIDOR_MOVIL, timeout=60)
    if r.returncode != 0:
        raise RuntimeError(f"No pude copiar el servidor de scrcpy al móvil: {r.stderr.strip() or r.stdout.strip()}")


LIMITE_ORDEN = 250  # caracteres de la línea de órdenes de app_process (Samsung se cae hacia 256)


def longitud_orden(opciones: list[str]) -> int:
    """Lo que ocupa /proc/<pid>/cmdline del servidor: cada argumento más su separador."""
    return sum(len(x) + 1 for x in ["app_process", "/", "com.genymobile.scrcpy.Server", VERSION_SCRCPY, *opciones])


def orden_servidor(*opciones: str) -> list[str]:
    return [str(ADB), "shell", f"CLASSPATH={SERVIDOR_MOVIL}", "app_process", "/",
            "com.genymobile.scrcpy.Server", VERSION_SCRCPY, *opciones]


def listar_camaras() -> str:
    subir_servidor()
    r = subprocess.run(orden_servidor("log_level=info", "list_cameras=true", "list_camera_sizes=true"),
                       capture_output=True, text=True, encoding="utf-8", errors="replace", timeout=60,
                       creationflags=SIN_VENTANA)
    return (r.stdout + r.stderr).strip()


# --------------------------------------------------------------------------
# Sesión de vídeo: servidor en el móvil + socket por ADB + decodificador
# --------------------------------------------------------------------------
class Sesion:
    def __init__(self, args, al_cuadro=None, parar: threading.Event | None = None) -> None:
        """al_cuadro: si se da, recibe cada av.VideoFrame decodificado tal cual (cámara nativa);
        si no, se prepara el RGB para la salida de OBS. parar: evento para cortar (por defecto, el global)."""
        self.args = args
        self.al_cuadro = al_cuadro
        self.parar = parar or _PARAR
        self.scid = secrets.randbits(31)
        self.puerto: int | None = None
        self.proceso: subprocess.Popen | None = None
        self.sock: socket.socket | None = None
        self.cuadros = 0
        self.bytes = 0
        self.tam_origen: tuple[int, int] | None = None
        self.fin = threading.Event()
        self._ultimo: np.ndarray | None = None
        self._t_ultimo = float("-inf")
        self._lock = threading.Lock()

    # ---- arranque y parada
    def abrir(self) -> None:
        a = self.args
        # El servidor de scrcpy borra su propio .jar del móvil al arrancar (cleanup):
        # hay que volver a copiarlo antes de cada intento o el siguiente falla.
        subir_servidor()
        nombre = f"scrcpy_{self.scid:08x}"
        r = adb("forward", "tcp:0", f"localabstract:{nombre}", timeout=15)
        if r.returncode != 0 or not r.stdout.strip().isdigit():
            raise RuntimeError(f"adb forward falló: {r.stderr.strip() or r.stdout.strip()}")
        self.puerto = int(r.stdout.strip())
        camara = [f"camera_id={a.id}"] if a.id is not None else [f"camera_facing={a.camara}"]
        # OJO (comprobado el 6-12-2026 en este Note 10+, Android 12): si la línea de órdenes de
        # app_process pasa de ~256 caracteres, el codificador de Samsung se cae
        # (ACodec::reconfigEncoder4OtherApps → «stack corruption detected»). Con 254 va, con 270 no.
        # Por eso solo se pasan las opciones que no son el valor por defecto, y se vigila la longitud.
        opciones = [f"scid={self.scid:08x}", "audio=false", "control=false", "tunnel_forward=true",
                    "video_source=camera", *camara, f"camera_size={a.tamano}", f"camera_fps={a.fps}",
                    f"video_bit_rate={int(a.bitrate * 1_000_000)}"]
        if a.zoom and a.zoom != 1.0:
            opciones.append(f"camera_zoom={a.zoom}")
        if getattr(a, "rapida", False):
            opciones.append("camera_high_speed=true")
        if getattr(a, "max_fps", 0):
            opciones.append(f"max_fps={a.max_fps}")
        if getattr(a, "recorte", ""):
            # el recorte lo hace el móvil (filtro OpenGL de scrcpy, también con la cámara): codifica y manda
            # solo esa parte
            opciones.append(f"crop={a.recorte}")
        if longitud_orden(opciones + ["stay_awake=true"]) <= LIMITE_ORDEN:
            opciones.append("stay_awake=true")  # que el móvil no se duerma mientras emite
        if longitud_orden(opciones) > LIMITE_ORDEN:
            raise RuntimeError(f"La orden para el móvil ocupa {longitud_orden(opciones)} caracteres; "
                               f"con más de {LIMITE_ORDEN} el codificador de Samsung se cae. Quita alguna opción.")
        self.proceso = subprocess.Popen(orden_servidor(*opciones), stdout=subprocess.PIPE,
                                        stderr=subprocess.STDOUT, text=True, encoding="utf-8",
                                        errors="replace", creationflags=SIN_VENTANA)
        threading.Thread(target=self._leer_mensajes, daemon=True, name="mensajes-movil").start()
        self.sock = self._conectar()
        threading.Thread(target=self._recibir, daemon=True, name="video").start()

    def _conectar(self) -> socket.socket:
        limite = time.monotonic() + 10.0
        while time.monotonic() < limite and not self.parar.is_set():
            if self.proceso and self.proceso.poll() is not None:
                raise RuntimeError("El servidor del móvil se cerró al arrancar (mira los mensajes de arriba).")
            s = socket.create_connection(("127.0.0.1", self.puerto), timeout=3.0)
            try:
                if s.recv(1) == b"\x00":  # el «byte de cortesía»: el servidor ya está escuchando
                    s.settimeout(5.0)
                    return s
            except OSError:
                pass
            s.close()
            time.sleep(0.15)
        raise RuntimeError("El móvil no abrió el vídeo en 10 s.")

    def cerrar(self) -> None:
        self.fin.set()
        if self.sock:
            try:
                self.sock.close()
            except OSError:
                pass
        if self.proceso and self.proceso.poll() is None:
            self.proceso.terminate()
            try:
                self.proceso.wait(timeout=3)
            except subprocess.TimeoutExpired:
                self.proceso.kill()
        if self.puerto:
            adb("forward", "--remove", f"tcp:{self.puerto}", timeout=10)

    # ---- hilos
    def _leer_mensajes(self) -> None:
        for linea in self.proceso.stdout:
            linea = linea.rstrip()
            if linea:
                log(f"móvil: {linea}")

    def _leer(self, n: int) -> bytes:
        """Lee exactamente n bytes del socket (o EOFError si se cierra o hay que parar)."""
        buf = bytearray()
        while len(buf) < n:
            if self.fin.is_set() or self.parar.is_set():
                raise EOFError
            try:
                trozo = self.sock.recv(n - len(buf))
            except socket.timeout:
                continue
            except OSError:
                raise EOFError
            if not trozo:
                raise EOFError
            buf += trozo
        return bytes(buf)

    def _recibir(self) -> None:
        """Protocolo de scrcpy 5.0.1 (doc/develop.md): nombre del móvil (64 bytes), codec (u32) y luego
        cabeceras de 12 bytes: «sesión» (bit alto a 1: ancho y alto) o paquete de vídeo (PTS+banderas, tamaño)."""
        try:
            nombre = self._leer(64).split(b"\0", 1)[0].decode("utf-8", errors="replace")
            codec = struct.unpack(">I", self._leer(4))[0]
            if codec not in CODECS:
                log(f"Formato de vídeo inesperado: 0x{codec:08x}")
                return
            ctx = None
            log(f"Vídeo de «{nombre}» en {CODECS[codec].upper()}.")
            config = b""
            ancho = alto = 0
            while True:
                cabecera = self._leer(12)
                if cabecera[0] & 0x80:  # paquete de sesión: cambia el tamaño
                    _, ancho, alto = struct.unpack(">III", cabecera)
                    log(f"Sesión de cámara: {ancho}x{alto}")
                    continue
                if ctx is None:
                    ctx = av.CodecContext.create(CODECS[codec], "r")
                    if ancho * alto > 1920 * 1080:
                        # 4K: el móvil manda un solo «slice» por cuadro y un hilo no llega a 30 fps;
                        # el modo FRAME reparte cuadros entre hilos (añade ~2 cuadros de retraso)
                        ctx.thread_type = "FRAME"
                        ctx.thread_count = 4
                    else:
                        ctx.thread_type = "SLICE"  # el modo FRAME añade retraso
                banderas, tam = struct.unpack(">QI", cabecera)
                datos = self._leer(tam)
                self.bytes += 12 + tam
                if banderas & BANDERA_CONFIG:  # SPS/PPS: van pegados delante del siguiente paquete
                    config += datos
                    continue
                paquete = av.Packet(config + datos if config else datos)
                config = b""
                try:
                    for cuadro in ctx.decode(paquete):
                        self._publicar(cuadro)
                except av.error.FFmpegError as e:
                    log(f"Decodificador: {e}")
        except EOFError:
            pass
        finally:
            self.fin.set()

    def _publicar(self, cuadro: av.VideoFrame) -> None:
        a = self.args
        self.tam_origen = (cuadro.width, cuadro.height)
        if self.al_cuadro is not None:
            try:
                self.al_cuadro(cuadro)
            except Exception as e:  # que un fallo de la salida no corte el vídeo
                log(f"Salida: {e}")
            with self._lock:
                self._t_ultimo = time.monotonic()
                self.cuadros += 1
            return
        w, h = (cuadro.height, cuadro.width) if a.girar in (90, 270) else (cuadro.width, cuadro.height)
        escala = min(a.salida[0] / w, a.salida[1] / h)
        nw, nh = max(2, int(w * escala) // 2 * 2), max(2, int(h * escala) // 2 * 2)
        sw, sh = (nh, nw) if a.girar in (90, 270) else (nw, nh)
        if (sw, sh) == (cuadro.width, cuadro.height):
            rgb = cuadro.to_ndarray(format="rgb24")
        else:
            rgb = cuadro.reformat(width=sw, height=sh, format="rgb24", interpolation="LANCZOS").to_ndarray()
        if a.girar == 180:
            rgb = rgb[::-1, ::-1]
        elif a.girar == 90:
            rgb = np.rot90(rgb, k=-1)
        elif a.girar == 270:
            rgb = np.rot90(rgb, k=1)
        if a.espejo:
            rgb = rgb[:, ::-1]
        if (nw, nh) == tuple(a.salida):
            lienzo = np.ascontiguousarray(rgb)
        else:  # bandas negras si la proporción no coincide
            lienzo = np.zeros((a.salida[1], a.salida[0], 3), dtype=np.uint8)
            y0, x0 = (a.salida[1] - nh) // 2, (a.salida[0] - nw) // 2
            lienzo[y0:y0 + nh, x0:x0 + nw] = rgb
        with self._lock:
            self._ultimo = lienzo
            self._t_ultimo = time.monotonic()
            self.cuadros += 1

    # ---- consultas
    def edad(self) -> float:
        return time.monotonic() - self._t_ultimo

    def ultimo(self, max_edad: float) -> np.ndarray | None:
        with self._lock:
            return self._ultimo if self.edad() <= max_edad else None


class Gestor:
    """Mantiene una sesión viva: la abre, la vigila y la rehace si se corta o se desenchufa el móvil."""

    def __init__(self, args, al_cuadro=None, parar: threading.Event | None = None) -> None:
        self.args = args
        self.al_cuadro = al_cuadro
        self.parar = parar or _PARAR
        self.sesion: Sesion | None = None
        self.cortes = 0
        self._prev = (time.monotonic(), 0, 0)

    def iniciar(self) -> None:
        self.hilo = threading.Thread(target=self._bucle, daemon=True, name="gestor")
        self.hilo.start()

    def detener(self, espera: float = 10.0) -> bool:
        """Para la sesión (apaga la cámara del móvil). True si el hilo terminó a tiempo."""
        self.parar.set()
        hilo = getattr(self, "hilo", None)
        if hilo is not None:
            hilo.join(espera)
            return not hilo.is_alive()
        return True

    def ultimo(self, max_edad: float = 2.0) -> np.ndarray | None:
        s = self.sesion
        return s.ultimo(max_edad) if s else None

    def _bucle(self) -> None:
        primera = True
        while not self.parar.is_set():
            if not esperar_movil(self.parar):
                return
            if primera:
                d = datos_movil()
                log(f"Móvil: {d['modelo']} ({d['nombre']}) · Android {d['android']} (SDK {d['sdk']})")
                if d["sdk"] and d["sdk"] < 31:
                    log("Este Android es anterior al 12: la cámara por scrcpy no funciona. Hay que actualizarlo.")
                    self.parar.set()
                    return
                try:
                    subir_servidor()
                except Exception as e:
                    log(str(e))
                    self.parar.wait(3)
                    continue
                primera = False
            sesion = Sesion(self.args, self.al_cuadro, self.parar)
            try:
                sesion.abrir()
                self.sesion = sesion
                log(f"Cámara {self.args.camara if self.args.id is None else 'id ' + str(self.args.id)} "
                    f"pedida a {self.args.tamano} y {self.args.fps} fps.")
                t0 = time.monotonic()
                while not self.parar.is_set() and not sesion.fin.is_set():
                    if sesion.cuadros == 0 and time.monotonic() - t0 > 12:
                        log("Llega la conexión pero no hay imagen en 12 s; lo reintento.")
                        break
                    if sesion.cuadros and sesion.edad() > 5.0:
                        log("La imagen se paró 5 s; lo reintento.")
                        break
                    self._informe(sesion)
                    self.parar.wait(0.5)
            except Exception as e:
                log(f"No pude abrir la cámara: {e}")
            finally:
                sesion.cerrar()
            if not self.parar.is_set():
                self.cortes += 1
                primera = estado_movil()[0] != "ok"
                self.parar.wait(1.5)

    def _informe(self, s: Sesion) -> None:
        t, cuadros, bytes_ = self._prev
        ahora = time.monotonic()
        if ahora - t >= 5.0:
            fps = (s.cuadros - cuadros) / (ahora - t) if s.cuadros >= cuadros else 0.0
            mbps = (s.bytes - bytes_) * 8 / (ahora - t) / 1e6 if s.bytes >= bytes_ else 0.0
            origen = "x".join(map(str, s.tam_origen)) if s.tam_origen else "-"
            log(f"Note: {fps:4.1f} fps | {origen} | {mbps:.1f} Mbit/s | cortes: {self.cortes}")
            self._prev = (ahora, s.cuadros, s.bytes)


# --------------------------------------------------------------------------
# Salidas
# --------------------------------------------------------------------------
def imagen_aviso(ancho: int, alto: int, titulo: str, detalle: str = "") -> np.ndarray:
    from PIL import Image, ImageDraw, ImageFont

    def fuente(tam: int):
        for nombre in ("segoeui.ttf", "arial.ttf"):
            try:
                return ImageFont.truetype(nombre, tam)
            except OSError:
                pass
        return ImageFont.load_default(size=tam)

    img = Image.new("RGB", (ancho, alto), (18, 22, 30))
    dibujo = ImageDraw.Draw(img)
    dibujo.text((ancho / 2, alto / 2 - alto / 22), titulo, font=fuente(alto // 14), fill=(235, 235, 235), anchor="mm")
    if detalle:
        dibujo.text((ancho / 2, alto / 2 + alto / 14), detalle, font=fuente(alto // 30), fill=(160, 170, 185),
                    anchor="mm")
    return np.asarray(img).copy()


def emitir_webcam(args, gestor: Gestor) -> int:
    import pyvirtualcam

    ancho, alto = args.salida
    try:
        cam = pyvirtualcam.Camera(width=ancho, height=alto, fps=args.fps, fmt=pyvirtualcam.PixelFormat.RGB,
                                  backend="obs")
    except RuntimeError as e:
        log("No puedo usar la «OBS Virtual Camera». ¿Está la app de la GoPro u OBS usándola? Ciérralos y repite.")
        log(f"  Detalle: {e}")
        return 1
    conectando = imagen_aviso(ancho, alto, "Conectando con el Note 10+…", "Cámara trasera por cable USB")
    sin_imagen = imagen_aviso(ancho, alto, "Sin imagen del Note 10+", "Reintentando: revisa el cable USB")
    with cam:
        log(f"Webcam lista: elige «{cam.device}» en Teams, Meet o Zoom. Ctrl+C para salir.")
        hubo_imagen = False
        while not _PARAR.is_set():
            cuadro = gestor.ultimo(max_edad=2.0)
            if cuadro is None:
                cuadro = sin_imagen if hubo_imagen else conectando
            else:
                hubo_imagen = True
            cam.send(cuadro)
            cam.sleep_until_next_frame()
    return 0


def diagnostico(args, gestor: Gestor, segundos: float = 20.0) -> int:
    from PIL import Image

    limite = time.monotonic() + 45.0
    while time.monotonic() < limite and not _PARAR.is_set():
        s = gestor.sesion
        if s and s.cuadros:
            break
        time.sleep(0.25)
    s = gestor.sesion
    if not s or not s.cuadros:
        log("DIAGNÓSTICO: no llegó ninguna imagen.")
        return 1
    c0, b0, t0 = s.cuadros, s.bytes, time.monotonic()
    time.sleep(segundos)
    s = gestor.sesion
    dt = time.monotonic() - t0
    fps = (s.cuadros - c0) / dt if s.cuadros >= c0 else 0
    mbps = (s.bytes - b0) * 8 / dt / 1e6 if s.bytes >= b0 else 0
    cuadro = s.ultimo(max_edad=3.0)
    if cuadro is not None:
        Image.fromarray(cuadro).save(CARPETA / "diagnostico.png")
    origen = "x".join(map(str, s.tam_origen)) if s.tam_origen else "-"
    log(f"DIAGNÓSTICO: {fps:.1f} fps | origen {origen} | salida {args.salida[0]}x{args.salida[1]} | "
        f"{mbps:.1f} Mbit/s | cortes {gestor.cortes} | imagen {'guardada en diagnostico.png' if cuadro is not None else 'no disponible'}")
    return 0 if fps >= args.fps * 0.8 else 2


# --------------------------------------------------------------------------
def tamano(texto: str) -> tuple[int, int]:
    try:
        w, h = (int(x) for x in texto.lower().split("x"))
        return w, h
    except ValueError:
        raise argparse.ArgumentTypeError("usa ANCHOxALTO, por ejemplo 1920x1080")


def leer_argumentos(argv):
    p = argparse.ArgumentParser(description="La cámara del Note 10+ como webcam por USB.")
    p.add_argument("--listar", action="store_true", help="muestra cámaras, tamaños y fps del móvil")
    p.add_argument("--diagnostico", action="store_true", help="prueba de 20 s y guarda diagnostico.png")
    p.add_argument("--camara", choices=("back", "front"), default="back", help="trasera (back) o delantera (front)")
    p.add_argument("--id", type=int, help="id concreto de cámara (ver --listar)")
    p.add_argument("--tamano", default="1920x1080", help="tamaño pedido a la cámara (por defecto 1920x1080)")
    p.add_argument("--fps", type=int, default=30)
    p.add_argument("--bitrate", type=float, default=12.0, help="Mbit/s del vídeo por el cable (por defecto 12)")
    p.add_argument("--girar", type=int, choices=(0, 90, 180, 270), default=0)
    p.add_argument("--espejo", action="store_true")
    p.add_argument("--zoom", type=float, default=1.0)
    p.add_argument("--rapida", action="store_true",
                   help="modo cámara lenta del móvil (120 fps: trasera a 1280x720, delantera hasta 1920x1080)")
    p.add_argument("--max-fps", type=int, default=0, help="el móvil codifica como mucho estos fps (p. ej. 60)")
    p.add_argument("--recorte", default="", help="ancho:alto:x:y que recorta el propio móvil antes de codificar")
    p.add_argument("--salida", type=tamano, default=(1920, 1080), help="tamaño de la webcam virtual")
    return p.parse_args(argv)


def main(argv=None) -> int:
    global _REGISTRO
    args = leer_argumentos(argv)
    try:
        _REGISTRO = open(FICHERO_REGISTRO, "w", encoding="utf-8")
    except OSError:
        _REGISTRO = None
    log(f"Webcam Note 10+ {VERSION} · scrcpy {VERSION_SCRCPY} · {time.strftime('%Y-%m-%d')}")
    if not ADB.exists() or not SERVIDOR_LOCAL.exists():
        log(f"Falta scrcpy en {SCRCPY}.")
        return 1
    try:
        if args.listar:
            if not esperar_movil():
                return 1
            d = datos_movil()
            log(f"Móvil: {d['modelo']} ({d['nombre']}) · Android {d['android']} (SDK {d['sdk']})")
            log("Cámaras y tamaños que declara el móvil:\n" + listar_camaras())
            return 0
        gestor = Gestor(args)
        gestor.iniciar()
        if args.diagnostico:
            return diagnostico(args, gestor)
        return emitir_webcam(args, gestor)
    except KeyboardInterrupt:
        log("Cerrando…")
        return 0
    finally:
        _PARAR.set()
        time.sleep(0.3)
        s = getattr(locals().get("gestor"), "sesion", None)
        if s:
            s.cerrar()


if __name__ == "__main__":
    sys.exit(main())
