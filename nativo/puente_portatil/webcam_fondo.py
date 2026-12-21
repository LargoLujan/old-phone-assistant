"""webcam_fondo.py: la webcam «Note 10+» de Windows con el fondo desenfocado, para el día a día (9-12-2026).

Lo arranca el puente (puente.exe 1.7.0) cuando en la app se elige «Desenfocar» en Fondo, y lo para cuando se elige
«Ninguno» o al pararse el puente. Con «Ninguno» todo sigue como siempre: la webcam la lleva el asistente (scrcpy).

Mientras corre:
- le pide al asistente que deje la webcam (lo mismo que su botón «Dejar de usar») y vigila que no la vuelva a coger;
- tiene abierta su propia sesión de la cámara nativa: la cámara «Note 10+» sigue estando en Windows;
- cuando una aplicación de Windows abre la cámara, pide la imagen al servicio de la app del móvil (WebcamApp, con
  fondo=desenfocar): el móvil gira, recorta a la persona, desenfoca el fondo y codifica; el portátil solo decodifica
  en su gráfica y copia (como pruebas_mando/webcam_app.py, sin las mediciones);
- la lente, el giro y el espejo son los del asistente (los de la sección Cámara de la app); si cambian mientras se
  usa, se rehace la conexión con el móvil;
- con fondo, el móvil hace como mucho 1080p: si Windows pide 4K, el portátil lo amplía (con 4K y fondo el móvil se
  calentaba y bajaba de ritmo a los ~13 min, medido el 8-12);
- al terminar, si la webcam estaba puesta, se la devuelve al asistente (sin fondo).

Desde la 1.1.0 (puente 1.8.0, 9-12-2026) también lleva los efectos, que calcula el móvil: fondo de réflex, encuadre
automático, luz de relleno, exposición por la cara y menos ruido. Los lee de fondo.txt (primera línea, el fondo;
debajo, encuadre=1, luz=60...) y, si cambian mientras se usa, rehace la conexión con el móvil.

El puente le habla con tres eventos con nombre (<base>_parar, <base>_usar, <base>_dejar) y lee su estado en un JSON
(--estado). La clave de la página del asistente se lee aquí, de asistente_ajustes.json, y no sale ni en la línea de
órdenes ni en el registro. Usa el Python del asistente (trae PyAV):
    <carpeta>\\webcam\\.venv\\Scripts\\python.exe webcam_fondo.py --evento Local\\X --estado C:\\...\\estado.json
"""
from __future__ import annotations

import argparse
import ctypes
import json
import os
import re
import socket
import struct
import subprocess
import sys
import threading
import time
import urllib.request
from pathlib import Path

# 1.1.1 (9-12-2026): la raíz es la del paquete (dos carpetas por encima de este fichero), en cualquier PC
RAIZ = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(RAIZ / "webcam"))

import av  # noqa: E402
from av.codec.hwaccel import HWAccel  # noqa: E402
from camara_nativa import CamaraNativa  # noqa: E402

VERSION = "1.2.0"
FONDO_TXT = Path(__file__).with_name("fondo.txt")   # lo elegido en la app (lo escribe el puente 1.8.0)
ADB = str(RAIZ / "scrcpy-win64-v5.0.1" / "adb.exe")
MOVIL_TXT = Path(__file__).with_name("movil.txt")   # el móvil que adoptó el puente
CONTROL = Path(os.environ.get("ProgramFiles", r"C:\Program Files")) / "Note10Cam" / "note10cam.exe"
ENCHUFE = "note10mando_webcam"
PUERTO_ASISTENTE = 8797
SIN_VENTANA = 0x08000000
CONFIG = 1 << 62
ANCHO_MAX_FONDO = 1920      # con fondo, el móvil no pasa de 1080p (ver arriba)
FPS_MAX_FONDO = 30          # el recorte y el desenfoque van a 30 (60 solo sin fondo, con el asistente)

_k32 = ctypes.WinDLL("kernel32", use_last_error=True)
_k32.OpenEventW.restype = ctypes.c_void_p
_k32.OpenEventW.argtypes = [ctypes.c_uint32, ctypes.c_bool, ctypes.c_wchar_p]
_k32.SetEvent.argtypes = [ctypes.c_void_p]
_k32.ResetEvent.argtypes = [ctypes.c_void_p]
_k32.CloseHandle.argtypes = [ctypes.c_void_p]
_k32.WaitForSingleObject.argtypes = [ctypes.c_void_p, ctypes.c_uint32]
_k32.WaitForSingleObject.restype = ctypes.c_uint32
SINCRONIZAR, MODIFICAR = 0x00100000, 0x0002


