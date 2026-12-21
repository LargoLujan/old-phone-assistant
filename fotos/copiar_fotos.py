#!/usr/bin/env python3
"""
Copia las fotos y vídeos del Note 10+ al Escritorio, por cable USB con ADB.

Nunca borra ni cambia nada en el móvil: solo lee y copia (adb pull -a conserva las fechas).
Si se corta, se vuelve a lanzar y sigue donde iba (salta lo ya copiado con el mismo tamaño).

Uso:
  python copiar_fotos.py --inventario   cuenta qué hay y dónde, sin copiar nada
  python copiar_fotos.py --copiar       inventario + copia a «Escritorio\\Fotos Note 10+» + verificación
  python copiar_fotos.py --verificar    compara lo copiado con el móvil (número, tamaño y huellas de muestra)
  python copiar_fotos.py --nuevas       solo lo nuevo desde la última vez (lo hace solo el asistente al enchufar)
"""
from __future__ import annotations

import argparse
import hashlib
import json
import os
import random
import re
import shutil
import subprocess
import sys
import time
from collections import defaultdict
from pathlib import Path

CARPETA = Path(__file__).resolve().parent
ADB = CARPETA.parent / "scrcpy-win64-v5.0.1" / "adb.exe"
REGISTRO = CARPETA / "copiar_fotos.txt"
INVENTARIO = CARPETA / "inventario.json"
# 9-12-2026: en otro PC (el paquete de instalación lo trae puesto) la copia sola de fotos está apagada: sin la lista
# de lo ya copiado copiaría la galería entera al Escritorio de ese PC. Borrar este fichero la enciende.
APAGADA = CARPETA / "copia_apagada.txt"
SIN_VENTANA = 0x08000000
MARGEN_LIBRE = 20 * 1024**3  # deja siempre 20 GB libres en el disco

IMAGENES = ("jpg", "jpeg", "png", "heic", "heif", "webp", "gif", "dng", "bmp", "tif", "tiff")
VIDEOS = ("mp4", "3gp", "3g2", "mov", "mkv", "webm", "avi", "m4v", "mts")

# Grupos que NO se copian por defecto (se cuentan en el inventario igualmente).
NO_COPIAR = {"WhatsApp: estados de otros", "WhatsApp: stickers", "Datos internos de apps"}

# Rutas largas que se acortan en el destino para que sea fácil de mirar.
ATAJOS = [
    ("Android/media/com.whatsapp/WhatsApp/Media/", "WhatsApp/"),
    ("WhatsApp/Media/", "WhatsApp/"),
    ("Android/media/org.telegram.messenger/Telegram/", "Telegram/"),
    ("Android/data/org.telegram.messenger/files/Telegram/", "Telegram/"),
    ("Android/.Trash/com.sec.android.gallery3d/", "Papelera de la galeria/"),
]

_LOG = None


def log(mensaje: str) -> None:
    linea = f"[{time.strftime('%H:%M:%S')}] {mensaje}"
    print(linea, flush=True)
    if _LOG:
        _LOG.write(linea + "\n")
        _LOG.flush()


def adb(*argumentos: str, timeout: float = 600) -> subprocess.CompletedProcess:
    return subprocess.run([str(ADB), *argumentos], capture_output=True, timeout=timeout,
                          creationflags=SIN_VENTANA)


def texto(b: bytes) -> str:
    return b.decode("utf-8", errors="replace")


def gb(n: float) -> str:
    return f"{n / 1024**3:.1f} GB" if n >= 1024**3 else f"{n / 1024**2:.0f} MB"


# --------------------------------------------------------------------------
def comprobar_movil() -> dict:
    lineas = [l.split("\t") for l in texto(adb("devices", timeout=15).stdout).splitlines()[1:] if "\t" in l]
    if os.environ.get("ANDROID_SERIAL"):  # cable y WiFi a la vez: el asistente dice cuál usar
        lineas = [l for l in lineas if l[0] == os.environ["ANDROID_SERIAL"]]
    if len(lineas) != 1 or lineas[0][1] != "device":
        raise SystemExit(f"El móvil no está listo por ADB: {lineas or 'no conectado'}")
    p = lambda n: texto(adb("shell", "getprop", n, timeout=10).stdout).strip()
    return {"modelo": p("ro.product.model"), "android": p("ro.build.version.release")}


