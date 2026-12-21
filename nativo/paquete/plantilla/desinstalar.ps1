# Quita «Old Phone Assistant» de este PC: para el asistente y el puente de esta carpeta, quita sus accesos del inicio de
# sesión (y deja como estaban los que se guardaron en copia_accesos) y desinstala la cámara «Note 10+» de Windows
# (eso pide permiso de administrador). La carpeta no se borra: bórrala tú después si quieres.
# Opciones: -SinCamara (deja la cámara instalada en Windows).
param([switch]$SinCamara)
$ErrorActionPreference = 'Stop'
$raiz = $PSScriptRoot
$asistente = Join-Path $raiz 'asistente_note10.py'
$puente = Join-Path $raiz 'nativo\puente_portatil\puente.exe'
function Paso($t) { Write-Host "· $t" }

Write-Host "Old Phone Assistant: desinstalación de $raiz" -ForegroundColor Cyan

# 1) parar el puente (con su orden de parar) y el asistente de esta carpeta
if (Get-CimInstance Win32_Process -Filter "Name='puente.exe'" | Where-Object { $_.ExecutablePath -eq $puente }) {
    Start-Process $puente -ArgumentList '--parar' -Wait
    Paso "Puente parado."
}
$asis = @(Get-CimInstance Win32_Process | Where-Object { $_.Name -match '^pythonw?\.exe$' -and $_.CommandLine -like "*$asistente*" })
foreach ($p in $asis) { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue }
# el programa de la cámara que dejó el asistente (si no, la cámara seguiría dada de alta)
Get-Process note10cam -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue
if ($asis.Count) { Paso "Asistente de la webcam parado." }

# 2) accesos del inicio de sesión
$inicio = [Environment]::GetFolderPath('Startup')
$shell = New-Object -ComObject WScript.Shell
foreach ($nombre in 'Asistente Note 10+', 'Puente Note 10+') {
    $lnk = Join-Path $inicio "$nombre.lnk"
    if ((Test-Path $lnk) -and $shell.CreateShortcut($lnk).TargetPath.StartsWith($raiz, [StringComparison]::OrdinalIgnoreCase)) {
        Remove-Item $lnk -Force
        $copia = Join-Path $raiz "copia_accesos\$nombre.lnk"
        if (Test-Path $copia) { Copy-Item $copia $lnk; Paso "«$nombre»: vuelve el que había antes de instalar." }
        else { Paso "«$nombre» quitado del inicio de sesión." }
    }
}

# 3) la cámara «Note 10+» (administrador)
if (-not $SinCamara -and (Test-Path (Join-Path $env:ProgramFiles 'Note10Cam'))) {
    Paso "Desinstalo la cámara «Note 10+» de Windows: acepta el aviso de Windows (UAC)…"
    try {
        Start-Process powershell -Verb RunAs -Wait -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$(Join-Path $raiz 'camara_nativa\desinstalar_camara.ps1')`""
        Paso "Cámara desinstalada."
    } catch { Paso "La cámara sigue instalada: el aviso de Windows se canceló." }
}

Write-Host ""
Write-Host "Hecho. Ya puedes borrar la carpeta $raiz si no la quieres." -ForegroundColor Green
Write-Host "En el móvil no hay nada que deshacer (si quieres, Opciones de desarrollador › Revocar autorizaciones de depuración USB)."
