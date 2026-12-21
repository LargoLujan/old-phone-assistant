# Quita la cámara nativa «Note 10+». Ejecutar como administrador (pide UAC):
#   1) quita la cámara virtual de tu usuario (si sigue dada de alta)
#   2) borra el registro en HKLM, C:\Program Files\Note10Cam y C:\ProgramData\Note10Cam
# Lo ideal es correr antes, SIN administrador:  & 'C:\Program Files\Note10Cam\note10cam.exe' quitar
$log = Join-Path $PSScriptRoot 'instalacion.log'
function Anotar($texto) { "$(Get-Date -Format 'yyyy-MM-dd HH:mm:ss') $texto" | Tee-Object -FilePath $log -Append }

$destino = Join-Path $env:ProgramFiles 'Note10Cam'
$dll = Join-Path $destino 'Note10CamFuente.dll'
if (Test-Path $dll) {
    $p = Start-Process -FilePath "$env:SystemRoot\System32\regsvr32.exe" -ArgumentList '/u', '/s', "`"$dll`"" -Wait -PassThru
    Anotar "regsvr32 /u código $($p.ExitCode)"
}
Remove-Item -Recurse -Force $destino -ErrorAction SilentlyContinue
Remove-Item -Recurse -Force (Join-Path $env:ProgramData 'Note10Cam') -ErrorAction SilentlyContinue
Anotar "Desinstalada (queda la carpeta: $(Test-Path $destino))"
