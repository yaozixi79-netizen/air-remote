# AirRemote 正式版交付与验证记录

（本文档与最新构建同步，完整成品位于 `D:\air-remote\dist\`）

- **Windows 11 桌面软件**：`D:\air-remote\dist\AirRemote.exe`（22.32 MB，无黑框独立 EXE）
- **全安卓通用安装包**：`D:\air-remote\dist\AirRemote-android.apk`（4.82 MB，Android 8.0+ 全品牌通用）
- **使用与构建说明**：见根目录 `D:\air-remote\README.md`
- **自动化验证**：Windows `pytest` 11/11 通过 + EXE 冒烟通过；Android JUnit 5/5 通过 + APK 签名校验通过。
