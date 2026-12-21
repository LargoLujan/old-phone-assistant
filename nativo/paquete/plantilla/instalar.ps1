# Instala «Old Phone Assistant» en este PC, desde la carpeta donde está este fichero (no se copia a otro sitio: deja la
# carpeta donde quieras tenerla y luego lanza Instalar.cmd).
#   1) comprueba que es Windows 11 y quita la marca de «descargado de Internet» a los ficheros;
#   2) comprueba el Python que va dentro (no hace falta instalar Python);
#   3) instala la cámara «Note 10+» en Windows (lo único que pide permiso de administrador: el aviso de Windows);
#   4) pone el asistente de la webcam y el puente al iniciar sesión, y los arranca.
# Opciones: -SinCamara (no instala la cámara), -SinAccesos (no toca el inicio de sesión), -SinArrancar.
param([switch]$SinCamara, [switch]$SinAccesos, [switch]$SinArrancar)
$ErrorActionPreference = 'Stop'
$raiz = $PSScriptRoot
$py = Join-Path $raiz 'python\python.exe'
$pyw = Join-Path $raiz 'python\pythonw.exe'
$asistente = Join-Path $raiz 'asistente_note10.py'
$puente = Join-Path $raiz 'nativo\puente_portatil\puente.exe'
function Paso($t) { Write-Host "· $t" }
function Fallo($t) { Write-Host $t -ForegroundColor Red; exit 1 }

Write-Host "Old Phone Assistant: instalación en $raiz" -ForegroundColor Cyan

# 1) Windows 11 (la cámara virtual de Windows no existe en Windows 10)
$compilacion = [Environment]::OSVersion.Version.Build
if ($compilacion -lt 22000) { Fallo "Hace falta Windows 11: este PC tiene la compilación $compilacion (Windows 10 no puede crear la cámara «Note 10+»)." }
Get-ChildItem -LiteralPath $raiz -Recurse -File | Unblock-File
Paso "Windows 11 (compilación $compilacion): bien."

# El menú de apps del móvil: de la lista completa (apps_todas.txt), solo las que hay en este PC; las webs, siempre
$todas = Join-Path $raiz 'nativo\puente_portatil\apps_todas.txt'
if (Test-Path $todas) {
    $hay = @{}
    try { Get-StartApps | ForEach-Object { $hay[$_.AppID] = $true } } catch { }
    $total = 0; $quedan = 0
    $lineas = foreach ($l in [IO.File]::ReadAllLines($todas)) {
        $c = $l -split '\|'
        if ($l.TrimStart().StartsWith('#') -or $c.Count -lt 3) { $l; continue }
        $total++
        $d = $c[2].Trim()
        if ($d.StartsWith('https://') -or $hay.ContainsKey($d)) { $quedan++; $l }
    }
    [IO.File]::WriteAllLines((Join-Path $raiz 'nativo\puente_portatil\apps.txt'), [string[]]$lineas, (New-Object Text.UTF8Encoding($false)))
    Paso "Menú de apps del móvil: $quedan de $total (las que hay en este PC; la lista completa, en nativo\puente_portatil\apps_todas.txt)."
}

# Otro Mando funcionando desde otra carpeta usaría los mismos puertos y la misma cámara
$otros = @(Get-CimInstance Win32_Process | Where-Object {
    ($_.Name -eq 'puente.exe' -and $_.ExecutablePath -and $_.ExecutablePath -ne $puente) -or
    ($_.Name -match '^pythonw?\.exe$' -and $_.CommandLine -match 'asistente_note10\.py' -and $_.CommandLine -notlike "*$asistente*") })
if ($otros.Count) { Fallo "Ya hay un Old Phone Assistant funcionando desde otra carpeta. Ciérralo antes (Desinstalar.cmd de esa carpeta)." }

# 2) el Python de dentro
$r = & $py -c "import av, numpy, PIL, sys; print(sys.version.split()[0])" 2>&1
if ($LASTEXITCODE -ne 0) { Fallo "El Python del paquete no arranca: $r" }
Paso "Python $r (va dentro de la carpeta): bien."

