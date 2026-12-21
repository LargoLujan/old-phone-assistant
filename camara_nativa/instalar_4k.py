"""Instala la fuente de vídeo nueva de la cámara «Note 10+» (la que ofrece 4K solo con el interruptor «4K» de la
app) en un solo paso, sin cortar nada a medias:
  1) comprueba que el fondo desenfocado está en «Ninguno» (si no, la webcam la tiene el ayudante del fondo);
  2) le pide la webcam al asistente («dejar»), para que nada la tenga abierta mientras se copia;
  3) lanza instalar_camara.ps1 como administrador (el aviso de Windows, UAC, lo acepta el usuario);
  4) le devuelve la webcam al asistente («usar»), se haya instalado o no;
  5) enseña el final de instalacion.log y comprueba que la DLL instalada es la nueva.
Uso (con el Python del asistente):  <carpeta>\\webcam\\.venv\\Scripts\\python.exe instalar_4k.py [--prueba]
--prueba hace todo menos el paso 3 (sin UAC), para comprobar el resto.
La clave del asistente se lee de su fichero y no se enseña nunca."""
from __future__ import annotations

import hashlib
import json
import subprocess
import sys
import time
from pathlib import Path

RAIZ = Path(__file__).resolve().parents[1]   # la carpeta del proyecto
import webcam_fondo as wf  # noqa: E402

AQUI = Path(__file__).resolve().parent
NUEVA = AQUI / "fuente" / "x64" / "Release" / "VCamSampleSource.dll"
INSTALADA = Path(r"C:\Program Files\Note10Cam\Note10CamFuente.dll")
ESTADO_FONDO = RAIZ / "nativo" / "puente_portatil" / "webcam_fondo_estado.json"


def huella(p: Path) -> str:
    return hashlib.sha256(p.read_bytes()).hexdigest().upper() if p.exists() else ""


def estado_webcam(asis: wf.Asistente) -> str:
    return (asis.estado().get("webcam") or {}).get("estado", "")


def main() -> int:
    prueba = "--prueba" in sys.argv
    if huella(INSTALADA) == huella(NUEVA):
        print("La fuente nueva ya está instalada: el interruptor «4K» de la app ya vale.")
        return 0
    try:
        fondo = json.loads(ESTADO_FONDO.read_text(encoding="utf-8")).get("estado", "terminado")
    except (OSError, ValueError):
        fondo = "terminado"
    if fondo != "terminado":
        print("El fondo desenfocado está en marcha: ponlo en «Ninguno» en la app (Cámara) y vuelve a lanzarlo.")
        return 1
    try:
        asis = wf.Asistente()
        antes = estado_webcam(asis)
    except (RuntimeError, OSError, KeyError, ValueError) as e:
        print(f"El asistente de la webcam no contesta ({e}): no instalo nada.")
        return 1
    if antes != "apagada":
        print("Quito la webcam de Windows un momento…")
        asis.accion("dejar")
        for _ in range(40):
            if estado_webcam(asis) == "apagada":
                break
            time.sleep(0.5)
    codigo = 0
    try:
        if prueba:
            print("(prueba: no lanzo el instalador)")
        else:
            print("Acepta el aviso de Windows (UAC) para instalar…")
            orden = (f"try {{ $p = Start-Process powershell -Verb RunAs -Wait -PassThru -ArgumentList "
                     f"'-NoProfile -ExecutionPolicy Bypass -File \"{AQUI / 'instalar_camara.ps1'}\"'; "
                     f"exit $p.ExitCode }} catch {{ exit 2 }}")
            codigo = subprocess.run(["powershell", "-NoProfile", "-Command", orden]).returncode
    finally:
        if antes != "apagada":
            try:
                asis.accion("usar")
                print("Webcam devuelta al asistente.")
            except RuntimeError as e:
                print(f"OJO: no pude devolverle la webcam al asistente ({e}): pulsa «Usar» en la app.")
    if prueba:
        return 0
    if codigo == 2:
        print("No se instaló: el aviso de Windows se canceló.")
        return 1
    log = AQUI / "instalacion.log"
    if log.exists():
        print("--- instalacion.log ---")
        print("\n".join(log.read_text(encoding="utf-8", errors="replace").splitlines()[-8:]))
    if huella(INSTALADA) == huella(NUEVA):
        print("Instalada. El interruptor «4K» de la app ya vale (apagado: Windows no ve 4K).")
        return 0
    print("No quedó instalada (mira instalacion.log). Lo de antes sigue como estaba.")
    return 1


if __name__ == "__main__":
    sys.exit(main())
