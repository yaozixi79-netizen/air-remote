# AirRemote v1.1.1 正式版交付与验证记录

- **Windows 10 / 11 (x64) 桌面软件**：`AirRemote.exe`（26.20 MB，无黑框单文件 EXE，内置 Win10/11 原生应用清单与 PerMonitorV2 DPI 声明）
  - SHA-256：`E4CD601BDB2081FB7C9A1A65D215F759A2D83F13676D2E21B8F607D1EEC2CCEA`
- **全安卓通用安装包**：`AirRemote-android.apk`（4.85 MB，`com.airremote.client`，`versionName = 1.1.1`，`versionCode = 3`，Android 8.0+ / HarmonyOS 2–4 通用，正式签名）
  - SHA-256：`29AD84D294FCC4E4AC60D2A5BA77D25CA478F9B751D18125EECEC1F44227A526`
  - APK 签名证书 SHA-256：`6B:5F:99:41:1D:B5:88:EF:C7:32:6C:5D:DD:A0:82:7B:61:7B:A4:78:49:68:79:B5:7D:40:A7:97:A0:C2:BD:EA`
- **使用、构建与升级说明**：见 [README.md](../README.md) 与 [UPGRADE-1.1.1.md](./UPGRADE-1.1.1.md)
- **自动化验证**：
  - Windows `pytest`：**32 / 32 通过**（含协议与目标锁定、WSS/TLS 持久身份、剪贴板保护与 `SendInput` 校验、Win10 DPI/DWM/工作区/防火墙/互斥量兼容单测）
  - Windows 单文件 EXE 打包 + PE `RT_MANIFEST` 资源段校验通过（GitHub Actions `Build AirRemote Windows EXE` 通过）
  - Android JUnit：**13 / 13 通过**（`AirRemoteUnitTest` 6 + `DraftAndInputSafetyTest` 5 + `TlsPinningTest` 2）+ Release `apksigner` 正式签名校验通过（GitHub Actions `Build AirRemote Android APK` 通过）
