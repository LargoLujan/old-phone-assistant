"""Envía cuadros a la cámara «Note 10+» nativa de Windows 11 por memoria compartida.

La fuente de vídeo (camara_nativa\\fuente\\VCamSampleSource, cargada por el servicio de cámaras de
Windows) crea la sección «Global\\Note10Cam_v1» cuando una aplicación abre la cámara. Aquí solo se
ABRE (nunca se crea: si no existe, no hay nadie mirando). En pruebas dentro de un proceso normal la
sección es «Local\\Note10Cam_v1».

Cabecera (mismo orden que SharedFrames.h):
   0 magic u32   4 version u32   8 wantWidth u32  12 wantHeight u32  16 wantFormat u32  20 streaming u32
  24 consumerTick u64  32 consumerFrames u64  40 producerTick u64
  48 frameWidth u32  52 frameHeight u32  56 frameFormat u32  60 frameStride u32
  64 frameSeq u64 (impar mientras se escribe)  72 frameCount u64
Los píxeles empiezan en 4096: NV12 (Y y luego UV intercalado) o BGRA, de arriba abajo.
"""
from __future__ import annotations

import ctypes
import ctypes.wintypes as wt
import struct
import threading

import numpy as np

MAGIA = 0x4331304E
VERSION = 1
CABECERA = 4096
MAX_ANCHO, MAX_ALTO = 3840, 2160
TOTAL = CABECERA + MAX_ANCHO * MAX_ALTO * 4
NV12, RGB32 = 1, 2
RANGO_MOVIL = "JPEG"  # rango real del vídeo del Note: completo (0-255), aunque venga marcado como limitado
NOMBRES = ("Global\\Note10Cam_v1", "Local\\Note10Cam_v1")

_k32 = ctypes.WinDLL("kernel32", use_last_error=True)
_k32.OpenFileMappingW.restype = wt.HANDLE
_k32.OpenFileMappingW.argtypes = [wt.DWORD, wt.BOOL, wt.LPCWSTR]
_k32.MapViewOfFile.restype = ctypes.c_void_p
_k32.MapViewOfFile.argtypes = [wt.HANDLE, wt.DWORD, wt.DWORD, wt.DWORD, ctypes.c_size_t]
_k32.UnmapViewOfFile.argtypes = [ctypes.c_void_p]
_k32.CloseHandle.argtypes = [wt.HANDLE]
_k32.GetTickCount64.restype = ctypes.c_uint64
FILE_MAP_WRITE_READ = 0x0002 | 0x0004


def ahora_ms() -> int:
    """Reloj del sistema en ms (el mismo que usa la fuente, común a todas las sesiones)."""
    return _k32.GetTickCount64()


