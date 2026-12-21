# Arranque con Windows del Mando Android: el asistente de la webcam y el puente del portátil.
#
# Crea dos tareas programadas de este usuario, sin permisos de administrador:
#   «Mando Android - Asistente» y «Mando Android - Puente».
# Cada una arranca su programa al iniciar sesión y lo vigila: si se cierra (por lo que sea), lo vuelve a
# abrir en menos de un minuto. Mientras sigue abierto, la tarea no hace nada (no lanza copias).
# Prioridad normal (las tareas programadas, por defecto, arrancan con prioridad baja).
# Sustituyen a los accesos directos de la carpeta Inicio, que se quitan para no arrancar dos veces.
#
# Ojo: con la vigilancia puesta, «puente.exe --parar» solo para el puente un minuto. Para pararlo de verdad,
# desactivar la tarea (Programador de tareas) o volver a los accesos directos con -Deshacer.
#
#   .\arranque_windows.ps1            crea o actualiza las tareas y quita los accesos directos
#   .\arranque_windows.ps1 -Deshacer  quita las tareas y vuelve a poner los accesos directos de Inicio
param([switch]$Deshacer)
$ErrorActionPreference = 'Stop'

$raiz = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$inicio = [Environment]::GetFolderPath('Startup')
$usuario = "$env:USERDOMAIN\$env:USERNAME"
$programas = @(
    @{ Tarea = 'Mando Android - Asistente'; Acceso = 'Asistente Note 10+.lnk'; Ventana = 7
       Exe = "$raiz\webcam\.venv\Scripts\pythonw.exe"; Args = "`"$raiz\asistente_note10.py`""; Dir = $raiz
       Que = 'Asistente de la webcam Note 10+ (asistente_note10.py)' },
    @{ Tarea = 'Mando Android - Puente'; Acceso = 'Puente Note 10+.lnk'; Ventana = 1
       Exe = "$raiz\nativo\puente_portatil\puente.exe"; Args = ''; Dir = "$raiz\nativo\puente_portatil"
       Que = 'Puente del portátil con la app del móvil (puente.exe)' }
)

if ($Deshacer) {
    $sh = New-Object -ComObject WScript.Shell
    foreach ($p in $programas) {
        if (Get-ScheduledTask -TaskName $p.Tarea -ErrorAction SilentlyContinue) {
            Unregister-ScheduledTask -TaskName $p.Tarea -Confirm:$false
            "Tarea quitada: $($p.Tarea)"
        }
        $lnk = Join-Path $inicio $p.Acceso
        if (-not (Test-Path -LiteralPath $lnk)) {
            $s = $sh.CreateShortcut($lnk); $s.TargetPath = $p.Exe; $s.Arguments = $p.Args
            $s.WorkingDirectory = $p.Dir; $s.WindowStyle = $p.Ventana; $s.Save()
            "Acceso directo de Inicio puesto: $($p.Acceso)"
        }
    }
    'Hecho: vuelven a arrancar con los accesos directos de Inicio, sin vigilancia.'
    return
}

$cadaMinuto = New-ScheduledTaskTrigger -Once -At (Get-Date).Date -RepetitionInterval (New-TimeSpan -Minutes 1)
$alEntrar = New-ScheduledTaskTrigger -AtLogOn -User $usuario
$ajustes = New-ScheduledTaskSettingsSet -MultipleInstances IgnoreNew -ExecutionTimeLimit ([TimeSpan]::Zero) `
    -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -DontStopOnIdleEnd -StartWhenAvailable -Priority 4
$quien = New-ScheduledTaskPrincipal -UserId $usuario -LogonType Interactive -RunLevel Limited

foreach ($p in $programas) {
    if (-not (Test-Path -LiteralPath $p.Exe)) { throw "No encuentro $($p.Exe)" }
    $accion = if ($p.Args) { New-ScheduledTaskAction -Execute $p.Exe -Argument $p.Args -WorkingDirectory $p.Dir }
              else { New-ScheduledTaskAction -Execute $p.Exe -WorkingDirectory $p.Dir }
    Register-ScheduledTask -TaskName $p.Tarea -Action $accion -Trigger @($alEntrar, $cadaMinuto) -Settings $ajustes `
        -Principal $quien -Description "$($p.Que). Arranca al iniciar sesión y lo vuelve a abrir si se cierra. Lo creó nativo\arranque\arranque_windows.ps1." -Force | Out-Null
    "Tarea lista: $($p.Tarea)"
    $lnk = Join-Path $inicio $p.Acceso
    if (Test-Path -LiteralPath $lnk) { Remove-Item -LiteralPath $lnk; "Acceso directo de Inicio quitado: $($p.Acceso)" }
}
'Hecho: arrancan con Windows y se vuelven a abrir solos si se cierran.'
