# Vincula el móvil con el portátil por «Depuración inalámbrica» (Android 11+), SIN cable, y vuelve a abrir la
# depuración por WiFi de siempre (puerto 5555) para que el asistente y el puente se conecten como antes.
# Hecho el 21-12-2026 para un móvil con el USB-C roto. Desde el puente 1.9.0 vale para cualquier Android con la app:
# el móvil es el de movil.txt (el que adoptó el puente) o, si aún no hay, el que tenga la app; al acabar queda adoptado.
#
# Antes de lanzarlo, en el móvil: Ajustes › Opciones de desarrollador › Depuración inalámbrica › activar (y
# «Permitir siempre en esta red») › «Vincular dispositivo con código de vinculación». Deja esa ventana abierta.
# El código de 6 cifras lo tecleas tú cuando adb lo pide: no pasa por este script ni se guarda en ningún sitio.
# Lo que pasa queda en emparejar_wifi_resultado.txt (sin el código).
param([string]$Serie)
$ErrorActionPreference = 'Continue'
$adb = (Resolve-Path (Join-Path $PSScriptRoot '..\..\scrcpy-win64-v5.0.1\adb.exe')).Path
$movilTxt = Join-Path $PSScriptRoot '..\puente_portatil\movil.txt'
if (-not $Serie -and (Test-Path $movilTxt)) { $Serie = (Get-Content $movilTxt -Raw).Trim() }
if ($Serie -and $Serie -notmatch '^[A-Za-z0-9._-]{4,64}$') { $Serie = '' }
$res = Join-Path $PSScriptRoot 'emparejar_wifi_resultado.txt'
function Apuntar([string]$t) {
    $l = '[{0:yyyy-MM-dd HH:mm:ss}] {1}' -f (Get-Date), $t
    Write-Host $l
    Add-Content -Path $res -Value $l -Encoding utf8
}
# Las direcciones ip:puerto que anuncia el móvil en la red para un tipo de servicio (_adb-tls-pairing o -connect).
function Servicios([string]$tipo) {
    # el de conexión, solo el del móvil si ya se sabe su serie (va en el nombre); el de vinculación, el que haya abierto
    @(& $adb mdns services 2>$null) | Where-Object { $_ -match [regex]::Escape($tipo) -and ($tipo -ne '_adb-tls-connect' -or -not $Serie -or $_ -like "adb-$Serie-*") } |
        ForEach-Object { [regex]::Match($_, '\d+\.\d+\.\d+\.\d+:\d+').Value } | Where-Object { $_ } | Select-Object -Unique
}
function Esperar([string]$tipo, [int]$segundos) {
    for ($i = 0; $i -lt $segundos; $i++) {
        $s = @(Servicios $tipo)
        if ($s.Count -gt 0) { return $s[0] }
        Start-Sleep -Seconds 1
    }
    return $null
}
# Es el móvil: el de la serie sabida o, sin ella, uno con la app (y desde ese momento, el móvil).
function EsElNote([string]$serie) {
    $sn = (& $adb -s $serie shell getprop ro.serialno 2>$null | Out-String).Trim()
    if (-not $sn) { return $false }
    if ($script:Serie) { return $sn -eq $script:Serie }
    if ((& $adb -s $serie shell pm path es.note10.mando 2>$null | Out-String) -notmatch 'package:') { return $false }
    $script:Serie = $sn
    return $true
}

Apuntar '--- Vinculación por WiFi sin cable ---'

# 0) Lo normal: el portátil ya es de confianza para el móvil (se vio el 21-12: conectó sin código, por la clave
#    que el móvil ya tenía aceptada). Basta con «Depuración inalámbrica» activada en el móvil.
#    adb guarda un rato los anuncios viejos (el puerto cambia cada vez que se enciende): se prueban todos los del móvil.
function ConectarAnunciada {
    foreach ($c in @(Servicios '_adb-tls-connect' | Where-Object { $_ })) {
        & $adb connect $c | Out-Null
        Start-Sleep -Seconds 1
        if (EsElNote $c) { return $c }
    }
    return $null
}
$tls = $null
$con = Esperar '_adb-tls-connect' 15
if ($con) {
    $tls = ConectarAnunciada
    if ($tls) { $con = $tls; Apuntar "Conectado sin cable y sin código ($con)." }
}
if (-not $tls) {
# 1) Vincular: el móvil anuncia el puerto de vinculación mientras está abierta su ventana del código.
Write-Host 'Hace falta vincular: en el móvil, «Vincular dispositivo con código de vinculación». Buscando esa ventana (hasta 60 s)…'
$vincular = Esperar '_adb-tls-pairing' 60
if (-not $vincular) {
    Write-Host 'No la encuentro sola. Escribe la «Dirección IP y puerto» que sale en la ventana del código (ej. 192.168.1.20:41234):'
    $vincular = (Read-Host 'IP:puerto').Trim()
}
Apuntar "Vinculando con $vincular (el código lo pide adb ahora)."
& $adb pair $vincular
if ($LASTEXITCODE -ne 0) { Apuntar 'La vinculación falló (¿código mal tecleado o ventana cerrada?). Vuelve a abrirla y relanza el script.'; exit 1 }
Apuntar 'Vinculado.'

# 2) Conectar por la depuración inalámbrica (su puerto cambia cada vez que se activa).
$con = Esperar '_adb-tls-connect' 20
if ($con) { $tls = ConectarAnunciada }
if (-not $tls) {
    Write-Host 'No encuentro el puerto de conexión. Escribe la «Dirección IP y puerto» de la pantalla de Depuración inalámbrica:'
    $con = (Read-Host 'IP:puerto').Trim()
    & $adb connect $con | Out-Null
    Start-Sleep -Seconds 2
    if (EsElNote $con) { $tls = $con }
}
if ($tls) { $con = $tls }
if (-not $tls) { Apuntar "No se pudo conectar por la depuración inalámbrica ($con)."; exit 1 }
Apuntar "Conectado sin cable ($tls)."
}

# 3) Volver a abrir la depuración por WiFi de siempre (puerto 5555), la que usan el asistente y el puente.
$ip = ($con, $tls | Where-Object { $_ -match '^\d+\.\d+\.\d+\.\d+:' } | Select-Object -First 1).Split(':')[0]
& $adb -s $tls tcpip 5555 | Out-Null
Start-Sleep -Seconds 4
$ok = $false
for ($i = 0; $i -lt 5 -and -not $ok; $i++) {
    & $adb connect "${ip}:5555" | Out-Null
    Start-Sleep -Seconds 2
    $ok = EsElNote "${ip}:5555"
}
if ($ok) {
    Apuntar "Depuración por WiFi de siempre abierta otra vez (${ip}:5555). El asistente y el puente se conectan solos."
    & $adb disconnect $tls 2>$null | Out-Null   # que no haya dos caminos al mismo móvil
} else {
    Apuntar "El puerto 5555 no respondió; queda la conexión inalámbrica ($tls), que el puente también usa."
}
if ($Serie) { [IO.File]::WriteAllText($movilTxt, $Serie); Apuntar 'Móvil guardado en movil.txt para el puente.' }
Write-Host ''
Write-Host 'Listo. Puedes cerrar esta pestaña.'