def raices() -> list[tuple[str, str]]:
    """[(etiqueta en el destino, ruta en el móvil)]: la memoria interna y cada tarjeta SD."""
    lista = [("", "/storage/emulated/0")]
    for nombre in texto(adb("shell", "ls", "/storage", timeout=15).stdout).split():
        if re.fullmatch(r"[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}", nombre):
            lista.append((f"Tarjeta SD {nombre}", f"/storage/{nombre}"))
    return lista


def buscar(raiz: str) -> list[tuple[int, int, str]]:
    patrones = " -o ".join(f"-iname '*.{e}'" for e in IMAGENES + VIDEOS)
    orden = (f"find '{raiz}' -type f \\( {patrones} \\) "
             "! -path '*/.thumbnails/*' ! -path '*/.Thumbnails/*' ! -path '*/cache/*' ! -path '*/.cache/*' "
             "-exec stat -c '%s|%Y|%n' {} + 2>/dev/null")
    r = adb("exec-out", orden, timeout=1800)
    archivos = []
    for linea in texto(r.stdout).splitlines():
        partes = linea.split("|", 2)
        if len(partes) == 3 and partes[0].isdigit():
            archivos.append((int(partes[0]), int(partes[1]), partes[2]))
    return archivos


def grupo_de(rel: str) -> str:
    r = rel.lower()
    if r.startswith("android/.trash/"):
        return "Papelera de la galería (borradas hace < 30 días)"
    if "whatsapp" in r:
        if "/.statuses/" in r:
            return "WhatsApp: estados de otros"
        if "stickers" in r:
            return "WhatsApp: stickers"
        return "WhatsApp"
    if "telegram" in r:
        return "Telegram"
    if r.startswith("dcim/camera/"):
        return "Cámara"
    if "screenshot" in r or "screen recording" in r or "screenrecord" in r:
        return "Capturas de pantalla"
    if r.startswith("dcim/"):
        return "DCIM (otras)"
    if r.startswith("download/"):
        return "Descargas"
    if r.startswith("android/"):
        return "Datos internos de apps"
    return "Otras carpetas"


def destino_de(etiqueta: str, rel: str) -> str:
    for prefijo, corto in ATAJOS:
        if rel.startswith(prefijo):
            rel = corto + rel[len(prefijo):]
            break
    return f"{etiqueta}/{rel}" if etiqueta else rel


def inventario() -> dict:
    info = comprobar_movil()
    log(f"Móvil: {info['modelo']} · Android {info['android']}")
    archivos = []
    for etiqueta, raiz in raices():
        log(f"Buscando fotos y vídeos en {etiqueta or 'la memoria interna'} ({raiz})…")
        t = time.monotonic()
        encontrados = buscar(raiz)
        log(f"  {len(encontrados)} archivos en {time.monotonic() - t:.0f} s")
        for tam, mtime, ruta in encontrados:
            rel = ruta[len(raiz):].lstrip("/")
            ext = rel.rsplit(".", 1)[-1].lower()
            archivos.append({"origen": ruta, "rel": rel, "destino": destino_de(etiqueta, rel), "tam": tam,
                             "fecha": mtime, "tipo": "foto" if ext in IMAGENES else "video",
                             "grupo": grupo_de(rel)})
    # Dos orígenes que irían al mismo destino: se distingue el segundo.
    vistos: dict[str, int] = {}
    for a in archivos:
        clave = a["destino"].lower()
        if clave in vistos:
            vistos[clave] += 1
            base, ext = a["destino"].rsplit(".", 1)
            a["destino"] = f"{base} ({vistos[clave]}).{ext}"
        else:
            vistos[clave] = 0
    datos = {"movil": info, "fecha": time.strftime("%Y-%m-%d %H:%M"), "archivos": archivos}
    INVENTARIO.write_text(json.dumps(datos, ensure_ascii=False, indent=1), encoding="utf-8")
    resumen(archivos)
    return datos


