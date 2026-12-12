param([string]$Output, [string]$JavaExe, [string]$PythonExe = 'python')
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
if (-not $Output) { $Output = Join-Path '.work' ('bench-' + (Get-Date -Format 'yyyyMMdd-HHmmss')) }
if (-not $JavaExe) {
    $JavaExe = 'java'
    $homeDir = $env:JAVA_HOME
    if (-not $homeDir -and $env:ProgramFiles) {
        $homeDir = Get-ChildItem -Path "$env:ProgramFiles\Java\jdk-*" -Directory -ErrorAction SilentlyContinue |
            Sort-Object -Property Name -Descending | Select-Object -First 1 -ExpandProperty FullName
    }
    if ($homeDir) { $JavaExe = Join-Path $homeDir 'bin/java.exe' }
}
if (!(Test-Path -LiteralPath 'dist/TraceLoom.jar')) { throw 'Run build.ps1 first' }
if (Test-Path -LiteralPath $Output) { throw 'Choose a new output folder to preserve previous measurements' }
New-Item -ItemType Directory -Path $Output -Force | Out-Null
foreach ($i in 1..3) {
    & $JavaExe -Xmx2g -cp dist/TraceLoom.jar loom.Benchmark 500000 20260608 "$Output/benchmark-500k-$i.json"
    if ($LASTEXITCODE) { throw "In-process benchmark $i failed" }
}
foreach ($i in 1..3) {
    & $PythonExe -B tools/http_bench.py --jar dist/TraceLoom.jar --java $JavaExe --report "$Output/http-500k-$i.json" --count 500000 --seed 20260608
    if ($LASTEXITCODE) { throw "HTTP benchmark $i failed" }
}
& $PythonExe -X utf8 -B tools/summarize.py $Output
if ($LASTEXITCODE) { throw 'Failed to summarize reports' }
Write-Host "Verified reports in $Output"
