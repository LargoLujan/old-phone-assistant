"""retorno.py: la ventana de la llamada de Teams, en pequeño, en la pantalla del móvil (9-12-2026, puente 1.8.0).

Para ver a quien habla justo debajo de la lente del Note mientras se mira a cámara. Lo arranca el puente con
«retorno empezar» (la pantalla «Modo llamada» de la app) y lo para con su evento «parar».

- Busca las ventanas de Teams por su programa (ms-teams.exe o Teams.exe), sin leer sus títulos ni guardar nada.
  Sigue a la última que estuvo delante; «siguiente» pasa a la otra y deja de seguir a la de delante.
- Copia la ventana aunque esté tapada (PrintWindow con PW_RENDERFULLCONTENT) y la reduce con GDI a 640x360 (con
  bandas negras si no es 16:9). Minimizada no se puede copiar: lo dice.
- La codifica en H.264 con la gráfica (h264_amf; si no, h264_mf; si no, libx264) a 10 cuadros/s y la manda a la app
  por adb (adb forward tcp:0 localabstract:note10mando_retorno). No guarda imágenes ni registra títulos.

Mensajes a la app: 1 byte de tipo + 4 bytes de longitud (little-endian) + datos.
  b"E" estado (texto UTF-8; vacío cuando hay imagen), b"C" tamaño ("640 360"), b"V" un cuadro H.264 (Annex B).
La app contesta un 0x00 al conectar (prueba de que escucha: adb acepta aunque no haya nadie).

Pruebas (nunca con la ventana de Teams):
    python retorno.py --hwnd N --archivo C:\\...\\prueba.h264 --segundos 10     sin móvil, a un fichero
    python retorno.py --hwnd N --serie <serie del móvil> --segundos 30               a la app
"""
from __future__ import annotations

import argparse
import ctypes
import ctypes.wintypes as wt
import os
import socket
import struct
import subprocess
import sys
import time
from fractions import Fraction
from pathlib import Path

import av
import numpy as np

VERSION = "1.0.1"
# 1.0.1 (9-12-2026): adb se busca junto al paquete (dos carpetas por encima de este fichero), no en una ruta fija
ADB = str(Path(__file__).resolve().parents[2] / "scrcpy-win64-v5.0.1" / "adb.exe")
ENCHUFE = "note10mando_retorno"
ANCHO, ALTO, FPS = 640, 360, 10
PROGRAMAS = {"ms-teams.exe", "teams.exe"}
SIN_VENTANA = 0x08000000

user32 = ctypes.WinDLL("user32", use_last_error=True)
gdi32 = ctypes.WinDLL("gdi32", use_last_error=True)
k32 = ctypes.WinDLL("kernel32", use_last_error=True)
dwm = ctypes.WinDLL("dwmapi")

WNDENUMPROC = ctypes.WINFUNCTYPE(wt.BOOL, wt.HWND, wt.LPARAM)
user32.EnumWindows.argtypes = [WNDENUMPROC, wt.LPARAM]
user32.GetWindowThreadProcessId.argtypes = [wt.HWND, ctypes.POINTER(wt.DWORD)]
user32.GetWindowRect.argtypes = [wt.HWND, ctypes.POINTER(wt.RECT)]
user32.IsWindowVisible.argtypes = [wt.HWND]
user32.IsIconic.argtypes = [wt.HWND]
user32.IsWindow.argtypes = [wt.HWND]
user32.GetWindowLongW.argtypes = [wt.HWND, ctypes.c_int]
user32.GetForegroundWindow.restype = wt.HWND
user32.PrintWindow.argtypes = [wt.HWND, wt.HDC, wt.UINT]
user32.GetDC.argtypes = [wt.HWND]
user32.GetDC.restype = wt.HDC
user32.ReleaseDC.argtypes = [wt.HWND, wt.HDC]
gdi32.CreateCompatibleDC.argtypes = [wt.HDC]
gdi32.CreateCompatibleDC.restype = wt.HDC
gdi32.CreateDIBSection.argtypes = [wt.HDC, ctypes.c_void_p, wt.UINT, ctypes.POINTER(ctypes.c_void_p), wt.HANDLE, wt.DWORD]
gdi32.CreateDIBSection.restype = wt.HBITMAP
gdi32.SelectObject.argtypes = [wt.HDC, wt.HGDIOBJ]
gdi32.SelectObject.restype = wt.HGDIOBJ
gdi32.DeleteObject.argtypes = [wt.HGDIOBJ]
gdi32.DeleteDC.argtypes = [wt.HDC]
gdi32.StretchBlt.argtypes = [wt.HDC, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
                             wt.HDC, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int, wt.DWORD]