def resumen(archivos: list[dict]) -> None:
    grupos = defaultdict(lambda: {"fotos": 0, "videos": 0, "tam": 0, "min": None, "max": None})
    for a in archivos:
        g = grupos[a["grupo"]]
        g["fotos" if a["tipo"] == "foto" else "videos"] += 1
        g["tam"] += a["tam"]
        g["min"] = a["fecha"] if g["min"] is None else min(g["min"], a["fecha"])
        g["max"] = a["fecha"] if g["max"] is None else max(g["max"], a["fecha"])
    log("INVENTARIO por grupo (fotos | vídeos | tamaño | fechas | ¿se copia?):")
    total = copia = 0
    for nombre, g in sorted(grupos.items(), key=lambda x: -x[1]["tam"]):
        f = lambda t: time.strftime("%Y-%m", time.localtime(t)) if t else "-"
        se_copia = nombre not in NO_COPIAR
        total += g["tam"]
        copia += g["tam"] if se_copia else 0
        log(f"  {nombre:<48} {g['fotos']:>6} | {g['videos']:>5} | {gb(g['tam']):>9} | "
            f"{f(g['min'])} → {f(g['max'])} | {'sí' if se_copia else 'no'}")
    log(f"  TOTAL encontrado: {gb(total)} · se copia: {gb(copia)}")
    # Desglose de los grupos «cajón de sastre», para decidir con datos qué es de verdad suyo.
    for nombre in ("Otras carpetas", "DCIM (otras)", "Datos internos de apps", "WhatsApp"):
        carpetas = defaultdict(lambda: [0, 0])
        for a in archivos:
            if a["grupo"] == nombre:
                clave = "/".join(a["rel"].split("/")[:-1][:4]) or "(raíz)"
                carpetas[clave][0] += 1
                carpetas[clave][1] += a["tam"]
        if carpetas:
            log(f"  Desglose de «{nombre}»:")
            for c, (n, t) in sorted(carpetas.items(), key=lambda x: -x[1][1])[:15]:
                log(f"     {n:>6} · {gb(t):>9} · {c}")


# --------------------------------------------------------------------------
def carpeta_destino() -> Path:
    escritorio = Path(os.path.expandvars(r"%USERPROFILE%"))
    try:  # la ruta real del Escritorio (está redirigida a otra carpeta)
        import ctypes
        from ctypes import wintypes
        buf = ctypes.create_unicode_buffer(wintypes.MAX_PATH)
        ctypes.windll.shell32.SHGetFolderPathW(None, 0x0010, None, 0, buf)  # CSIDL_DESKTOPDIRECTORY
        escritorio = Path(buf.value)
    except Exception:
        escritorio = escritorio / "Desktop"
    return escritorio / "Fotos Note 10+"


def copiar(datos: dict) -> None:
    base = carpeta_destino()
    pendientes = []
    for a in datos["archivos"]:
        if a["grupo"] in NO_COPIAR:
            continue
        local = base / a["destino"]
        if local.exists() and local.stat().st_size == a["tam"]:
            continue
        pendientes.append(a)
    total = sum(a["tam"] for a in pendientes)
    libre = shutil.disk_usage(base.anchor).free
    log(f"Destino: {base}")
    log(f"Por copiar: {len(pendientes)} archivos, {gb(total)} · libre en el disco: {gb(libre)}")
    if total > libre - MARGEN_LIBRE:
        raise SystemExit("No cabe dejando 20 GB libres. No copio nada.")

    # adb pull con varios orígenes a la misma carpeta de destino, en tandas cortas.
    por_carpeta: dict[Path, list[dict]] = defaultdict(list)
    for a in pendientes:
        por_carpeta[(base / a["destino"]).parent].append(a)
    hecho = 0
    t0 = time.monotonic()
    ultimo_aviso = 0.0
    for carpeta, lista in sorted(por_carpeta.items()):
        carpeta.mkdir(parents=True, exist_ok=True)
        tanda: list[dict] = []
        largo = 0
        for a in lista + [None]:
            if a is not None and Path(a["destino"]).name != Path(a["origen"]).name:
                _copiar_uno(a, base)  # destino renombrado: va solo
                hecho += a["tam"]
                continue
            if a is not None and largo + len(a["origen"]) < 24000 and len(tanda) < 300:
                tanda.append(a)
                largo += len(a["origen"]) + 3
                continue
            if tanda:
                r = adb("pull", "-a", *[x["origen"] for x in tanda], str(carpeta), timeout=3600)
                if r.returncode != 0:
                    log(f"  Aviso en {carpeta.name}: {texto(r.stderr).strip()[:300]}")
                hecho += sum(x["tam"] for x in tanda)
            tanda, largo = ([a], len(a["origen"]) + 3) if a is not None else ([], 0)
            ahora = time.monotonic()
            if ahora - ultimo_aviso > 20 and total:
                ultimo_aviso = ahora
                v = hecho / max(ahora - t0, 1)
                falta = (total - hecho) / v if v else 0
                log(f"  {100 * hecho / total:5.1f} % · {gb(hecho)} de {gb(total)} · {v / 1024**2:.0f} MB/s · "
                    f"quedan ~{falta / 60:.0f} min")
    log(f"Copia terminada en {(time.monotonic() - t0) / 60:.1f} min.")


