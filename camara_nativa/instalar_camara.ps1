# Instala la cámara nativa «Note 10+» (necesita administrador UNA vez; lo lanza el asistente con UAC).
#  - copia la fuente de vídeo y el programa de control a C:\Program Files\Note10Cam
#  - registra la fuente en HKLM (regsvr32), que es donde la buscan los servicios de cámaras de Windows
#  - crea C:\ProgramData\Note10Cam para su registro (escribible por esos servicios)
# Deja el resultado en instalacion.log, junto a este script.
# Para quitarlo todo: desinstalar_camara.ps1
param([string]$Origen = "$PSScriptRoot\fuente\x64\Release")
$ErrorActionPreference = 'Stop'
$log = Join-Path $PSScriptRoot 'instalacion.log'
# (Tee-Object -Append de PowerShell 5.1 escribe en UTF-16 y mezclaba codificaciones en el registro)
function Anotar($texto) { $l = "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $texto"; $l; Add-Content -Path $log -Value $l -Encoding UTF8 }

try {
    Anotar "Instalando desde $Origen (administrador: $(([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()).IsInRole([Security.Principal.WindowsBuiltInRole]::Administrator)))"
    $destino = Join-Path $env:ProgramFiles 'Note10Cam'
    New-Item -ItemType Directory -Force -Path $destino | Out-Null
    $pares = @(@('VCamSampleSource.dll', 'Note10CamFuente.dll'), @('VCamSample.exe', 'note10cam.exe'))
    foreach ($par in $pares) {
        $de = Join-Path $Origen $par[0]; $a = Join-Path $destino $par[1]
        if ((Test-Path $a) -and (Get-FileHash $de).Hash -eq (Get-FileHash $a).Hash) { Anotar "$($par[1]) ya estaba al día"; continue }
        try { Copy-Item $de $a -Force }
        catch {
            # al actualizar: el servicio de cámaras de Windows puede tener cargada la DLL vieja.
            # Se para un momento (se vuelve a arrancar solo cuando una aplicación abre una cámara).
            Anotar "$($par[1]) en uso ($($_.Exception.Message.Trim())): paro el servicio de cámaras un momento"
            foreach ($s in 'FrameServerMonitor', 'FrameServer') { Stop-Service $s -Force -ErrorAction SilentlyContinue }
            Start-Sleep -Seconds 2
            Copy-Item $de $a -Force
        }
    }
    foreach ($f in 'Note10CamFuente.dll', 'note10cam.exe') {
        $h = (Get-FileHash (Join-Path $destino $f) -Algorithm SHA256).Hash
        Anotar "Copiado $f  SHA256 $h"
    }

    $datos = Join-Path $env:ProgramData 'Note10Cam'
    New-Item -ItemType Directory -Force -Path $datos | Out-Null
    # LocalService (S-1-5-19), LocalSystem (S-1-5-18) y Usuarios (S-1-5-32-545): modificar
    & icacls.exe $datos /grant '*S-1-5-19:(OI)(CI)M' '*S-1-5-18:(OI)(CI)M' '*S-1-5-32-545:(OI)(CI)M' | Out-Null
    Anotar "Carpeta de registro: $datos (icacls $LASTEXITCODE)"

    $p = Start-Process -FilePath "$env:SystemRoot\System32\regsvr32.exe" -ArgumentList '/s', "`"$(Join-Path $destino 'Note10CamFuente.dll')`"" -Wait -PassThru
    Anotar "regsvr32 código $($p.ExitCode)"
    $clave = 'HKLM:\SOFTWARE\Classes\CLSID\{f6829a69-579b-40ec-811c-8e0712f78dfe}\InprocServer32'
    $valor = (Get-ItemProperty -Path $clave -ErrorAction Stop).'(default)'
    $modelo = (Get-ItemProperty -Path $clave).ThreadingModel
    Anotar "Registrada: $valor (ThreadingModel $modelo)"
    if ($p.ExitCode -ne 0 -or -not $valor) { throw "el registro no quedó bien" }
    Anotar 'OK instalación terminada'
}
catch {
    Anotar "ERROR: $($_.Exception.Message)"
    exit 1
}