gdi32.SetStretchBltMode.argtypes = [wt.HDC, ctypes.c_int]
gdi32.SetBrushOrgEx.argtypes = [wt.HDC, ctypes.c_int, ctypes.c_int, ctypes.c_void_p]
gdi32.PatBlt.argtypes = [wt.HDC, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int, wt.DWORD]
k32.OpenProcess.restype = wt.HANDLE
k32.OpenProcess.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]
k32.QueryFullProcessImageNameW.argtypes = [wt.HANDLE, wt.DWORD, wt.LPWSTR, ctypes.POINTER(wt.DWORD)]
k32.CloseHandle.argtypes = [wt.HANDLE]
k32.OpenEventW.restype = wt.HANDLE
k32.OpenEventW.argtypes = [wt.DWORD, wt.BOOL, wt.LPCWSTR]
k32.WaitForSingleObject.argtypes = [wt.HANDLE, wt.DWORD]
k32.WaitForSingleObject.restype = wt.DWORD
k32.ResetEvent.argtypes = [wt.HANDLE]
dwm.DwmGetWindowAttribute.argtypes = [wt.HWND, wt.DWORD, ctypes.c_void_p, wt.DWORD]
user32.GetDpiForWindow.argtypes = [wt.HWND]
user32.MonitorFromWindow.argtypes = [wt.HWND, wt.DWORD]
user32.MonitorFromWindow.restype = wt.HANDLE
shcore = ctypes.WinDLL("shcore")
shcore.GetDpiForMonitor.argtypes = [wt.HANDLE, ctypes.c_int, ctypes.POINTER(wt.UINT), ctypes.POINTER(wt.UINT)]


def factor_dpi(hwnd: int) -> float:
    """Qué parte de su rectángulo real dibuja PrintWindow: 1 si la ventana sabe de escalas (Teams); si no, Windows la
    agranda en pantalla pero PrintWindow la da a su tamaño sin escalar (96/120 = 0,8 con la pantalla al 125 %)."""
    propio = user32.GetDpiForWindow(hwnd) or 96
    x, y = wt.UINT(96), wt.UINT(96)
    if shcore.GetDpiForMonitor(user32.MonitorFromWindow(hwnd, 2), 0, ctypes.byref(x), ctypes.byref(y)) != 0:
        return 1.0
    return min(1.0, propio / max(96, x.value))

PW_RENDERFULLCONTENT = 2
HALFTONE = 4
SRCCOPY = 0x00CC0020
BLACKNESS = 0x00000042
DWMWA_EXTENDED_FRAME_BOUNDS, DWMWA_CLOAKED = 9, 14


class BITMAPINFOHEADER(ctypes.Structure):
    _fields_ = [("biSize", wt.DWORD), ("biWidth", wt.LONG), ("biHeight", wt.LONG), ("biPlanes", wt.WORD),
                ("biBitCount", wt.WORD), ("biCompression", wt.DWORD), ("biSizeImage", wt.DWORD),
                ("biXPelsPerMeter", wt.LONG), ("biYPelsPerMeter", wt.LONG), ("biClrUsed", wt.DWORD),
                ("biClrImportant", wt.DWORD)]


def log(m: str) -> None:
    print(time.strftime("%Y-%m-%d %H:%M:%S"), m, flush=True)


def adb(*a: str, timeout: float = 15) -> subprocess.CompletedProcess:
    return subprocess.run([ADB, *a], capture_output=True, text=True, timeout=timeout, creationflags=SIN_VENTANA)


# ------------------------------------------------------------------ ventanas
_programas: dict[int, str] = {}


def programa_de(pid: int) -> str:
    if pid in _programas:
        return _programas[pid]
    nombre = ""
    h = k32.OpenProcess(0x1000, False, pid)   # PROCESS_QUERY_LIMITED_INFORMATION
    if h:
        b = ctypes.create_unicode_buffer(1024)
        n = wt.DWORD(1024)
        if k32.QueryFullProcessImageNameW(h, 0, b, ctypes.byref(n)):
            nombre = os.path.basename(b.value).lower()
        k32.CloseHandle(h)
    _programas[pid] = nombre
    return nombre


