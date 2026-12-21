# Old Phone Assistant

*[Español](README.es.md)*

Turn an old Android phone into the webcam and remote control of your Windows 11 PC, instead of buying an expensive
camera. The phone does the heavy work (camera, effects, transcription); the PC only receives the video and decodes it
on its GPU.

> **Status:** a personal project, newly opened up. It has only been tested with **one phone (Samsung Galaxy Note 10+,
> Android 12) and one Windows 11 PC**. The app is in Spanish. If you try it with another phone, please open an issue
> and tell us what worked and what did not.

## What it does

- **Native Windows webcam**: a Media Foundation virtual camera that Teams, Zoom, Meet and the Camera app can use.
  Up to 4K at 30 fps (60 fps at smaller sizes, if the phone's camera allows it), over USB or WiFi.
- **Effects on the phone**: background blur (MediaPipe), framing that follows your face, light, exposure and noise
  reduction.
- **Call mode**: the call window and your notes on the phone screen, next to the lens, so you look at the camera.
- **PC remote**: open apps, switch the audio output, mute the microphone, lock the PC, present slides and watch how the
  PC is doing.
- **Offline transcription** (Spanish and English) on the phone. It needs models that you install by hand today (see
  "Limitations").

## How it works

```
Android app (Kotlin)  ⇄  adb (USB cable or WiFi debugging)  ⇄  PC bridge (C++)
                                                              ├─ webcam helper (Python + PyAV, decodes on the GPU)
                                                              └─ Windows virtual camera (C++, based on VCamSample)
```

- The app only accepts connections that come through adb. The bridge checks it is talking to the real app with an
  HMAC challenge, using a key it places in the app's private folder (`run-as`). That is why the app is a **debug
  build** for now.
- The app has no Internet permission: nothing leaves your devices.
- The bridge uses **one phone only**: the first phone with the app that you connect by cable (saved in `movil.txt`).
  Over the network it only accepts that phone, checked by its serial number.

## Requirements

- **Phone**: Android 12 or later, with *Developer options › USB debugging*. To use it without a cable, *Wireless
  debugging*.
- **PC**: Windows 11, 64-bit. Installing the camera needs administrator rights once.

## Install

1. From *Releases*, download the Windows `.zip` and the `.apk`.
2. Unzip it where you want it to stay (do not move it afterwards) and run `Instalar.cmd`.
3. Install the `.apk` on the phone (allow installing apps from this source when Android asks).
4. Connect the phone by cable once, accept USB debugging and open the app.
5. Without a cable (optional): run `nativo\arranque\emparejar_wifi.ps1` with *Wireless debugging* turned on.
   - The webcam over WiFi also needs classic WiFi debugging (port 5555): create a file named `abrir_5555.txt` next to
     `puente.exe`.
   - Note that this port stays open on any WiFi the phone joins, until the phone restarts.

## Build from source

- **App**: `nativo\descargar.py` downloads JDK 17, Gradle, the Android SDK and the sherpa-onnx libraries and models,
  and checks their hashes. Before the first build, copy `libonnxruntime.so` and `libsherpa-onnx-jni.so` from
  `jniLibs/arm64-v8a/` in `sherpa-onnx-v2.0.3-android.tar.bz2` to `nativo/app_android/app/src/main/jniLibs/arm64-v8a/`.
  Then run `nativo\compilar.ps1`.
- **Bridge**: `nativo\puente_portatil\compilar.bat`, with the Visual Studio 2019 Build Tools.
- **Camera**: `camara_nativa\fuente\VCamSample.sln`. Visual Studio restores its NuGet packages (C++/WinRT and WIL)
  when it builds; from the command line, run `nuget restore` first. Install it with `camara_nativa\instalar_camara.ps1`, which asks
  for administrator rights.
- **Windows package**: `nativo\paquete\empaquetar.ps1`.

Building everything from a clean clone has not been tested yet.

## Limitations

- **Only tested on a Galaxy Note 10+.**
  - With effects on, the app picks cameras by type (front, back, wide), so other phones should work.
  - The "no effects" mode (the assistant with scrcpy) still uses the Note 10+ camera numbers and sizes.
- WiFi worked with earlier versions of the bridge; the current one (1.9.0) has only been tested by cable so far.
- The app and its messages are in Spanish only.
- It needs the debug app and developer options, so it is not on Google Play yet.
- Transcription models are not installed automatically.
- The Windows camera is still called "Note 10+". Some internal names come from the first version (`es.note10.mando`,
  `Note10Mando`).
- The Windows package has not been tested on a clean PC yet.

## Next

- Test on more phones.
- A free **Google Play** version:
  - a release build with a new way to pair (no `run-as`);
  - a connection over the local network without developer options;
  - the app in English and Spanish.

## License

MIT: see [LICENSE](LICENSE). Third-party components and their licenses are listed in
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
