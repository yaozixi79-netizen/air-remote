$ErrorActionPreference = "Stop"
$AndroidDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$ProjectRoot = Split-Path -Parent $AndroidDir
$Toolchain = Join-Path $ProjectRoot ".toolchain"
$JdkDir = Join-Path $Toolchain "jdk17"
$SdkDir = Join-Path $Toolchain "android-sdk"
$GradleBat = Join-Path $Toolchain "gradle\bin\gradle.bat"
$DistDir = Join-Path $ProjectRoot "dist"

$env:JAVA_HOME = $JdkDir
$env:ANDROID_HOME = $SdkDir
$env:ANDROID_SDK_ROOT = $SdkDir
$env:GRADLE_USER_HOME = Join-Path $Toolchain "gradle-cache"
$env:PATH = "$JdkDir\bin;$SdkDir\platform-tools;$env:PATH"

New-Item -ItemType Directory -Force -Path $DistDir | Out-Null

Set-Location $AndroidDir
& $GradleBat testDebugUnitTest assembleRelease --no-daemon
if ($LASTEXITCODE -ne 0) { throw "Gradle build failed with exit code $LASTEXITCODE" }

$BuiltApk = Join-Path $AndroidDir "app\build\outputs\apk\release\app-release.apk"
if (-not (Test-Path $BuiltApk)) {
    throw "Expected APK not found at $BuiltApk"
}

$OutApk = Join-Path $DistDir "AirRemote-android.apk"
Copy-Item -Path $BuiltApk -Destination $OutApk -Force
Write-Host "Built APK: $OutApk"