def log(m: str) -> None:
    print(time.strftime("%Y-%m-%d %H:%M:%S"), m, flush=True)


def leer_efectos() -> dict:
    """fondo.txt como lo escribe el puente 1.8.0 (con la 1.7.0, solo la primera línea)."""
    e = {"fondo": "ninguno", "encuadre": False, "luz": 0, "cara": False, "ruido": False}
    try:
        lineas = FONDO_TXT.read_text(encoding="utf-8", errors="replace").splitlines()
    except OSError:
        return e
    for n, l in enumerate(lineas):
        l = l.strip()
        if n == 0:
            if l in ("desenfocar", "reflex"):
                e["fondo"] = l
        elif l in ("encuadre=1", "cara=1", "ruido=1"):
            e[l[:-2]] = True
        elif l.startswith("luz=") and l[4:].isdigit():
            e["luz"] = max(0, min(100, int(l[4:])))
    return e


def texto_efectos(e: dict) -> str:
    """Para el registro, en castellano."""
    t = {"ninguno": "sin fondo", "desenfocar": "fondo desenfocado", "reflex": "fondo de réflex"}[e["fondo"]]
    extra = [n for n, k in (("encuadre", "encuadre"), ("exposición por la cara", "cara"), ("menos ruido", "ruido")) if e[k]]
    if e["luz"]:
        extra.append(f"luz {e['luz']}")
    return ", ".join([t] + extra)


def adb(*a: str, timeout: float = 20) -> subprocess.CompletedProcess:
    return subprocess.run([ADB, *a], capture_output=True, text=True, timeout=timeout, creationflags=SIN_VENTANA)


def serie_del_movil() -> str:
    """El número de serie del móvil que adoptó el puente (movil.txt, junto a él; puente 1.9.0)."""
    try:
        s = MOVIL_TXT.read_text(encoding="utf-8").strip()
    except OSError:
        return ""
    return s if re.fullmatch(r"[A-Za-z0-9._-]{4,64}", s) else ""


def buscar_note() -> str:
    """El móvil del puente entre los aparatos de adb; mejor el cable que la WiFi (como el puente). Sin movil.txt,
    el primero que haya (el puente aún no ha adoptado ninguno)."""
    try:
        r = adb("devices", "-l", timeout=10)
    except Exception:
        return ""
    series = [l.split()[0] for l in r.stdout.splitlines()[1:] if " device " in l]
    series.sort(key=lambda s: ":" in s or s.startswith("adb-"))   # el cable primero
    buscada = serie_del_movil()
    if not buscada:
        return series[0] if series else ""
    for s in series:
        if s == buscada:
            return s
        try:
            if adb("-s", s, "shell", "getprop", "ro.serialno", timeout=8).stdout.strip() == buscada:
                return s
        except Exception:
            continue
    return ""


class Eventos:
    """Las órdenes del puente: eventos de reinicio manual que él pone y que aquí se vuelven a quitar."""

    def __init__(self, base: str) -> None:
        self.h = {}
        for n in ("parar", "usar", "dejar"):
            h = _k32.OpenEventW(SINCRONIZAR | MODIFICAR, False, f"{base}_{n}")
            if not h:
                raise RuntimeError(f"no encuentro el evento «{n}» del puente")
            self.h[n] = h

    def puesto(self, n: str) -> bool:
        return _k32.WaitForSingleObject(self.h[n], 0) == 0

    def tomar(self, n: str) -> bool:
        if self.puesto(n):
            _k32.ResetEvent(self.h[n])
            return True
        return False

    def esperar_parar(self, segundos: float) -> bool:
        return _k32.WaitForSingleObject(self.h["parar"], int(segundos * 1000)) == 0


class Estado:
    """El JSON que lee el puente para la sección Cámara de la app. Se escribe solo cuando cambia (y de una vez)."""

    def __init__(self, ruta: str) -> None:
        self.ruta = Path(ruta)
        self.ultimo = ""
        self.datos = {"version": VERSION, "estado": "arrancando", "detalle": "", "pedido": {}, "lente": "",
                      "via": "", "aviso": ""}

    def poner(self, **k) -> None:
        self.datos.update(k)
        if self.datos["estado"] != "en_uso":
            self.datos["pedido"] = {}
        t = json.dumps(self.datos, ensure_ascii=False)
        if t == self.ultimo:
            return
        self.ultimo = t
        tmp = self.ruta.with_suffix(".tmp")
        for _ in range(5):
            try:
                tmp.write_text(t, encoding="utf-8")
                os.replace(tmp, self.ruta)
                return
            except OSError:
                time.sleep(0.05)   # el puente lo está leyendo justo ahora


