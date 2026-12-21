# Compila la app nativa del Note con las herramientas portátiles de nativo\herramientas (nada instalado en Windows).
# Sin conexión (--offline): solo con lo que ya está en gradle-cache.
# Uso: .\compilar.ps1 [tarea]   (por defecto assembleDebug). Deja el APK en app_android\app\build\outputs\apk\debug.
param([string]$Tarea = 'assembleDebug')
$ErrorActionPreference = 'Stop'
$n = Join-Path $PSScriptRoot 'herramientas'
$env:JAVA_HOME = (Get-ChildItem "$n\jdk-17*" -Directory | Select-Object -First 1).FullName
$env:ANDROID_HOME = "$n\android-sdk"
$env:ANDROID_USER_HOME = "$n\android-home"          # la clave de depuración se queda aquí, no en el perfil
$env:GRADLE_USER_HOME = Join-Path $PSScriptRoot 'gradle-cache'
$env:Path = "$env:JAVA_HOME\bin;$env:Path"
Push-Location (Join-Path $PSScriptRoot 'app_android')
try { & "$n\gradle-9.9.3\bin\gradle.bat" --no-daemon --offline --console=plain $Tarea; exit $LASTEXITCODE }
finally { Pop-Location }