def ventanas_teams() -> tuple[list[int], int]:
    """(ventanas de Teams que se pueden copiar, de mayor a menor; cuántas hay minimizadas). Sin mirar títulos."""
    vistas: list[tuple[int, int]] = []
    minimizadas = [0]

    def cb(hwnd, _):
        if not user32.IsWindowVisible(hwnd):
            return True
        if user32.GetWindowLongW(hwnd, -20) & 0x80:   # WS_EX_TOOLWINDOW
            return True
        oculta = ctypes.c_int(0)
        dwm.DwmGetWindowAttribute(hwnd, DWMWA_CLOAKED, ctypes.byref(oculta), 4)
        if oculta.value:
            return True
        pid = wt.DWORD()
        user32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
        if programa_de(pid.value) not in PROGRAMAS:
            return True
        if user32.IsIconic(hwnd):
            minimizadas[0] += 1
            return True
        r = wt.RECT()
        user32.GetWindowRect(hwnd, ctypes.byref(r))
        w, h = r.right - r.left, r.bottom - r.top
        if w >= 320 and h >= 200:
            vistas.append((w * h, int(hwnd)))
        return True

    user32.EnumWindows(WNDENUMPROC(cb), 0)
    vistas.sort(reverse=True)
    return [h for _, h in vistas], minimizadas[0]


class Captura:
    """PrintWindow de la ventana a su tamaño y StretchBlt (HALFTONE) a ANCHO x ALTO, con bandas negras."""

    def __init__(self) -> None:
        self.pantalla = user32.GetDC(None)
        self.dc_dst = gdi32.CreateCompatibleDC(self.pantalla)
        self.bits_dst = ctypes.c_void_p()
        self.bmp_dst = gdi32.CreateDIBSection(self.dc_dst, ctypes.byref(self._info(ANCHO, ALTO)), 0,
                                              ctypes.byref(self.bits_dst), None, 0)
        gdi32.SelectObject(self.dc_dst, self.bmp_dst)
        gdi32.SetStretchBltMode(self.dc_dst, HALFTONE)
        gdi32.SetBrushOrgEx(self.dc_dst, 0, 0, None)
        self.dc_src = gdi32.CreateCompatibleDC(self.pantalla)
        self.bmp_src = None
        self.tam_src = (0, 0)
        self.encaje = None

    @staticmethod
    def _info(w: int, h: int) -> BITMAPINFOHEADER:
        bi = BITMAPINFOHEADER()
        bi.biSize, bi.biWidth, bi.biHeight, bi.biPlanes, bi.biBitCount = ctypes.sizeof(bi), w, -h, 1, 32
        return bi

    def copiar(self, hwnd: int) -> np.ndarray | None:
        r = wt.RECT()
        if not user32.GetWindowRect(hwnd, ctypes.byref(r)):
            return None
        w, h = r.right - r.left, r.bottom - r.top
        # lo visible, sin los bordes invisibles de Windows 11
        v = wt.RECT()
        if dwm.DwmGetWindowAttribute(hwnd, DWMWA_EXTENDED_FRAME_BOUNDS, ctypes.byref(v), ctypes.sizeof(v)) != 0:
            v = r
        ox, oy = max(0, v.left - r.left), max(0, v.top - r.top)
        vw, vh = min(w - ox, v.right - v.left), min(h - oy, v.bottom - v.top)
        if w <= 0 or h <= 0 or vw <= 0 or vh <= 0:
            return None
        k = factor_dpi(hwnd)
        if k < 1.0:
            ox, oy, vw, vh = round(ox * k), round(oy * k), max(2, round(vw * k)), max(2, round(vh * k))
        if (w, h) != self.tam_src:
            if self.bmp_src:
                gdi32.DeleteObject(self.bmp_src)
            bits = ctypes.c_void_p()
            self.bmp_src = gdi32.CreateDIBSection(self.dc_src, ctypes.byref(self._info(w, h)), 0, ctypes.byref(bits), None, 0)
            if not self.bmp_src:
                self.tam_src = (0, 0)
                return None
            gdi32.SelectObject(self.dc_src, self.bmp_src)
            self.tam_src = (w, h)
        if not user32.PrintWindow(hwnd, self.dc_src, PW_RENDERFULLCONTENT):
            return None
        esc = min(ANCHO / vw, ALTO / vh)
        dw, dh = max(2, round(vw * esc)), max(2, round(vh * esc))
        dx, dy = (ANCHO - dw) // 2, (ALTO - dh) // 2
        if self.encaje != (dx, dy, dw, dh):
            gdi32.PatBlt(self.dc_dst, 0, 0, ANCHO, ALTO, BLACKNESS)
            self.encaje = (dx, dy, dw, dh)
        gdi32.StretchBlt(self.dc_dst, dx, dy, dw, dh, self.dc_src, ox, oy, vw, vh, SRCCOPY)
        gdi32.GdiFlush()
        buf = (ctypes.c_uint8 * (ANCHO * ALTO * 4)).from_address(self.bits_dst.value)
        return np.frombuffer(buf, dtype=np.uint8).reshape(ALTO, ANCHO, 4).copy()

    def cerrar(self) -> None:
        if self.bmp_src:
            gdi32.DeleteObject(self.bmp_src)
        gdi32.DeleteObject(self.bmp_dst)
        gdi32.DeleteDC(self.dc_src)
        gdi32.DeleteDC(self.dc_dst)
        user32.ReleaseDC(None, self.pantalla)


