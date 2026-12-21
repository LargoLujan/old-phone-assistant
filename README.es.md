# Old Phone Assistant

*[English](README.md)*

Convierte un móvil Android viejo en la webcam y el mando de tu PC con Windows 11, en vez de comprar una cámara
cara. Todo el trabajo pesado (cámara, efectos, transcripción) lo hace el móvil; el PC solo recibe el vídeo y lo
decodifica en su gráfica.

> **Estado:** proyecto personal recién abierto. Solo se ha probado con **un móvil (Samsung Galaxy Note 10+, Android 12)
> y un PC con Windows 11**. La app está en castellano. Si lo pruebas con otro móvil, cuéntanos en una incidencia qué
> funcionó y qué no.

## Qué hace

- **Webcam nativa de Windows**: una cámara virtual de Media Foundation que ven Teams, Zoom, Meet o la app Cámara.
  Hasta 4K a 30 fps (60 fps a tamaños menores, si la cámara del móvil lo permite), por cable USB o por WiFi.
- **Efectos en el móvil**: fondo desenfocado (MediaPipe), encuadre que sigue la cara, luz, exposición y menos ruido.
- **Modo llamada**: en la pantalla del móvil, junto a la lente, la ventana de la llamada y una chuleta, para mirar a
  la cámara sin esfuerzo.
- **Mando del PC**: abrir programas, salida de audio, silenciar el micro, bloquear, presentar y ver cómo va el equipo.
- **Transcripción sin nube** (castellano e inglés) en el móvil. Necesita modelos que hoy se instalan a mano (ver
  «Limitaciones»).

## Cómo funciona

```
App de Android (Kotlin)  ⇄  adb (cable USB o depuración por WiFi)  ⇄  puente del PC (C++)
                                                                    ├─ ayudante de la webcam (Python + PyAV, decodifica en la GPU)
                                                                    └─ cámara virtual de Windows (C++, basada en VCamSample)
```

- La app solo acepta conexiones que llegan por adb. El puente comprueba que habla con la app de verdad con un reto
  HMAC, con una clave que deja en la carpeta privada de la app (`run-as`). Por eso hoy la app es una **compilación de
  depuración**.
- La app no tiene permiso de Internet: nada sale de tus aparatos.
- El puente solo usa **un móvil**: el primero con la app que conectes por cable (queda guardado en `movil.txt`). Por la
  red solo acepta ese móvil, comprobado por su número de serie.

## Requisitos

- **Móvil**: Android 12 o posterior, con *Opciones de desarrollador › Depuración USB*. Para usarlo sin cable,
  *Depuración inalámbrica*.
- **PC**: Windows 11 de 64 bits. La primera vez hace falta permiso de administrador para instalar la cámara.

## Instalación

1. En *Releases*, descarga el `.zip` para Windows y el `.apk`.
2. Descomprime el `.zip` donde quieras dejarlo (no lo muevas después) y ejecuta `Instalar.cmd`.
3. Instala el `.apk` en el móvil (permite instalar apps de ese origen cuando Android lo pregunte).
4. Conecta el móvil por cable una vez, acepta la depuración USB y abre la app.
5. Sin cable (opcional): ejecuta `nativo\arranque\emparejar_wifi.ps1` con la *Depuración inalámbrica* encendida.
   - La webcam por WiFi necesita además la «depuración por WiFi de siempre» (puerto 5555): crea un fichero
     `abrir_5555.txt` junto a `puente.exe`.
   - Ojo: ese puerto queda abierto en cualquier WiFi a la que se conecte el móvil, hasta que se reinicie.

## Compilar desde el código

- **App**: `nativo\descargar.py` baja el JDK 17, Gradle, el SDK de Android y las librerías y modelos de sherpa-onnx,
  y comprueba sus hashes. Antes de la primera compilación, copia `libonnxruntime.so` y `libsherpa-onnx-jni.so` de
  `jniLibs/arm64-v8a/` dentro de `sherpa-onnx-v2.0.3-android.tar.bz2` a `nativo/app_android/app/src/main/jniLibs/arm64-v8a/`.
  Luego ejecuta `nativo\compilar.ps1`.
- **Puente**: `nativo\puente_portatil\compilar.bat`, con las Build Tools de Visual Studio 2019.
- **Cámara**: `camara_nativa\fuente\VCamSample.sln`. Visual Studio recupera sus paquetes NuGet (C++/WinRT y WIL) al
  compilar; desde la línea de órdenes, ejecuta antes `nuget restore`. Se instala con `camara_nativa\instalar_camara.ps1`, que pide
  permiso de administrador.
- **Paquete para Windows**: `nativo\paquete\empaquetar.ps1`.

Todavía no se ha probado a compilarlo todo desde una copia limpia del repositorio.

## Limitaciones

- **Solo probado en un Galaxy Note 10+.**
  - Con efectos, la app elige las cámaras por su tipo (delantera, trasera, gran angular), así que debería valer en
    otros móviles.
  - El modo «sin efectos» (el asistente con scrcpy) aún usa los números de cámara y los tamaños del Note 10+.
- La WiFi funcionaba con versiones anteriores del puente; la actual (1.9.0) de momento solo se ha probado por cable.
- La app y los mensajes solo están en castellano.
- Hace falta la app de depuración y las opciones de desarrollador, así que todavía no está en Google Play.
- Los modelos de transcripción no se instalan solos.
- La cámara de Windows se sigue llamando «Note 10+». Por dentro quedan nombres de la primera versión
  (`es.note10.mando`, `Note10Mando`).
- El paquete de Windows aún no se ha probado en un PC limpio.

## Lo siguiente

- Probarlo en más móviles.
- Una versión para **Google Play**, gratis:
  - compilación de publicación con otra forma de emparejar (sin `run-as`);
  - conexión por la red local sin opciones de desarrollador;
  - app en inglés y castellano.

## Licencia

MIT: mira [LICENSE](LICENSE). Los componentes de terceros y sus licencias están en
[THIRD_PARTY_NOTICES.md](THIRD_PARTY_NOTICES.md).