# 3) la cámara «Note 10+» (administrador)
if (-not $SinCamara) {
    $nueva = Join-Path $raiz 'camara_nativa\fuente\x64\Release\VCamSampleSource.dll'
    $instalada = Join-Path $env:ProgramFiles 'Note10Cam\Note10CamFuente.dll'
    if ((Test-Path $instalada) -and (Get-FileHash $nueva).Hash -eq (Get-FileHash $instalada).Hash) {
        Paso "La cámara «Note 10+» ya estaba instalada en Windows."
    } else {
        Paso "Instalo la cámara «Note 10+» en Windows: acepta el aviso de Windows (UAC)…"
        try {
            $p = Start-Process powershell -Verb RunAs -Wait -PassThru -ArgumentList "-NoProfile -ExecutionPolicy Bypass -File `"$(Join-Path $raiz 'camara_nativa\instalar_camara.ps1')`""
        } catch { Fallo "No se instaló la cámara: el aviso de Windows se canceló. Vuelve a lanzar Instalar.cmd." }
        if ($p.ExitCode -ne 0 -or -not (Test-Path $instalada) -or (Get-FileHash $nueva).Hash -ne (Get-FileHash $instalada).Hash) {
            Fallo "La cámara no quedó instalada: mira camara_nativa\instalacion.log."
        }
        Paso "Cámara «Note 10+» instalada."
    }
}

# 4) al iniciar sesión (si ya había accesos de otra carpeta, se guardan en copia_accesos)
if (-not $SinAccesos) {
    $inicio = [Environment]::GetFolderPath('Startup')
    $shell = New-Object -ComObject WScript.Shell
    function Acceso($nombre, $destino, $argumentos, $carpeta) {
        $lnk = Join-Path $inicio "$nombre.lnk"
        if (Test-Path $lnk) {
            $viejo = $shell.CreateShortcut($lnk)
            if (-not $viejo.TargetPath.StartsWith($raiz, [StringComparison]::OrdinalIgnoreCase)) {
                $copia = Join-Path $raiz 'copia_accesos'
                New-Item -ItemType Directory -Force -Path $copia | Out-Null
                Copy-Item $lnk (Join-Path $copia "$nombre.lnk") -Force
                Paso "Había un «$nombre» de otra carpeta: guardado en copia_accesos."
            }
        }
        $a = $shell.CreateShortcut($lnk)
        $a.TargetPath = $destino; $a.Arguments = $argumentos; $a.WorkingDirectory = $carpeta
        $a.Save()
    }
    Acceso 'Asistente Note 10+' $pyw "`"$asistente`"" $raiz
    Acceso 'Puente Note 10+' $puente '' (Split-Path $puente)
    Paso "El asistente de la webcam y el puente arrancarán solos al iniciar sesión."
}

# 5) arrancarlos ahora (si no están ya)
if (-not $SinArrancar) {
    $procesos = @(Get-CimInstance Win32_Process)
    if (-not ($procesos | Where-Object { $_.Name -match '^pythonw?\.exe$' -and $_.CommandLine -like "*$asistente*" })) {
        Start-Process $pyw -ArgumentList "`"$asistente`"" -WorkingDirectory $raiz
    }
    if (-not ($procesos | Where-Object { $_.Name -eq 'puente.exe' -and $_.ExecutablePath -eq $puente })) {
        Start-Process $puente -WorkingDirectory (Split-Path $puente)
    }
    Paso "Asistente y puente arrancados (el puente sale como un icono junto al reloj)."
}

Write-Host ""
Write-Host "Listo. Ahora:" -ForegroundColor Green
Write-Host "  1. Enchufa el Note por cable USB."
Write-Host "  2. En el móvil saldrá «¿Permitir depuración USB?»: marca «Permitir siempre desde este ordenador» y pulsa Permitir."
Write-Host "  3. Abre la app «Old Phone Assistant» en el móvil: se enlaza sola con este PC en unos segundos."
Write-Host "La copia sola de fotos está apagada en este PC (se enciende borrando fotos\copia_apagada.txt)."