class CamaraNativa:
    """Escritor de cuadros. Uso: abrir() (repetir hasta True), pedido(), enviar_*()."""

    def __init__(self) -> None:
        self._mapa = None
        self._vista = None
        self._buf: memoryview | None = None
        self._datos: np.ndarray | None = None
        self.nombre: str | None = None
        self._lock = threading.Lock()
        self._ultimo: tuple | None = None      # (ancho, alto, formato, paso, datos) del último cuadro real
        self._congelado: tuple | None = None   # (id del último, versión oscurecida con el aviso)
        from av.video.reformatter import VideoReformatter
        self._reformador = VideoReformatter()
        self._grafo = None       # (clave, grafo de FFmpeg) para girar 90/270 con recorte
        self._n = 0

    @property
    def abierta(self) -> bool:
        return self._buf is not None

    def abrir(self) -> bool:
        if self.abierta:
            return True
        for nombre in NOMBRES:
            h = _k32.OpenFileMappingW(FILE_MAP_WRITE_READ, False, nombre)
            if not h:
                continue
            vista = _k32.MapViewOfFile(h, FILE_MAP_WRITE_READ, 0, 0, 0)
            if not vista:
                _k32.CloseHandle(h)
                continue
            buf = memoryview((ctypes.c_ubyte * TOTAL).from_address(vista)).cast("B")
            magia, version = struct.unpack_from("<II", buf, 0)
            if magia != MAGIA or version != VERSION:
                buf.release()
                _k32.UnmapViewOfFile(vista)
                _k32.CloseHandle(h)
                continue
            self._mapa, self._vista, self._buf, self.nombre = h, vista, buf, nombre
            self._datos = np.frombuffer(buf, dtype=np.uint8, count=TOTAL - CABECERA, offset=CABECERA)
            return True
        return False

    def cerrar(self) -> None:
        self._ultimo = self._congelado = None
        if self._buf is not None:
            self._datos = None
            self._buf.release()
            self._buf = None
            _k32.UnmapViewOfFile(self._vista)
            _k32.CloseHandle(self._mapa)
            self._mapa = self._vista = None

    def pedido(self) -> dict:
        """Lo que pide la aplicación que mira: tamaño, formato, si está en marcha y hace cuánto pidió."""
        b = self._buf
        ancho, alto, formato, en_marcha = struct.unpack_from("<IIII", b, 8)
        tick_consumidor, cuadros_consumidos = struct.unpack_from("<QQ", b, 24)
        fps = struct.unpack_from("<I", b, 80)[0] or 30  # la fuente de antes del 7-12-2026 no lo escribe
        return {
            "ancho": ancho, "alto": alto, "fps": fps,
            "formato": "nv12" if formato == NV12 else "bgra" if formato == RGB32 else None,
            "en_marcha": bool(en_marcha),
            "ms_desde_consumo": max(0, ahora_ms() - tick_consumidor) if tick_consumidor else None,
            "cuadros_consumidos": cuadros_consumidos,
        }

    def _escribir(self, ancho: int, alto: int, formato: int, paso: int, filas: np.ndarray,
                  guardar: bool = True) -> None:
        with self._lock:  # el hilo del vídeo y el de la imagen congelada no escriben a la vez
            self._escribir_sin_cerrojo(ancho, alto, formato, paso, filas)
            if guardar:
                self._ultimo = (ancho, alto, formato, paso, filas)

    def _escribir_sin_cerrojo(self, ancho: int, alto: int, formato: int, paso: int, filas: np.ndarray) -> None:
        b = self._buf
        sec = struct.unpack_from("<Q", b, 64)[0]
        impar = sec + 1 if sec % 2 == 0 else sec + 2
        struct.pack_into("<Q", b, 64, impar)
        n = filas.size
        self._datos[:n] = filas.reshape(-1)
        struct.pack_into("<IIII", b, 48, ancho, alto, formato, paso)
        struct.pack_into("<Q", b, 40, ahora_ms())
        cuenta = struct.unpack_from("<Q", b, 72)[0]
        struct.pack_into("<Q", b, 72, cuenta + 1)
        struct.pack_into("<Q", b, 64, impar + 1)

    def enviar_nv12(self, nv12: np.ndarray) -> None:
        """nv12: matriz uint8 (alto*3/2, ancho), como la da PyAV con to_ndarray() en formato nv12."""
        alto = nv12.shape[0] * 2 // 3
        ancho = nv12.shape[1]
        self._escribir(ancho, alto, NV12, ancho, np.ascontiguousarray(nv12))

    def enviar_bgra(self, bgra: np.ndarray) -> None:
        """bgra: matriz uint8 (alto, ancho, 4)."""
        alto, ancho = bgra.shape[:2]
        self._escribir(ancho, alto, RGB32, ancho * 4, np.ascontiguousarray(bgra))

    def enviar_congelado(self, texto: str = "Reconectando cámara…") -> bool:
        """Repite el último cuadro real, oscurecido y con un aviso, para que la aplicación no vea negro
        mientras el móvil vuelve tras un corte del cable. False si no hay cuadro del tamaño que se pide."""
        ultimo = self._ultimo
        if ultimo is None or not self.abierta:
            return False
        ancho, alto, formato, paso, datos = ultimo
        p = self.pedido()
        if (p["ancho"], p["alto"], p["formato"]) != (ancho, alto, "nv12" if formato == NV12 else "bgra"):
            return False
        if self._congelado is None or self._congelado[0] is not datos or self._congelado[2] != texto:
            self._congelado = (datos, _con_aviso(datos, ancho, alto, formato, texto), texto)
        self._escribir(ancho, alto, formato, paso, self._congelado[1], guardar=False)
        return True

    def _girado(self, frame, ancho: int, alto: int, girar: int, formato: str) -> np.ndarray:
        """Móvil en vertical: se queda con la franja central del cuadro del móvil que, girada 90° (girar=90,
        en el sentido del reloj) o 270°, llena el tamaño pedido; la reduce y la gira, todo con los filtros de
        FFmpeg (unos 4 ms por cuadro a 4K). Mismo arreglo de rango que en enviar_frame."""
        from fractions import Fraction
        from av.filter import Graph
        w, h = frame.width, frame.height
        clave = (w, h, frame.format.name, ancho, alto, girar, formato)
        if self._grafo is None or self._grafo[0] != clave:
            g = Graph()
            src = g.add_buffer(width=w, height=h, format=frame.format.name, time_base=Fraction(1, 30))
            franja = min(w, (h * alto // ancho) // 2 * 2)   # lo que mide en el cuadro original
            x = (w - franja) // 2 // 2 * 2
            rango = "tv" if formato == "nv12" else "pc"
            nodos = [g.add("crop", f"{franja}:{h}:{x}:0"),
                     g.add("scale", f"{alto}:{ancho}:flags=area:in_range=pc:out_range={rango}"
                                    ":in_color_matrix=bt709:out_color_matrix=bt709"),
                     g.add("transpose", "clock" if girar == 90 else "cclock"),
                     g.add("format", formato), g.add("buffersink")]
            src.link_to(nodos[0])
            for a, b in zip(nodos, nodos[1:]):
                a.link_to(b)
            g.configure()
            self._grafo = (clave, g)
        g = self._grafo[1]
        frame.pts = self._n
        self._n += 1
        g.push(frame)
        return g.pull().to_ndarray()

    def enviar_frame(self, frame, girar: int = 0, espejo: bool = False) -> bool:
        """Convierte un av.VideoFrame al tamaño y formato que pide la aplicación y lo envía
        (girar: 0, 90, 180 o 270 grados en el sentido del reloj; con 90 y 270, móvil en vertical, se recorta
        la franja central; espejo: voltear en horizontal).

        Devuelve False si nadie está pidiendo cuadros (no se envía nada)."""
        p = self.pedido()
        if not p["en_marcha"] or not p["formato"] or not p["ancho"]:
            return False
        ancho, alto = p["ancho"], p["alto"]
        if girar in (90, 270):
            datos = self._girado(frame, ancho, alto, girar, p["formato"])
            if espejo:
                if p["formato"] == "nv12":
                    y = datos[:alto][:, ::-1]
                    uv = datos[alto:].reshape(alto // 2, ancho // 2, 2)[:, ::-1]
                    datos = np.concatenate([y, uv.reshape(alto // 2, ancho)])
                else:
                    datos = datos[:, ::-1]
            if p["formato"] == "nv12":
                self.enviar_nv12(datos)
            else:
                self.enviar_bgra(datos)
            return True
        # El Note manda rango completo (negro = 0) aunque lo marque como limitado (negro = 16), y Windows
        # da por hecho el limitado en NV12: sin convertir, las sombras se van a negro y las luces se queman
        # (medido el 7-12-2026: escena oscura con el 99 % de los píxeles entre 0 y 2).
        reduce = ancho < frame.width or alto < frame.height
        convertido = self._reformador.reformat(
            frame, width=ancho, height=alto, format=p["formato"],
            src_colorspace="ITU709", src_color_range=RANGO_MOVIL,
            dst_color_range="MPEG" if p["formato"] == "nv12" else "JPEG",
            interpolation="AREA" if reduce else "BICUBIC")
        datos = convertido.to_ndarray()
        if p["formato"] == "nv12":
            if girar == 180 or espejo:
                y = datos[:alto]
                uv = datos[alto:].reshape(alto // 2, ancho // 2, 2)
                if girar == 180:
                    y, uv = y[::-1, ::-1], uv[::-1, ::-1]
                if espejo:
                    y, uv = y[:, ::-1], uv[:, ::-1]
                datos = np.concatenate([y, uv.reshape(alto // 2, ancho)])
            self.enviar_nv12(datos)
        else:
            if girar == 180:
                datos = datos[::-1, ::-1]
            if espejo:
                datos = datos[:, ::-1]
            self.enviar_bgra(datos)
        return True


def _con_aviso(datos: np.ndarray, ancho: int, alto: int, formato: int, texto: str) -> np.ndarray:
    """Copia oscurecida del cuadro con el texto en una franja en el centro."""
    from PIL import Image, ImageDraw, ImageFont
    try:
        fuente = ImageFont.truetype("segoeui.ttf", max(14, alto // 16))
    except OSError:
        fuente = ImageFont.load_default(size=max(14, alto // 16))
    mascara = Image.new("L", (ancho, alto), 0)
    ImageDraw.Draw(mascara).text((ancho / 2, alto / 2), texto, font=fuente, fill=255, anchor="mm")
    m = np.asarray(mascara) > 127
    y0, y1 = int(alto * 0.42), int(alto * 0.58)
    if formato == NV12:
        out = datos.copy()
        y = out[:alto]
        y[:] = (y.astype(np.uint16) * 45 // 100).astype(np.uint8)
        uv = out[alto:]  # bajar también el color, si no sale más chillón en vez de más oscuro
        uv[:] = (128 + (uv.astype(np.int16) - 128) * 45 // 100).astype(np.uint8)
        y[y0:y1] = 16  # franja oscura
        y[m] = 235
        out[alto + y0 // 2:alto + y1 // 2] = 128  # sin color en la franja
        return out
    out = datos.copy()
    out[:, :, :3] = (out[:, :, :3].astype(np.uint16) * 45 // 100).astype(np.uint8)
    out[y0:y1, :, :3] = 0
    out[m, :3] = 255
    return out
