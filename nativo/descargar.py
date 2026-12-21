# Descarga y verifica (hash oficial) lo aprobado el 7-12-2026 («Sí, descarga todo»).
# Cada archivo va a su propia carpeta vacía en descargas\<nombre>\. Registro en descargas.log.
import hashlib, json, os, re, sys, time, urllib.request, xml.etree.ElementTree as ET
from pathlib import Path
BASE = Path(__file__).resolve().parent / "descargas"
LOG = Path(__file__).resolve().parent / "descargas.log"
UA = {"User-Agent": "Mozilla/5.0"}

def log(t):
    l = f"{time.strftime('%H:%M:%S')} {t}"; print(l, flush=True)
    with open(LOG, "a", encoding="utf-8") as f: f.write(l + "\n")

def get(u, json_=False):
    with urllib.request.urlopen(urllib.request.Request(u, headers=UA), timeout=60) as r:
        d = r.read()
    return json.loads(d) if json_ else d

def bajar(url, nombre, algo, esperado):
    carpeta = BASE / nombre
    destino = carpeta / nombre
    if destino.exists() and esperado and hashlib.new(algo, destino.read_bytes()).hexdigest() == esperado.lower():
        log(f"YA ESTABA {nombre}"); return destino
    carpeta.mkdir(parents=True, exist_ok=True)
    tmp = destino.with_suffix(destino.suffix + ".parcial")
    h = hashlib.new(algo); n = 0; t0 = time.time()
    for intento in range(3):
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=UA), timeout=120) as r, open(tmp, "wb") as f:
                h = hashlib.new(algo); n = 0
                while True:
                    b = r.read(1 << 20)
                    if not b: break
                    f.write(b); h.update(b); n += len(b)
            break
        except Exception as e:
            log(f"reintento {intento+1} {nombre}: {e}"); time.sleep(5)
    else:
        log(f"FALLO {nombre}"); return None
    real = h.hexdigest()
    if esperado and real != esperado.lower():
        log(f"HASH MAL {nombre}: {real} != {esperado}"); tmp.unlink(); return None
    tmp.replace(destino)
    log(f"OK {nombre} {n/1e6:.1f} MB en {time.time()-t0:.0f} s, {algo} {real[:16]}…" + ("" if esperado else " (sin hash oficial)"))
    return destino

lista = []
# JDK 17 (Temurin)
d = get("https://api.adoptium.net/v3/assets/latest/17/hotspot?architecture=x64&image_type=jdk&os=windows&vendor=eclipse", True)[0]["binary"]["package"]
assert d["name"] == "OpenJDK17U-jdk_x64_windows_hotspot_17.0.21.1_2.zip", d["name"]
lista.append((d["link"], d["name"], "sha256", d["checksum"]))
# Android: cmdline-tools (platform y build-tools los baja sdkmanager, que verifica él)
repo = ET.fromstring(get("https://dl.google.com/android/repository/repository2-3.xml"))
for e in repo.iter():
    if e.tag.endswith("archive"):
        u = [x.text for x in e.iter() if x.tag.endswith("url")]
        c = [x.text for x in e.iter() if x.tag.endswith("checksum")]
        if u and u[0] == "commandlinetools-win-17093898_latest.zip":
            lista.append(("https://dl.google.com/android/repository/" + u[0], u[0], "sha1", c[0]))
# Gradle
lista.append(("https://services.gradle.org/distributions/gradle-9.9.3-bin.zip", "gradle-9.9.3-bin.zip", "sha256",
              get("https://services.gradle.org/distributions/gradle-9.9.3-bin.zip.sha256").decode().strip()))
# sherpa-onnx: URL y hash «digest» oficiales sacados antes con `gh api` (la API anónima de GitHub limita a 60/h)
gh = json.load(open(Path(__file__).resolve().parent / "hashes_github.json", encoding="utf-8"))
for n in ["sherpa-onnx-v2.0.3-android.tar.bz2", "silero_vad.onnx",
          "3dspeaker_speech_campplus_sv_zh_en_16k-common_advanced.onnx", "sherpa-onnx-pyannote-segmentation-3-0.tar.bz2",
          "sherpa-onnx-nemotron-3.5-asr-streaming-0.6b-560ms-int8-2026-06-11.tar.bz2",
          "sherpa-onnx-nemo-parakeet-tdt-0.6b-v3-int8.tar.bz2"]:
    lista.append((gh[n]["url"], n, "sha256", gh[n]["sha256"]))
lista.append(("https://storage.googleapis.com/mediapipe-models/image_segmenter/selfie_segmenter/float16/latest/selfie_segmenter.tflite",
              "selfie_segmenter.tflite", "sha256", None))

log(f"=== {len(lista)} archivos ===")
for u, n, a, e in lista:
    log(f"lista: {n} ({a} {'oficial' if e else 'sin hash oficial'})")
mal = 0
for u, n, a, e in lista:
    if bajar(u, n, a, e) is None: mal += 1
log(f"=== FIN: {len(lista) - mal} bien, {mal} mal ===")
