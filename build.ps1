param([switch]$SkipTests)
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
$javaHome = $env:JAVA_HOME
if (-not $javaHome -and $env:ProgramFiles) {
    $javaHome = Get-ChildItem -Path "$env:ProgramFiles\Java\jdk-*" -Directory -ErrorAction SilentlyContinue |
        Sort-Object -Property Name -Descending | Select-Object -First 1 -ExpandProperty FullName
}
function Get-JdkTool([string]$Name) {
    if ($javaHome) { return Join-Path $javaHome "bin/$Name" }
    return (Get-Command $Name -CommandType Application -ErrorAction Stop | Select-Object -First 1).Source
}
$javac = Get-JdkTool 'javac'
$java = Get-JdkTool 'java'
$jar = Get-JdkTool 'jar'
$root = Join-Path '.work' ('compile-' + [Guid]::NewGuid().ToString('N'))
$main = Join-Path $root 'main'
$tests = Join-Path $root 'tests'
New-Item -Path $main,$tests,'dist' -ItemType Directory -Force | Out-Null
$src = (Get-ChildItem -LiteralPath 'src/main/java/loom' -File -Filter '*.java').FullName
& $javac --release 17 -encoding UTF-8 -Xlint:all -Werror -d $main $src
if ($LASTEXITCODE) { throw 'Compilation failed' }
& $jar --create --file "$root/TraceLoom.jar" --main-class loom.Main -C $main . -C 'src/main/resources' web
if ($LASTEXITCODE) { throw 'Packaging failed' }
if (-not $SkipTests) {
    $testSources = Get-ChildItem -LiteralPath 'src/test/java/loom' -File -Filter '*Test.java'
    & $javac --release 17 -encoding UTF-8 -Xlint:all -Werror -cp "$root/TraceLoom.jar" -d $tests $testSources.FullName
    if ($LASTEXITCODE) { throw 'Test compilation failed' }
    foreach ($source in $testSources) {
        & $java '-Dfile.encoding=UTF-8' -Xmx512m -cp ("$root/TraceLoom.jar" + [IO.Path]::PathSeparator + $tests) ("loom." + $source.BaseName)
        if ($LASTEXITCODE) { throw $source.Name }
    }
}
Copy-Item -LiteralPath "$root/TraceLoom.jar" -Destination 'dist/TraceLoom.jar' -Force
Write-Host 'Ready: java -jar dist/TraceLoom.jar --open'
