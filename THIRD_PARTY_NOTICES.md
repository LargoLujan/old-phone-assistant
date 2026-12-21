# Third-party notices

Old Phone Assistant is MIT-licensed (see [LICENSE](LICENSE)). It includes or uses the components below, each under its
own license.

## Included in this repository

| Component | Where | License |
|---|---|---|
| [VCamSample](https://github.com/smourier/VCamSample) by Simon Mourier (adapted) | `camara_nativa/fuente/` | MIT, see `camara_nativa/fuente/LICENSE` |
| MediaPipe selfie segmentation model (`selfie_segmenter_landscape.tflite`), Google | `nativo/app_android/app/src/main/assets/` | Apache License 2.0 |
| [sherpa-onnx](https://github.com/k2-fsa/sherpa-onnx) Kotlin API files, k2-fsa | `nativo/app_android/app/src/main/java/com/k2fsa/sherpa/onnx/` | Apache License 2.0 |

## Built into the Android app

| Component | License |
|---|---|
| sherpa-onnx native library (`libsherpa-onnx-jni.so`) | Apache License 2.0 |
| [ONNX Runtime](https://github.com/microsoft/onnxruntime) (`libonnxruntime.so`) | MIT |
| [MediaPipe Tasks Vision](https://github.com/google-ai-edge/mediapipe) | Apache License 2.0 |
| AndroidX, Jetpack Compose and the Kotlin standard library | Apache License 2.0 |

## In the Windows package (release `.zip`)

| Component | License |
|---|---|
| [scrcpy](https://github.com/Genymobile/scrcpy) 5.0.1: `adb.exe`, its DLLs and `scrcpy-server` | Apache License 2.0 (`scrcpy-win64-v5.0.1/LICENSE.txt`) |
| Python 3.12 | PSF License (`python/LICENSE.txt`) |
| [PyAV](https://github.com/PyAV-Org/PyAV) | BSD-3-Clause |
| FFmpeg libraries bundled in the PyAV wheel (`python/Lib/site-packages/av.libs`) | FFmpeg reports LGPL-3.0-or-later for this build |
| Other libraries in the same `av.libs` folder: x264 and x265 | GPL-2.0-or-later |
| libvpx, dav1d, Opus, SVT-AV1, libwebp, VMAF, libvpl, zlib, libiconv and the MinGW runtime (same folder) | Each under its own license (BSD-style, zlib, LGPL, or GPL with the GCC runtime exception) |
| [NumPy](https://numpy.org/) | BSD-3-Clause and the licenses of its bundled parts |
| [Pillow](https://python-pillow.org/) | MIT-CMU |

The license file of each Python package is in its `*.dist-info` folder inside `python/Lib/site-packages/`. The FFmpeg and codec libraries are the ones published in the PyAV 19.0.2 wheel for Windows, unchanged; their source code and build scripts are available from the [PyAV](https://github.com/PyAV-Org/PyAV) and [pyav-ffmpeg](https://github.com/PyAV-Org/pyav-ffmpeg) projects. Old Phone Assistant only uses them to decode the H.264 video from the phone.

## Downloaded separately, not included

`nativo/descargar.py` downloads build tools (JDK 17 from Eclipse Adoptium, Gradle and the Android SDK) and the
transcription models from the sherpa-onnx releases. The models include Parakeet, Nemotron, Silero VAD, 3D-Speaker
CAM++ and pyannote segmentation. Each one is under its own license: check it at its source before you use it.