class Asistente:
    """Su página local, la misma que usa el puente. La clave se queda aquí: ni en pantalla ni en los errores."""

    def __init__(self) -> None:
        self._clave = json.loads((RAIZ / "asistente_ajustes.json").read_text(encoding="utf-8"))["clave"]

    def _pedir(self, ruta: str, datos: dict | None = None, espera: float = 40) -> dict:
        cab = {"X-Note10": "1", "Content-Type": "application/json"} if datos is not None else {}
        cuerpo = json.dumps(datos).encode() if datos is not None else None
        req = urllib.request.Request(f"http://127.0.0.1:{PUERTO_ASISTENTE}/t/{self._clave}/{ruta}",
                                     data=cuerpo, headers=cab)
        try:
            with urllib.request.urlopen(req, timeout=espera) as r:
                return json.loads(r.read())
        except Exception as e:
            raise RuntimeError(f"el asistente no contestó ({type(e).__name__})") from None

    def estado(self) -> dict:
        return self._pedir("estado", espera=5)

    def accion(self, a: str) -> dict:
        return self._pedir("", {"accion": a})


class Vigia:
    """Cada 2 s: los ajustes de la webcam en el asistente (lente, giro, espejo) y que no haya vuelto a coger la
    webcam (si el asistente se reinicia, al ver el móvil la coge solo). «cambio» cuenta los cambios de ajustes."""

    CLAVES = ("camara", "girar", "espejo", "giro_auto")

    def __init__(self, asis: Asistente, primero: dict) -> None:
        self.asis = asis
        self.ajustes = dict(primero.get("ajustes") or {})
        self.efectos = leer_efectos()
        self.cambio = 0
        self.vivo = True
        self.fallos = 0
        self._fin = threading.Event()
        self._hilo = threading.Thread(target=self._bucle, daemon=True, name="vigia")
        self._hilo.start()

    def _bucle(self) -> None:
        while not self._fin.wait(2.0):
            ef = leer_efectos()
            if ef != self.efectos:
                log(f"Efectos cambiados en la app ({texto_efectos(ef)}): rehago la conexión con el móvil.")
                self.efectos = ef
                self.cambio += 1
            try:
                e = self.asis.estado()
            except RuntimeError:
                self.fallos += 1
                self.vivo = self.fallos < 3
                continue
            self.fallos, self.vivo = 0, True
            nuevos = dict(e.get("ajustes") or {})
            if any(nuevos.get(k) != self.ajustes.get(k) for k in self.CLAVES):
                log("Ajustes de la webcam cambiados en la app: rehago la conexión con el móvil.")
                self.cambio += 1
            self.ajustes = nuevos
            if (e.get("webcam") or {}).get("estado") != "apagada" and not self._fin.is_set():
                log("El asistente había vuelto a coger la webcam: se la pido otra vez.")
                try:
                    self.asis.accion("dejar")
                except RuntimeError as ex:
                    log(f"No pude pedírsela: {ex}")

    def parar(self) -> None:
        self._fin.set()
        self._hilo.join(10)


class SesionCamara:
    """note10cam.exe sesion: la cámara «Note 10+» existe en Windows mientras corre (y se cierra si este proceso muere)."""

    def __init__(self) -> None:
        self.p = subprocess.Popen([str(CONTROL), "sesion", "--padre", str(os.getpid())], stdout=subprocess.PIPE,
                                  stderr=subprocess.STDOUT, creationflags=SIN_VENTANA)
        linea: list[bytes] = []
        t = threading.Thread(target=lambda: linea.append(self.p.stdout.readline()), daemon=True)
        t.start()
        t.join(20)
        primera = linea[0].decode("utf-8", errors="replace").strip() if linea else ""
        if not primera.startswith("OK"):
            self.cerrar()
            raise RuntimeError(f"Windows no creó la cámara: {primera or 'sin respuesta'}")
        threading.Thread(target=self._mensajes, daemon=True).start()
        log("Cámara «Note 10+» presente en Windows.")

    def _mensajes(self) -> None:
        for l in self.p.stdout:
            log(f"note10cam: {l.decode('utf-8', errors='replace').strip()}")

    def viva(self) -> bool:
        return self.p.poll() is None

    def cerrar(self) -> None:
        if self.p.poll() is None:
            h = _k32.OpenEventW(MODIFICAR, False, "Local\\Note10Cam_Salir")
            if h:
                _k32.SetEvent(h)
                _k32.CloseHandle(h)
            try:
                self.p.wait(8)
            except subprocess.TimeoutExpired:
                self.p.kill()
            log("Cámara «Note 10+» quitada de Windows.")


