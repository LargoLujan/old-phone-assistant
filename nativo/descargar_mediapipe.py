# Lo aprobado el 8-12-2026 a las ~13:05 («Si»): el modelo del recorte de la persona para la webcam de la
# app (selfie_segmenter_landscape, 144x256, de Google). Las bibliotecas de MediaPipe (com.google.mediapipe:tasks-vision
# 0.10.35 y lo que arrastra) las baja Gradle de los repositorios de Google y Maven Central; con «--apuntar FECHA» se
# apuntan en descargas.log las que entraron en gradle-cache desde esa marca, con tamaño y sha256.
# (descargar.py no se importa: no tiene «main» y volvería a descargarlo todo.)
import hashlib, sys, time, urllib.request
from pathlib import Path
RAIZ = Path(__file__).resolve().parent
BASE = RAIZ / "descargas"
LOG = RAIZ / "descargas.log"
UA = {"User-Agent": "Mozilla/5.0"}


def log(t):
    l = f"{time.strftime('%H:%M:%S')} {t}"; print(l, flush=True)
    with open(LOG, "a", encoding="utf-8") as f: f.write(l + "\n")


def bajar(url, nombre):
    carpeta = BASE / nombre                      # cada archivo en su propia carpeta vacía
    destino = carpeta / nombre
    carpeta.mkdir(parents=True, exist_ok=True)
    tmp = destino.with_suffix(destino.suffix + ".parcial")
    h = hashlib.sha256(); n = 0; t0 = time.time()
    with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=120) as r, open(tmp, "wb") as f:
        while True:
            b = r.read(1 << 20)
            if not b: break
            f.write(b); h.update(b); n += len(b)
    tmp.replace(destino)
    log(f"OK {nombre} {n/1e6:.2f} MB en {time.time()-t0:.0f} s, sha256 {h.hexdigest()} (sin hash oficial)")
    return destino


if len(sys.argv) > 2 and sys.argv[1] == "--apuntar":
    desde = float(sys.argv[2])
    cache = RAIZ / "gradle-cache" / "caches" / "modules-2" / "files-2.1"
    nuevos = sorted(p for p in cache.rglob("*") if p.is_file() and p.stat().st_mtime >= desde)
    total = 0
    for p in nuevos:
        rel = p.relative_to(cache).parts  # grupo/artefacto/versión/hash/fichero
        total += p.stat().st_size
        log(f"GRADLE {rel[0]}:{rel[1]}:{rel[2]} {rel[-1]} {p.stat().st_size/1e6:.2f} MB, "
            f"sha256 {hashlib.sha256(p.read_bytes()).hexdigest()[:16]}…")
    log(f"=== MediaPipe por Gradle: {len(nuevos)} ficheros, {total/1e6:.1f} MB ===")
else:
    log("=== MediaPipe (aprobado el 8-12-2026) ===")
    bajar("https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_segmenter_landscape/float16/latest/"
          "selfie_segmenter_landscape.tflite", "selfie_segmenter_landscape.tflite")