# ------------------------------------------------------------------ codificación
def crear_codificador():
    """El primero que abra y codifique de verdad: AMF (gráfica AMD), Media Foundation, x264 (CPU)."""
    candidatos = (
        ("h264_amf", "nv12", {"usage": "ultralowlatency", "quality": "speed", "rc": "cbr", "header_spacing": str(FPS * 2)}),
        ("h264_mf", "nv12", {"rate_control": "cbr", "scenario": "display_remoting", "hw_encoding": "1"}),
        ("libx264", "yuv420p", {"preset": "ultrafast", "tune": "zerolatency"}),
    )
    prueba = av.VideoFrame.from_ndarray(np.zeros((ALTO, ANCHO, 4), np.uint8), format="bgra")
    for nombre, fmt, op in candidatos:
        try:
            c = av.CodecContext.create(nombre, "w")
            c.width, c.height, c.pix_fmt = ANCHO, ALTO, fmt
            c.time_base = Fraction(1, FPS)
            c.framerate = Fraction(FPS, 1)
            c.bit_rate = 800_000
            c.gop_size = FPS * 2
            c.max_b_frames = 0
            c.options = op
            c.open()
            f = prueba.reformat(format=fmt)
            f.pts = 0
            c.encode(f)
            return c, nombre, fmt
        except Exception as e:   # noqa: BLE001 (cualquier fallo: el siguiente)
            log(f"{nombre} no sirve: {type(e).__name__}: {str(e)[:120]}")
    raise RuntimeError("ningún codificador H.264 funciona")


# ------------------------------------------------------------------ salida (móvil o fichero)
class Salida:
    def __init__(self, serie: str | None, archivo: str | None) -> None:
        self.sock = None
        self.f = None
        self.puerto = None
        self.serie = serie
        if archivo:
            self.f = open(archivo, "wb")
            return
        r = adb("-s", serie, "forward", "tcp:0", f"localabstract:{ENCHUFE}")
        if r.returncode != 0 or not r.stdout.strip().isdigit():
            raise RuntimeError(f"adb forward falló: {(r.stderr or r.stdout).strip()[:150]}")
        self.puerto = int(r.stdout.strip())
        self.sock = socket.create_connection(("127.0.0.1", self.puerto), timeout=10)
        if self.sock.recv(1) != b"\x00":
            raise RuntimeError("la app no tiene abierta la pantalla de la llamada")
        self.sock.settimeout(10)

    def mandar(self, tipo: bytes, datos: bytes) -> None:
        if self.f:
            if tipo == b"V":
                self.f.write(datos)
            return
        self.sock.sendall(tipo + struct.pack("<I", len(datos)) + datos)

    def cerrar(self) -> None:
        if self.f:
            self.f.close()
        if self.sock:
            try:
                self.sock.close()
            except OSError:
                pass
        if self.puerto:
            adb("-s", self.serie, "forward", "--remove", f"tcp:{self.puerto}")


