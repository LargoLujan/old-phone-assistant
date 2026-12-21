# Monta el paquete «Old Phone Assistant» para cualquier PC con Windows 11, a partir de la carpeta del proyecto.
# Copia SOLO lo de la lista (nada de ajustes, claves, registros, chuleta, fotos ni listas de fotos copiadas) y un
# Python 3.12 propio (intérprete + biblioteca estándar + PyAV, NumPy y Pillow del asistente), con su
# sys.path fijado por python312._pth para que no mire nada del PC donde se instale (sin «import site»: con él se colaba la carpeta de paquetes del usuario, AppData\Roaming\Python).
# Uso: pwsh -File empaquetar.ps1 [-Salida <carpeta>]  (de serie, <proyecto>_paquete al lado del proyecto)   → <Salida>\OldPhoneAssistant y <Salida>\OldPhoneAssistant_<fecha>.zip
param([string]$Salida, [switch]$SinZip)
$ErrorActionPreference = 'Stop'
$r = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path          # la carpeta del proyecto
if (-not $Salida) { $Salida = "$r_paquete" }
$plantilla = Join-Path $PSScriptRoot 'plantilla'
$dest = Join-Path $Salida 'OldPhoneAssistant'
function Paso($t) { Write-Host "· $t" }

if (Test-Path $dest) { Remove-Item $dest -Recurse -Force }
New-Item -ItemType Directory -Force -Path $dest | Out-Null