def _copiar_uno(a: dict, base: Path) -> None:
    local = base / a["destino"]
    temporal = local.with_name(local.name + ".parcial")
    r = adb("pull", "-a", a["origen"], str(temporal), timeout=3600)
    if r.returncode == 0:
        temporal.replace(local)


def verificar(datos: dict, muestras: int = 30) -> bool:
    base = carpeta_destino()
    esperados = [a for a in datos["archivos"] if a["grupo"] not in NO_COPIAR]
    faltan, distintos = [], []
    for a in esperados:
        local = base / a["destino"]
        if not local.exists():
            faltan.append(a)
        elif local.stat().st_size != a["tam"]:
            distintos.append(a)
    log(f"VERIFICACIÓN: {len(esperados) - len(faltan) - len(distintos)} de {len(esperados)} archivos con el "
        f"mismo tamaño · faltan {len(faltan)} · tamaño distinto {len(distintos)}")
    for a in (faltan + distintos)[:10]:
        log(f"  revisar: {a['origen']}")
    # Huellas MD5 de una muestra al azar: el contenido es idéntico, no solo el tamaño.
    malos = {id(a) for a in faltan + distintos}
    buenos = [a for a in esperados if id(a) not in malos]
    iguales = 0
    muestra = random.sample(buenos, min(muestras, len(buenos)))
    for a in muestra:
        ruta = a["origen"].replace("'", "'\\''")
        r = adb("exec-out", f"md5sum '{ruta}'", timeout=300)
        remoto = texto(r.stdout).split(" ")[0].strip()
        h = hashlib.md5()
        with open(base / a["destino"], "rb") as f:
            for trozo in iter(lambda: f.read(1 << 20), b""):
                h.update(trozo)
        iguales += remoto == h.hexdigest()
    log(f"  Huellas MD5 de {len(muestra)} archivos al azar: {iguales} idénticas")
    fechas_ok = sum(abs((base / a["destino"]).stat().st_mtime - a["fecha"]) < 2 for a in muestra)
    log(f"  Fechas conservadas en la muestra: {fechas_ok} de {len(muestra)}")
    return not faltan and not distintos and iguales == len(muestra)


# --------------------------------------------------------------------------
# Fotos nuevas (lo usa el asistente cada vez que se conecta el móvil)
# --------------------------------------------------------------------------
COPIADOS = CARPETA / "copiados.json"
# Además de NO_COPIAR, en la copia automática tampoco va la papelera de la galería:
# lo que se borra en el móvil es porque no se quiere.
NO_COPIAR_NUEVAS = NO_COPIAR | {"Papelera de la galería (borradas hace < 30 días)"}


def _clave(origen: str, tam: int) -> str:
    return f"{origen}|{tam}"


def _leer_copiados() -> dict:
    """Lista de lo que ya se copió alguna vez ({ruta|tamaño: destino}). Si no existe, se siembra con el
    inventario de la copia grande (todo lo que se copió y verificó), para que lo que borres del
    Escritorio no vuelva a aparecer."""
    if COPIADOS.exists():
        return json.loads(COPIADOS.read_text(encoding="utf-8"))
    copiados = {}
    if INVENTARIO.exists():
        datos = json.loads(INVENTARIO.read_text(encoding="utf-8"))
        for a in datos["archivos"]:
            if a["grupo"] not in NO_COPIAR:
                copiados[_clave(a["origen"], a["tam"])] = a["destino"]
    _guardar_copiados(copiados)
    return copiados


def _guardar_copiados(copiados: dict) -> None:
    temporal = COPIADOS.with_suffix(".tmp")
    temporal.write_text(json.dumps(copiados, ensure_ascii=False, indent=0), encoding="utf-8")
    temporal.replace(COPIADOS)


def _md5_local(ruta: Path) -> str:
    h = hashlib.md5()
    with open(ruta, "rb") as f:
        for trozo in iter(lambda: f.read(1 << 20), b""):
            h.update(trozo)
    return h.hexdigest()


