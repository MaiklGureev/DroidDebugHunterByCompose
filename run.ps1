param([ValidateSet('run', 'test', 'createDistributable', 'packageMsi')][string]$Task = 'run')
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
$candidates = @()
if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
$candidates += @(Get-ChildItem -LiteralPath (Join-Path $env:USERPROFILE '.jdks') -Directory -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName)
foreach ($base in @('C:\Program Files\Java', 'C:\Program Files\Eclipse Adoptium', 'C:\Program Files\Amazon Corretto')) {
    $candidates += @(Get-ChildItem -LiteralPath $base -Directory -ErrorAction SilentlyContinue | Select-Object -ExpandProperty FullName)
}
$selectedJdk = $null
foreach ($candidate in $candidates) {
    $release = Join-Path $candidate 'release'
    if ((Test-Path -LiteralPath $release) -and (Test-Path -LiteralPath (Join-Path $candidate 'bin\javac.exe'))) {
        if ((Get-Content -LiteralPath $release -Raw) -match 'JAVA_VERSION="17\.') { $selectedJdk = $candidate; break }
    }
}
if (!$selectedJdk) { throw 'JDK 17 is required. Install it in %USERPROFILE%\.jdks or set JAVA_HOME to its directory, then run this script again.' }
$previousJava = $env:JAVA_HOME
$previousPath = $env:Path
$previousTemp = $env:TEMP
$previousTmp = $env:TMP
$previousGradle = $env:GRADLE_USER_HOME
try {
    $tempDir = 'C:\tmpj'
    New-Item -ItemType Directory -Path $tempDir -Force | Out-Null
    $env:TEMP = $tempDir
    $env:TMP = $tempDir
    $env:JAVA_HOME = $selectedJdk
    $env:Path = "$selectedJdk\bin;$env:Path"
    if (!$env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME = Join-Path $env:USERPROFILE '.gradle' }
    Write-Host "JDK: $selectedJdk"
    & (Join-Path $PSScriptRoot 'gradlew.bat') $Task --no-daemon --console=plain
    if ($LASTEXITCODE -ne 0) { throw "Gradle failed with exit code $LASTEXITCODE" }
} finally {
    $env:JAVA_HOME = $previousJava
    $env:Path = $previousPath
    $env:TEMP = $previousTemp
    $env:TMP = $previousTmp
    $env:GRADLE_USER_HOME = $previousGradle
}