# 1) lo nuestro, por lista
$lista = @(
    'asistente_note10.py', 'asistente_pagina.html',
    'webcam\camara_nativa.py', 'webcam\webcam_note.py',
    'fotos\copiar_fotos.py',
    'scrcpy-win64-v5.0.1\adb.exe', 'scrcpy-win64-v5.0.1\AdbWinApi.dll', 'scrcpy-win64-v5.0.1\AdbWinUsbApi.dll',
    'scrcpy-win64-v5.0.1\scrcpy-server', 'scrcpy-win64-v5.0.1\LICENSE.txt',
    'nativo\puente_portatil\puente.exe', 'nativo\puente_portatil\retorno.py', 'nativo\puente_portatil\webcam_fondo.py',
    'nativo\audio_portatil\enviar_audio.exe',
    'camara_nativa\instalar_camara.ps1', 'camara_nativa\desinstalar_camara.ps1',
    'camara_nativa\fuente\x64\Release\VCamSampleSource.dll', 'camara_nativa\fuente\x64\Release\VCamSample.exe'
)
foreach ($f in $lista) {
    $a = Join-Path $dest $f
    New-Item -ItemType Directory -Force -Path (Split-Path $a) | Out-Null
    Copy-Item -LiteralPath (Join-Path $r $f) -Destination $a
}
# el menú de apps del móvil: la lista de ejemplo de la plantilla (el instalador deja en apps.txt solo las que hay en cada PC),
# nunca la de este PC; sin iconos propios (las apps traen el suyo)
Copy-Item (Join-Path $plantilla 'apps_todas.txt') (Join-Path $dest 'nativo\puente_portatil\apps_todas.txt')
New-Item -ItemType Directory -Force -Path (Join-Path $dest 'nativo\puente_portatil\iconos') | Out-Null
$apk = Get-ChildItem (Join-Path $r 'nativo\apk_guardados') -Filter 'app-*.apk' | Sort-Object { [version]($_.BaseName -replace '^app-', '') } | Select-Object -Last 1
New-Item -ItemType Directory -Force -Path (Join-Path $dest 'app') | Out-Null
Copy-Item $apk.FullName (Join-Path $dest "app\$($apk.Name)")
foreach ($f in 'instalar.ps1', 'desinstalar.ps1', 'LEEME.txt', 'chuleta.txt') { Copy-Item (Join-Path $plantilla $f) (Join-Path $dest $f) }
Copy-Item (Join-Path $plantilla 'copia_apagada.txt') (Join-Path $dest 'fotos\copia_apagada.txt')
foreach ($n in 'Instalar', 'Desinstalar') {
    $cmd = "@echo off`r`npowershell -NoProfile -ExecutionPolicy Bypass -File `"%~dp0$($n.ToLower()).ps1`" %*`r`necho.`r`npause`r`n"
    [IO.File]::WriteAllText((Join-Path $dest "$n.cmd"), $cmd, [Text.Encoding]::ASCII)
}
Paso "Ficheros del Mando copiados ($($lista.Count + 8)); app: $($apk.Name)."

# 2) Python propio
$base = ((Get-Content (Join-Path $r 'webcam\.venv\pyvenv.cfg')) -match '^home = ' | Select-Object -First 1) -replace '^home = ', ''
$pyd = Join-Path $dest 'python'
New-Item -ItemType Directory -Force -Path $pyd | Out-Null
foreach ($f in 'python.exe', 'pythonw.exe', 'python312.dll', 'python3.dll', 'vcruntime140.dll', 'vcruntime140_1.dll', 'LICENSE.txt') {
    Copy-Item (Join-Path $base $f) (Join-Path $pyd $f)
}
$rc = @('/E', '/NFL', '/NDL', '/NJH', '/NJS', '/NP')
robocopy (Join-Path $base 'DLLs') (Join-Path $pyd 'DLLs') @rc /XF _tkinter.pyd tcl86t.dll tk86t.dll '_test*.pyd' '*_d.pyd' '*.pdb' | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy DLLs: $LASTEXITCODE" }
robocopy (Join-Path $base 'Lib') (Join-Path $pyd 'Lib') @rc /XD site-packages test idlelib tkinter turtledemo ensurepip __pycache__ /XF '*.pyc' | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy Lib: $LASTEXITCODE" }
# sin pyvirtualcam (GPL-2.0): solo lo usa el modo antiguo de OBS, que el asistente ya no usa
robocopy (Join-Path $r 'webcam\.venv\Lib\site-packages') (Join-Path $pyd 'Lib\site-packages') @rc /XD pip 'pip-*' pyvirtualcam 'pyvirtualcam-*' __pycache__ /XF '*.pyc' | Out-Null
if ($LASTEXITCODE -ge 8) { throw "robocopy site-packages: $LASTEXITCODE" }
[IO.File]::WriteAllText((Join-Path $pyd 'python312._pth'), "DLLs`r`nLib`r`nLib\site-packages`r`n", [Text.Encoding]::ASCII)
Paso "Python $((Get-Item (Join-Path $base 'python.exe')).VersionInfo.ProductVersion) copiado, con sys.path fijo."

# 3) los .ps1 y los textos con BOM: Windows PowerShell 5.1 (el de cualquier PC) los lee bien así
foreach ($f in Get-ChildItem $dest -Recurse -File -Include *.ps1, *.txt | Where-Object { $_.FullName -notlike "$pyd\*" -and $_.Name -ne 'LICENSE.txt' }) {
    $t = [IO.File]::ReadAllText($f.FullName)
    [IO.File]::WriteAllText($f.FullName, $t, (New-Object Text.UTF8Encoding($true)))
}
$puente = (Get-Content (Join-Path $r 'nativo\puente_portatil\puente.cpp') -Encoding utf8 | Select-String 'VERSION = "([^"]+)"').Matches[0].Groups[1].Value
$asis = (Get-Content (Join-Path $r 'asistente_note10.py') -Encoding utf8 | Select-String '^VERSION = "([^"]+)"').Matches[0].Groups[1].Value
[IO.File]::WriteAllText((Join-Path $dest 'VERSION.txt'),
    "Paquete del $(Get-Date -Format 'yyyy-MM-dd HH:mm')`r`nPuente $puente · asistente $asis · app $($apk.BaseName -replace '^app-','')`r`n", (New-Object Text.UTF8Encoding($true)))

# 4) comprobaciones: nada personal ni rutas de este portátil en lo nuestro, ninguna imagen
$nuestros = Get-ChildItem $dest -Recurse -File | Where-Object { $_.FullName -notlike "$pyd\*" }
$malos = $nuestros | Where-Object { $_.Extension -in '.py', '.ps1', '.txt', '.html', '.cmd', '.json' } |
    Select-String -Pattern (@([regex]::Escape($env:USERNAME), '192\.168\.', [regex]::Escape($r)) + @(Get-Content (Join-Path $r 'nativo\puente_portatil\movil.txt') -ErrorAction SilentlyContinue | ForEach-Object { [regex]::Escape($_.Trim()) })) | ForEach-Object { "$($_.Path.Substring($dest.Length + 1)):$($_.LineNumber): $($_.Line.Trim())" }
$imagenes = $nuestros | Where-Object { $_.Extension -in '.png', '.jpg', '.jpeg', '.bmp', '.gif', '.mp4', '.h264', '.webm' -and $_.FullName -notlike "$dest\nativo\puente_portatil\iconos\*" }
$ajenos = $nuestros | Where-Object { $_.Name -match 'ajustes|clave|\.log$|copiados|inventario|fondo\.txt|carpeta\.txt|micro\.txt' }
if ($malos) { Write-Host "OJO, textos con datos de este portátil:" -ForegroundColor Yellow; $malos }
if ($imagenes) { Write-Host "OJO, imágenes en el paquete:" -ForegroundColor Yellow; $imagenes.FullName }
if ($ajenos) { Write-Host "OJO, ficheros de estado en el paquete:" -ForegroundColor Yellow; $ajenos.FullName }
$mb = (Get-ChildItem $dest -Recurse -File | Measure-Object Length -Sum).Sum / 1MB
Paso ("Paquete en {0}: {1:N0} MB, {2} ficheros." -f $dest, $mb, (Get-ChildItem $dest -Recurse -File).Count)

# 5) zip
if (-not $SinZip) {
    $zip = Join-Path $Salida "OldPhoneAssistant_$(Get-Date -Format 'yyyy-MM-dd').zip"
    if (Test-Path $zip) { Remove-Item $zip -Force }
    Compress-Archive -Path $dest -DestinationPath $zip -CompressionLevel Optimal
    Paso ("Zip: {0} ({1:N0} MB)." -f $zip, ((Get-Item $zip).Length / 1MB))
}