def copiar_nuevas(aviso=None) -> dict:
    """Copia al Escritorio solo las fotos y vídeos que no se habían copiado nunca, comprobando cada uno
    con su huella MD5. Nunca toca el móvil. aviso(texto) recibe el progreso.
    Devuelve {"nuevas": n, "bytes": b, "fallos": [..], "segundos": s}."""
    aviso = aviso or log
    if APAGADA.exists():
        raise RuntimeError("la copia sola de fotos está apagada en este PC (se enciende borrando "
                           "fotos\\copia_apagada.txt)")
    t0 = time.monotonic()
    comprobar_movil()
    copiados = _leer_copiados()
    base = carpeta_destino()
    pendientes = []
    for etiqueta, raiz in raices():
        for tam, mtime, ruta in buscar(raiz):
            if _clave(ruta, tam) in copiados:
                continue
            rel = ruta[len(raiz):].lstrip("/")
            if grupo_de(rel) in NO_COPIAR_NUEVAS:
                continue
            pendientes.append({"origen": ruta, "rel": rel, "destino": destino_de(etiqueta, rel), "tam": tam,
                               "fecha": mtime})
    resultado = {"nuevas": 0, "bytes": 0, "fallos": [], "segundos": 0.0}
    if not pendientes:
        resultado["segundos"] = time.monotonic() - t0
        return resultado
    total = sum(a["tam"] for a in pendientes)
    if total > shutil.disk_usage(base.anchor).free - MARGEN_LIBRE:
        raise RuntimeError(f"No caben {len(pendientes)} archivos nuevos ({gb(total)}) dejando 20 GB libres.")
    aviso(f"{len(pendientes)} fotos o vídeos nuevos ({gb(total)}): copiando…")
    for i, a in enumerate(sorted(pendientes, key=lambda x: x["fecha"]), 1):
        local = base / a["destino"]
        if local.exists():  # ya hay otro archivo con ese nombre: no se pisa
            n = 1
            while local.exists():
                local = (base / a["destino"]).with_name(f"{Path(a['destino']).stem} ({n}){Path(a['destino']).suffix}")
                n += 1
        local.parent.mkdir(parents=True, exist_ok=True)
        temporal = local.with_name(local.name + ".parcial")
        r = adb("pull", "-a", a["origen"], str(temporal), timeout=3600)
        ok = r.returncode == 0 and temporal.exists() and temporal.stat().st_size == a["tam"]
        if ok:
            ruta = a["origen"].replace("'", "'\\''")
            remoto = texto(adb("exec-out", f"md5sum '{ruta}'", timeout=300).stdout).split(" ")[0].strip()
            ok = remoto == _md5_local(temporal)
        if not ok:
            temporal.unlink(missing_ok=True)
            resultado["fallos"].append(a["origen"])
            continue
        temporal.replace(local)
        copiados[_clave(a["origen"], a["tam"])] = str(local.relative_to(base)).replace("\\", "/")
        _guardar_copiados(copiados)
        resultado["nuevas"] += 1
        resultado["bytes"] += a["tam"]
        if i % 20 == 0:
            aviso(f"  {i} de {len(pendientes)} copiadas…")
    resultado["segundos"] = time.monotonic() - t0
    return resultado


def main() -> int:
    global _LOG
    for flujo in (sys.stdout, sys.stderr):  # la consola de Windows no es UTF-8 (tildes, «→»)
        try:
            flujo.reconfigure(encoding="utf-8", errors="replace")
        except (AttributeError, ValueError):
            pass
    p = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    p.add_argument("--inventario", action="store_true")
    p.add_argument("--copiar", action="store_true")
    p.add_argument("--verificar", action="store_true")
    p.add_argument("--nuevas", action="store_true", help="copia solo lo que no se haya copiado nunca")
    a = p.parse_args()
    _LOG = open(REGISTRO, "a", encoding="utf-8")
    log(f"=== copiar_fotos · {time.strftime('%Y-%m-%d %H:%M')} ===")
    if a.nuevas:
        r = copiar_nuevas()
        log(f"Nuevas copiadas: {r['nuevas']} ({gb(r['bytes'])}) · fallos: {len(r['fallos'])} · {r['segundos']:.0f} s")
        return 0 if not r["fallos"] else 1
    if a.verificar and not a.copiar:
        datos = json.loads(INVENTARIO.read_text(encoding="utf-8"))
        return 0 if verificar(datos) else 1
    datos = inventario()
    if a.copiar:
        copiar(datos)
        return 0 if verificar(datos) else 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