def opciones_para(p: dict, ajustes: dict, via: str, ef: dict) -> tuple[str, str, str]:
    """(opciones para el servicio de la app, lente que se usa, aviso para la app)."""
    aviso = ""
    lente = "front" if ajustes.get("camara") == "front" else "back"
    if ajustes.get("camara") == "wide":
        aviso = "Con el fondo va la lente principal: Android no deja el gran angular a las apps"
    mw, mh = p["ancho"], p["alto"]
    if mw > ANCHO_MAX_FONDO:
        mh = round(mh * ANCHO_MAX_FONDO / mw / 2) * 2
        mw = ANCHO_MAX_FONDO
    kbps = max(2000, round(12000 * mw * mh / (1920 * 1080)))
    if via == "wifi":
        # el mismo tope que el asistente por la WiFi de casa (llega floja al Note: con más había bajones)
        kbps = min(kbps, 10000)
    giro = "auto" if ajustes.get("giro_auto") else str(int(ajustes.get("girar", 0)))
    op = (f"lente={lente} ancho={mw} alto={mh} fps={min(p['fps'] or 30, FPS_MAX_FONDO)} kbps={kbps} "
          f"giro={giro} espejo={int(bool(ajustes.get('espejo')))} fondo={ef['fondo']}")
    for k in ("encuadre", "cara", "ruido"):
        if ef[k]:
            op += f" {k}=1"
    if ef["luz"]:
        op += f" luz={ef['luz']}"
    assert len(op) < 199, "la línea de opciones no cabe (máx. 200)"
    return op + "\n", lente, aviso