class Eventos:
    def __init__(self, base: str | None) -> None:
        self.h = {}
        if base:
            for n in ("parar", "siguiente"):
                h = k32.OpenEventW(0x00100000 | 0x0002, False, f"{base}_{n}")
                if not h:
                    raise RuntimeError(f"no encuentro el evento «{n}» del puente")
                self.h[n] = h

    def tomar(self, n: str) -> bool:
        h = self.h.get(n)
        if h and k32.WaitForSingleObject(h, 0) == 0:
            if n != "parar":
                k32.ResetEvent(h)
            return True
        return False


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--serie")
    ap.add_argument("--evento")
    ap.add_argument("--hwnd", type=int, help="solo para pruebas: esta ventana en vez de Teams")
    ap.add_argument("--archivo", help="solo para pruebas: el H.264 a un fichero en vez de al móvil")
    ap.add_argument("--segundos", type=float, default=0)
    a = ap.parse_args()
    if not a.serie and not a.archivo:
        ap.error("hace falta --serie o --archivo")
    user32.SetProcessDpiAwarenessContext(ctypes.c_void_p(-4))   # tamaños reales con cualquier escala
    log(f"=== retorno {VERSION} (pid {os.getpid()}) ===")
    ev = Eventos(a.evento)
    cod, nombre, fmt = crear_codificador()
    log(f"Codificador: {nombre} ({ANCHO}x{ALTO} a {FPS}/s)")
    salida = None
    for intento in range(10):   # la app abre su enchufe al abrir la pantalla: puede tardar un poco
        try:
            salida = Salida(a.serie, a.archivo)
            break
        except (RuntimeError, OSError) as e:
            log(f"Aún no conecto con la app: {e}")
            if ev.tomar("parar"):
                return 0
            time.sleep(1)
    if salida is None:
        log("No conecté con la app: termino.")
        return 1
    cap = Captura()
    t0 = time.monotonic()
    elegida, seguir_delante = None, a.hwnd is None
    estado = None
    n = 0
    proxima_busqueda = 0.0
    lista: list[int] = []
    minimizadas = 0
    gasto = 0.0
    motivo = "terminado"

    def poner_estado(t: str) -> None:
        nonlocal estado
        if t != estado:
            estado = t
            salida.mandar(b"E", t.encode("utf-8"))

    try:
        salida.mandar(b"C", f"{ANCHO} {ALTO}".encode())
        while not ev.tomar("parar"):
            t = time.monotonic()
            if a.segundos and t - t0 > a.segundos:
                break
            if a.hwnd is not None:
                lista, minimizadas = ([a.hwnd] if user32.IsWindow(a.hwnd) and not user32.IsIconic(a.hwnd) else []), 0
                elegida = lista[0] if lista else None
            elif t >= proxima_busqueda:
                proxima_busqueda = t + 0.5
                lista, minimizadas = ventanas_teams()
                delante = int(user32.GetForegroundWindow() or 0)
                if seguir_delante and delante in lista:
                    elegida = delante
                if elegida not in lista:
                    elegida = lista[0] if lista else None
            if ev.tomar("siguiente") and lista:
                elegida = lista[(lista.index(elegida) + 1) % len(lista)] if elegida in lista else lista[0]
                seguir_delante = False
                log(f"Ventana {lista.index(elegida) + 1} de {len(lista)} (elegida desde el móvil).")
            if elegida is None:
                poner_estado("La ventana de Teams está minimizada" if minimizadas else "Esperando la ventana de Teams…")
                time.sleep(0.5)
                continue
            img = cap.copiar(elegida)
            if img is None:
                poner_estado("No puedo copiar la ventana de Teams")
                time.sleep(0.5)
                continue
            poner_estado("")
            f = av.VideoFrame.from_ndarray(img, format="bgra").reformat(format=fmt)
            f.pts = n
            for p in cod.encode(f):
                salida.mandar(b"V", bytes(p))
            n += 1
            hecho = time.monotonic()
            gasto += hecho - t
            espera = t + 1 / FPS - hecho
            if espera > 0:
                time.sleep(espera)
    except (OSError, socket.timeout) as e:
        motivo = f"la app cerró ({e})"
    finally:
        cap.cerrar()
        salida.cerrar()
    dur = time.monotonic() - t0
    log(f"Fin ({motivo}): {n} cuadros en {dur:.0f} s ({n / dur if dur else 0:.1f}/s), "
        f"{1000 * gasto / max(n, 1):.1f} ms por cuadro (copiar + codificar)")
    return 0


if __name__ == "__main__":
    sys.exit(main())
