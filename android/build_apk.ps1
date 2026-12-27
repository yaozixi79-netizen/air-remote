param(
    [ValidateSet("Release", "Debug")]
    [string]$BuildType = "Release"
)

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

if ($BuildType -eq "Release") {
    $requiredVars = @(
        "AIRREMOTE_SIGNING_STORE_FILE",
        "AIRREMOTE_SIGNING_STORE_PASSWORD",
        "AIRREMOTE_SIGNING_KEY_ALIAS",
        "AIRREMOTE_SIGNING_KEY_PASSWORD"
    )
    $missing = @()
    foreach ($v in $requiredVars) {
        $val = [Environment]::GetEnvironmentVariable($v)
        if ([string]::IsNullOrWhiteSpace($val)) {
            $missing += $v
        }
    }
    if ($missing.Count -gt 0) {
        throw "Release APK requires signing environment variables: $($missing -join ', '). Use -BuildType Debug for unsigned local debug testing."
    }
}

New-Item -ItemType Directory -Force -Path $DistDir | Out-Null

Set-Location $AndroidDir
$gradleTask = if ($BuildType -eq "Debug") { "assembleDebug" } else { "assembleRelease" }
& $GradleBat testDebugUnitTest $gradleTask --no-daemon
if ($LASTEXITCODE -ne 0) { throw "Gradle build failed with exit code $LASTEXITCODE" }

if ($BuildType -eq "Debug") {
    $BuiltApk = Join-Path $AndroidDir "app\build\outputs\apk\debug\app-debug.apk"
    $OutApk = Join-Path $DistDir "AirRemote-android-debug.apk"
} else {
    $BuiltApk = Join-Path $AndroidDir "app\build\outputs\apk\release\app-release.apk"
    $OutApk = Join-Path $DistDir "AirRemote-android.apk"
}

if (-not (Test-Path $BuiltApk)) {
    throw "Expected APK not found at $BuiltApk"
}

Copy-Item -Path $BuiltApk -Destination $OutApk -Force
Write-Host "Built APK: $OutApk"
