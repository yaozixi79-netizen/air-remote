$ErrorActionPreference = "Stop"
$ProjectRoot = Split-Path -Parent (Split-Path -Parent $MyInvocation.MyCommand.Path)
$Toolchain = Join-Path $ProjectRoot ".toolchain"
$Downloads = Join-Path $Toolchain "downloads"
$JdkDir = Join-Path $Toolchain "jdk17"
$GradleDir = Join-Path $Toolchain "gradle"
$SdkDir = Join-Path $Toolchain "android-sdk"

New-Item -ItemType Directory -Force -Path $Toolchain, $Downloads, $SdkDir | Out-Null

function Download-File($Urls, $OutPath) {
    if ((Test-Path $OutPath) -and ((Get-Item $OutPath).Length -gt 1000000)) {
        Write-Host "Using cached $OutPath"
        return
    }
    $curlCmd = Get-Command "curl.exe" -ErrorAction SilentlyContinue
    foreach ($u in $Urls) {
        Write-Host "Downloading $u ..."
        try {
            if ($curlCmd) {
                & $curlCmd.Source -fL --retry 3 --connect-timeout 20 -o $OutPath $u
                if ($LASTEXITCODE -eq 0 -and (Test-Path $OutPath) -and ((Get-Item $OutPath).Length -gt 1000000)) {
                    return
                }
            } else {
                # Fallback for Windows 10 builds prior to 1803 where curl.exe is not preinstalled
                [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
                Invoke-WebRequest -Uri $u -OutFile $OutPath -UseBasicParsing
                if ((Test-Path $OutPath) -and ((Get-Item $OutPath).Length -gt 1000000)) {
                    return
                }
            }
        } catch {}
    }
    throw "Failed to download $OutPath"
}

# 1. Portable JDK 17
if (-not (Test-Path (Join-Path $JdkDir "bin\java.exe"))) {
    $jdkZip = Join-Path $Downloads "jdk17.zip"
    Download-File @(
        "https://mirrors.tuna.tsinghua.edu.cn/Adoptium/17/jdk/x64/windows/OpenJDK17U-jdk_x64_windows_hotspot_17.0.14_7.zip",
        "https://aka.ms/download-jdk/microsoft-jdk-17-windows-x64.zip"
    ) $jdkZip
    $tmpJdk = Join-Path $Toolchain "tmp-jdk"
    if (Test-Path $tmpJdk) { Remove-Item -Recurse -Force $tmpJdk }
    Expand-Archive -Path $jdkZip -DestinationPath $tmpJdk -Force
    $inner = Get-ChildItem -Path $tmpJdk -Directory | Select-Object -First 1
    if (Test-Path $JdkDir) { Remove-Item -Recurse -Force $JdkDir }
    Move-Item -Path $inner.FullName -Destination $JdkDir
    Remove-Item -Recurse -Force $tmpJdk
}

# 2. Portable Gradle 8.7
if (-not (Test-Path (Join-Path $GradleDir "bin\gradle.bat"))) {
    $gradleZip = Join-Path $Downloads "gradle-8.7-bin.zip"
    Download-File @(
        "https://mirrors.cloud.tencent.com/gradle/gradle-8.7-bin.zip",
        "https://services.gradle.org/distributions/gradle-8.7-bin.zip"
    ) $gradleZip
    $tmpG = Join-Path $Toolchain "tmp-gradle"
    if (Test-Path $tmpG) { Remove-Item -Recurse -Force $tmpG }
    Expand-Archive -Path $gradleZip -DestinationPath $tmpG -Force
    $innerG = Get-ChildItem -Path $tmpG -Directory | Select-Object -First 1
    if (Test-Path $GradleDir) { Remove-Item -Recurse -Force $GradleDir }
    Move-Item -Path $innerG.FullName -Destination $GradleDir
    Remove-Item -Recurse -Force $tmpG
}

# 3. Android Command-Line Tools
$CmdToolsLatest = Join-Path $SdkDir "cmdline-tools\latest"
if (-not (Test-Path (Join-Path $CmdToolsLatest "bin\sdkmanager.bat"))) {
    $cliZip = Join-Path $Downloads "cmdline-tools.zip"
    Download-File @(
        "https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip"
    ) $cliZip
    $tmpC = Join-Path $Toolchain "tmp-cmdline"
    if (Test-Path $tmpC) { Remove-Item -Recurse -Force $tmpC }
    Expand-Archive -Path $cliZip -DestinationPath $tmpC -Force
    New-Item -ItemType Directory -Force -Path (Join-Path $SdkDir "cmdline-tools") | Out-Null
    if (Test-Path $CmdToolsLatest) { Remove-Item -Recurse -Force $CmdToolsLatest }
    Move-Item -Path (Join-Path $tmpC "cmdline-tools") -Destination $CmdToolsLatest
    Remove-Item -Recurse -Force $tmpC
}

# 4. Install Android SDK 34 + build-tools 34.0.0 + platform-tools
$env:JAVA_HOME = $JdkDir
$env:ANDROID_HOME = $SdkDir
$env:ANDROID_SDK_ROOT = $SdkDir
$SdkManager = Join-Path $CmdToolsLatest "bin\sdkmanager.bat"

if (-not (Test-Path (Join-Path $SdkDir "platforms\android-34\android.jar"))) {
    Write-Host "Accepting Android SDK licenses and installing API 34 packages..."
    $yesStream = ("y`n" * 20)
    $yesStream | & $SdkManager --sdk_root="$SdkDir" --licenses | Out-Null
    & $SdkManager --sdk_root="$SdkDir" "platform-tools" "platforms;android-34" "build-tools;34.0.0"
    if ($LASTEXITCODE -ne 0) { throw "sdkmanager failed with code $LASTEXITCODE" }
}

# Write local.properties for Gradle
$escapedSdk = $SdkDir.Replace("\", "\\")
Set-Content -Encoding ASCII -Path (Join-Path (Split-Path -Parent $MyInvocation.MyCommand.Path) "local.properties") -Value "sdk.dir=$escapedSdk"

Write-Host "TOOLCHAIN_READY: JAVA=$JdkDir SDK=$SdkDir GRADLE=$GradleDir"