class Emision:
    """Una conexión con el servicio de la app: recibe, decodifica en la gráfica y entrega a Windows."""

    def __init__(self, cam: CamaraNativa, serie: str, opciones: str) -> None:
        self.cam, self.serie, self.opciones = cam, serie, opciones
        self.sock: socket.socket | None = None
        self.cuadros = 0
        self.razon = ""   # por qué se pidió terminar (la pone seguir())

    def _leer(self, n: int) -> bytes:
        buf = bytearray()
        while len(buf) < n:
            try:
                t = self.sock.recv(n - len(buf))
            except socket.timeout:
                raise EOFError("10 s sin datos del móvil")
            except OSError as e:
                raise EOFError(f"enchufe: {e}")
            if not t:
                raise EOFError("el móvil cerró")
            buf += t
        return bytes(buf)

    def correr(self, seguir, al_primero) -> str:
        """Devuelve por qué terminó (texto corto para el registro)."""
        r = adb("-s", self.serie, "forward", "tcp:0", f"localabstract:{ENCHUFE}")
        if r.returncode != 0 or not r.stdout.strip().isdigit():
            return f"adb forward falló: {(r.stderr or r.stdout).strip()[:150]}"
        puerto = int(r.stdout.strip())
        t0 = time.monotonic()
        primero = ultimo = None
        peor = 0.0
        motivo = ""
        try:
            self.sock = socket.create_connection(("127.0.0.1", puerto), timeout=10)
            # adb acepta aunque nadie escuche en el móvil: el 0x00 es la prueba de que el servicio está
            if self.sock.recv(1) != b"\x00":
                # tras instalar o si Android la cerró: se abre la app (vale con el móvil bloqueado; tras reiniciar el
                # móvil, antes del primer desbloqueo seguramente no arranque) y el siguiente intento ya la encuentra
                adb("-s", self.serie, "shell", "am", "start", "-n", "es.note10.mando/.MainActivity")
                return "el servicio de la app no contestaba: abro la app en el móvil"
            self.sock.sendall(self.opciones.encode())
            nombre = self._leer(64).split(b"\0", 1)[0].decode("utf-8", errors="replace")
            self._leer(4)   # codec
            log(f"Conectado con «{nombre}»: {self.opciones.strip()}")
            ctx = av.CodecContext.create("h264", "r", hwaccel=HWAccel(device_type="d3d11va",
                                                                      allow_software_fallback=True))
            config = b""
            while seguir():
                cab = self._leer(12)
                if cab[0] & 0x80:
                    continue   # cabecera de sesión (ancho y alto del móvil)
                banderas, tam = struct.unpack(">QI", cab)
                datos = self._leer(tam)
                if banderas & CONFIG:
                    config += datos
                    continue
                paquete = av.Packet(config + datos if config else datos)
                config = b""
                for cuadro in ctx.decode(paquete):
                    ahora = time.monotonic()
                    if primero is None:
                        primero = ahora
                        al_primero()
                        log(f"Primer cuadro a {ahora - t0:.2f} s ({cuadro.width}x{cuadro.height}, "
                            f"{'gráfica' if cuadro.format.name == 'nv12' else 'CPU'} del portátil)")
                    elif ultimo is not None:
                        peor = max(peor, ahora - ultimo)
                    ultimo = ahora
                    self.cuadros += 1
                    if cuadro.format.name != "nv12":
                        cuadro = cuadro.reformat(format="nv12")
                    p = self.cam.pedido()
                    if p["formato"] == "nv12" and p["ancho"] == cuadro.width and p["alto"] == cuadro.height:
                        self.cam.enviar_nv12(cuadro.to_ndarray())
                    elif p["formato"] and p["ancho"]:
                        # otro tamaño (4K ampliado desde 1080p) u otro formato (RGB32): lo convierte el portátil.
                        # Lo que manda el móvil es BT.709 de rango limitado
                        c = cuadro.reformat(width=p["ancho"], height=p["alto"], format=p["formato"],
                                            src_colorspace="ITU709", src_color_range="MPEG",
                                            dst_color_range="MPEG" if p["formato"] == "nv12" else "JPEG")
                        if p["formato"] == "nv12":
                            self.cam.enviar_nv12(c.to_ndarray())
                        else:
                            self.cam.enviar_bgra(c.to_ndarray())
        except EOFError as e:
            motivo = str(e)
        except OSError as e:
            motivo = f"conexión: {e}"
        finally:
            if self.sock:
                self.sock.close()
            adb("-s", self.serie, "forward", "--remove", f"tcp:{puerto}")
        motivo = motivo or self.razon or "terminado"
        if primero is not None:
            dur = (ultimo or primero) - primero
            log(f"Fin ({motivo}): {self.cuadros} cuadros en {dur:.0f} s "
                f"({self.cuadros / dur if dur > 0 else 0:.1f}/s), mayor hueco {peor * 1000:.0f} ms")
        return motivo


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--evento", required=True, help="nombre base de los eventos del puente")
    ap.add_argument("--estado", required=True, help="JSON con el estado, para el puente")
    args = ap.parse_args()
    log(f"=== webcam_fondo {VERSION} (pid {os.getpid()}): {texto_efectos(leer_efectos())} ===")
    ev = Eventos(args.evento)
    est = Estado(args.estado)
    est.poner(estado="arrancando")
    asis = Asistente()
    # 1) que el asistente deje la webcam (si no, Windows no deja abrir otra sesión)
    primero = None
    while primero is None:
        try:
            primero = asis.estado()
        except RuntimeError as e:
            est.poner(estado="error", detalle="El asistente de la webcam no está funcionando")
            log(f"Espero al asistente: {e}")
            if ev.esperar_parar(5):
                est.poner(estado="terminado")
                return 0
    if (primero.get("webcam") or {}).get("estado") != "apagada":
        try:
            asis.accion("dejar")
        except RuntimeError as e:
            log(f"No pude pedirle la webcam al asistente: {e}")
        for _ in range(40):
            try:
                if asis.estado()["webcam"]["estado"] == "apagada":
                    break
            except (RuntimeError, KeyError):
                pass
            time.sleep(0.5)
        log("El asistente dejó la webcam.")
    vigia = Vigia(asis, primero)
    encendida = True
    sesion: SesionCamara | None = None
    cam: CamaraNativa | None = None
    reintento = 0.0

    def cerrar_sesion() -> None:
        nonlocal sesion, cam
        if cam:
            cam.cerrar()
            cam = None
        if sesion:
            sesion.cerrar()
            sesion = None

    try:
        while not ev.puesto("parar"):
            if ev.tomar("dejar"):
                encendida = False
                cerrar_sesion()
                log("Webcam quitada de Windows (desde la app).")
            if ev.tomar("usar"):
                encendida = True
                reintento = 0.0
            if not encendida:
                est.poner(estado="apagada", detalle="")
                ev.esperar_parar(0.2)
                continue
            if sesion is None or not sesion.viva():
                if sesion is not None:
                    log("El programa de la cámara se cerró: la vuelvo a poner.")
                    cerrar_sesion()
                if time.monotonic() < reintento:
                    ev.esperar_parar(0.2)
                    continue
                try:
                    sesion = SesionCamara()
                    cam = CamaraNativa()
                except RuntimeError as e:
                    sesion = None
                    est.poner(estado="error", detalle=str(e))
                    log(str(e))
                    reintento = time.monotonic() + 5
                    continue
            if not vigia.vivo:
                est.poner(aviso="El asistente no contesta: la lente y el giro son los últimos que dio")
            if not cam.abrir():   # la sección aparece la primera vez que una app abre la cámara
                est.poner(estado="lista", detalle="")
                ev.esperar_parar(0.2)
                continue

            def activo() -> bool:
                p = cam.pedido()
                return bool(p["en_marcha"] and p["ms_desde_consumo"] is not None and p["ms_desde_consumo"] < 3000)

            if not activo():
                est.poner(estado="lista", detalle="")
                ev.esperar_parar(0.2)
                continue
            # 2) una aplicación de Windows mira: imagen del móvil con el fondo desenfocado
            p = cam.pedido()
            serie = buscar_note()
            if not serie:
                est.poner(estado="error", detalle="El móvil no está conectado")
                cam.enviar_congelado("Esperando al móvil…")
                ev.esperar_parar(1.0)
                continue
            via = "wifi" if ":" in serie else "cable"
            opciones, lente, aviso = opciones_para(p, vigia.ajustes, via, vigia.efectos)
            if est.datos["estado"] == "en_uso":
                # se rehace la conexión (otro efecto, otra lente) con Windows mirando: sigue EN DIRECTO
                est.poner(detalle="", lente=lente, via=via, aviso=aviso)
            else:
                est.poner(estado="arrancando", detalle="", lente=lente, via=via, aviso=aviso)
            cambio = vigia.cambio
            pedido = (p["ancho"], p["alto"], p["formato"], p["fps"])

            def seguir() -> bool:
                if ev.puesto("parar") or ev.puesto("dejar"):
                    emision.razon = "orden del puente"
                elif vigia.cambio != cambio:
                    emision.razon = "ajustes cambiados"
                elif not activo():
                    emision.razon = "Windows soltó la cámara"
                else:
                    q = cam.pedido()
                    if (q["ancho"], q["alto"], q["formato"], q["fps"]) == pedido:
                        return True
                    emision.razon = "Windows pidió otro formato"
                return False

            emision = Emision(cam, serie, opciones)
            # mientras llega la primera imagen de esta conexión (tras cambiar lente, giro o espejo, ~2 s), Windows ve la
            # última imagen oscurecida con un aviso en vez de negro
            llego = threading.Event()
            congelados = [0]

            def congelar() -> None:
                while not llego.wait(0.1):
                    if not cam.enviar_congelado("Cambiando la cámara…"):
                        return
                    congelados[0] += 1

            def al_primero() -> None:
                llego.set()
                est.poner(estado="en_uso", pedido={"ancho": p["ancho"], "alto": p["alto"], "fps": p["fps"]})

            threading.Thread(target=congelar, daemon=True).start()
            try:
                motivo = emision.correr(seguir, al_primero)
            finally:
                llego.set()
            if congelados[0]:
                log(f"Mientras volvía el móvil, Windows vio la última imagen congelada ({congelados[0]} veces).")
            if emision.cuadros == 0:
                log(f"Sin imagen del móvil: {motivo}")
                if activo() and not ev.puesto("parar"):
                    est.poner(estado="error", detalle="No llega imagen del móvil; lo vuelvo a intentar")
                    cam.enviar_congelado("Reconectando cámara…")
                    ev.esperar_parar(2.0)
    except Exception as e:   # que el puente vea el fallo, y devolver la webcam igualmente
        log(f"FALLO: {type(e).__name__}: {e}")
        est.poner(estado="error", detalle=f"Fallo del fondo: {type(e).__name__}")
    finally:
        vigia.parar()
        cerrar_sesion()
        if encendida:
            try:
                r = asis.accion("usar")
                log(f"Webcam devuelta al asistente (sin fondo): {r.get('resultado')}")
            except RuntimeError as e:
                log(f"OJO: no pude devolver la webcam al asistente ({e}).")
        est.poner(estado="terminado", detalle="")
        log("Fondo desenfocado parado.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
