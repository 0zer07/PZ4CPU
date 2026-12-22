param(
    [switch]$SkipTests,
    [switch]$RunBenchmarks,
    [switch]$InstallToZomboid,
    [string]$PzDir = "C:\Program Files (x86)\Steam\steamapps\common\ProjectZomboid"
)

$ErrorActionPreference = "Stop"

$Root = $PSScriptRoot
$PzJar = Join-Path $PzDir "projectzomboid.jar"
$ZbJar = Join-Path $PzDir "ZombieBuddy.jar"

$LocalJavac = Join-Path $Root ".tools\jdk25\bin\javac.exe"
$LocalJar = Join-Path $Root ".tools\jdk25\bin\jar.exe"
$Javac = if (Test-Path $LocalJavac) { $LocalJavac } elseif ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\javac.exe"))) { Join-Path $env:JAVA_HOME "bin\javac.exe" } else { "javac" }
$JarExe = if (Test-Path $LocalJar) { $LocalJar } elseif ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\jar.exe"))) { Join-Path $env:JAVA_HOME "bin\jar.exe" } else { "jar" }
$PzJava = Join-Path $PzDir "jre64\bin\java.exe"
if (-not (Test-Path $PzJava)) {
    $PzJava = if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) { Join-Path $env:JAVA_HOME "bin\java.exe" } else { "java" }
}

if (-not (Get-Command $Javac -ErrorAction SilentlyContinue)) { throw "javac not found. Install JDK 21+ and set JAVA_HOME or add javac to PATH." }
if (-not (Test-Path $PzJar)) { throw "projectzomboid.jar not found at $PzJar (pass -PzDir to override)" }
if (-not (Test-Path $ZbJar)) { throw "ZombieBuddy.jar not found at $ZbJar (pass -PzDir to override)" }

$BuildMain = Join-Path $Root "build\classes\main"
$BuildTest = Join-Path $Root "build\classes\test"
$ModDir = Join-Path $Root "mod\PZ4CPU"
$ModJarDir = Join-Path $ModDir "42\media\java\client"
$OutJar = Join-Path $ModJarDir "PZ4CPU.jar"

New-Item -ItemType Directory -Force -Path $BuildMain, $BuildTest, $ModJarDir | Out-Null

# Clean stale classes
Get-ChildItem -Path $BuildMain -Recurse -File -ErrorAction SilentlyContinue | Remove-Item -Force
Get-ChildItem -Path $BuildTest -Recurse -File -ErrorAction SilentlyContinue | Remove-Item -Force

$Cp = "$PzJar;$ZbJar"

# 1. Compile main sources
$MainSources = Get-ChildItem -Path (Join-Path $Root "src\main\java") -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
Write-Host "[PZ4CPU] Compiling $($MainSources.Count) main Java sources..." -ForegroundColor Cyan

$MainArgFile = Join-Path $Root "build\main-sources.txt"
$MainSources | ForEach-Object { "`"$($_ -replace '\\', '/')`"" } | Set-Content -Path $MainArgFile -Encoding ASCII

& $Javac --release 21 -Xlint:unchecked -Xlint:deprecation -encoding UTF-8 -cp $Cp -d $BuildMain "@$MainArgFile"
if ($LASTEXITCODE -ne 0) { throw "Main compilation failed with exit code $LASTEXITCODE" }

# 2. Package PZ4CPU.jar
Write-Host "[PZ4CPU] Packaging $OutJar..." -ForegroundColor Cyan
$ManifestPath = Join-Path $Root "build\MANIFEST.MF"
@"
Manifest-Version: 1.0
Implementation-Title: PZ4CPU Multi-Core Performance Engine
Implementation-Version: 1.1.1
Created-By: PZ4CPU Build Pipeline
"@ | Set-Content -Path $ManifestPath -Encoding ASCII

& $JarExe cfm $OutJar $ManifestPath -C $BuildMain .
if ($LASTEXITCODE -ne 0) { throw "JAR packaging failed with exit code $LASTEXITCODE" }

$JarSizeKb = [Math]::Round((Get-Item $OutJar).Length / 1024.0, 1)
Write-Host "[PZ4CPU] Built PZ4CPU.jar ($JarSizeKb KB)" -ForegroundColor Green

# 3. Compile test sources (if present)
$TestSrcRoot = Join-Path $Root "src\test\java"
if (Test-Path $TestSrcRoot) {
    $TestSources = Get-ChildItem -Path $TestSrcRoot -Recurse -Filter "*.java" | ForEach-Object { $_.FullName }
    if ($TestSources.Count -gt 0) {
        Write-Host "[PZ4CPU] Compiling $($TestSources.Count) test/benchmark Java sources..." -ForegroundColor Cyan
        $TestArgFile = Join-Path $Root "build\test-sources.txt"
        $TestSources | ForEach-Object { "`"$($_ -replace '\\', '/')`"" } | Set-Content -Path $TestArgFile -Encoding ASCII
        & $Javac --release 21 -encoding UTF-8 -cp "$Cp;$BuildMain" -d $BuildTest "@$TestArgFile"
        if ($LASTEXITCODE -ne 0) { throw "Test compilation failed with exit code $LASTEXITCODE" }
    }
}

# 4. Run Correctness Tests
if (-not $SkipTests -and (Test-Path (Join-Path $BuildTest "com\pz4cpu\CorrectnessTestSuite.class"))) {
    Write-Host "[PZ4CPU] Running CorrectnessTestSuite on Zulu OpenJDK 25..." -ForegroundColor Cyan
    & $PzJava --enable-native-access=ALL-UNNAMED --add-exports=java.base/jdk.internal.misc=ALL-UNNAMED `
        --add-opens=java.base/java.lang=ALL-UNNAMED `
        -XX:+UseShenandoahGC -Xms512m -Xmx2g `
        -cp "$BuildTest;$OutJar;$Cp" com.pz4cpu.CorrectnessTestSuite
    if ($LASTEXITCODE -ne 0) { throw "CorrectnessTestSuite FAILED (exit $LASTEXITCODE)" }
}

# 5. Run Benchmarks (optional flag)
if ($RunBenchmarks -and (Test-Path (Join-Path $BuildTest "com\pz4cpu\PZ4CPUBenchmarkHarness.class"))) {
    Write-Host "[PZ4CPU] Running PZ4CPUBenchmarkHarness on Zulu OpenJDK 25..." -ForegroundColor Cyan
    & $PzJava --enable-native-access=ALL-UNNAMED --add-exports=java.base/jdk.internal.misc=ALL-UNNAMED `
        -XX:+UseShenandoahGC -Xms1g -Xmx4g `
        -cp "$BuildTest;$OutJar;$Cp" com.pz4cpu.PZ4CPUBenchmarkHarness
    if ($LASTEXITCODE -ne 0) { throw "PZ4CPUBenchmarkHarness FAILED (exit $LASTEXITCODE)" }
}

# 6. Optional install to %USERPROFILE%\Zomboid\mods\PZ4CPU
if ($InstallToZomboid) {
    $TargetModDir = Join-Path $env:USERPROFILE "Zomboid\mods\PZ4CPU"
    Write-Host "[PZ4CPU] Installing mod to $TargetModDir..." -ForegroundColor Cyan
    if (Test-Path $TargetModDir) { Remove-Item $TargetModDir -Recurse -Force }
    Copy-Item -Path $ModDir -Destination $TargetModDir -Recurse -Force
    Write-Host "[PZ4CPU] Installed! Enable 'PZ4CPU' in Project Zomboid's Mods menu (requires ZombieBuddy)." -ForegroundColor Green
}
