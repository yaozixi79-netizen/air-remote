# AirRemote v1.2.0 交付与验证记录

- **Windows 10 / 11 (x64) 桌面软件**：`AirRemote.exe`（25.14 MB，无黑框单文件 EXE，内置 Win10/11 原生应用清单与 PerMonitorV2 DPI 声明）
  - SHA-256：`EC15213AECAC4A512A2BAF02A9C3C1D43C96541D0DAFCECA185850F86424F410`
- **全安卓通用安装包**：`AirRemote-android.apk`（4.85 MB，`com.airremote.client`，`versionName = 1.2.0`，`versionCode = 4`，Android 8.0+ / HarmonyOS 2–4 通用，正式签名，支持从 `v1.1.1` 直接覆盖升级）
  - SHA-256：`A7B1BB778EB95C26788F8EDD14481B27496B9C53284A86E28971DAC47818CD84`
  - APK 签名证书 SHA-256：`6B:5F:99:41:1D:B5:88:EF:C7:32:6C:5D:DD:A0:82:7B:61:7B:A4:78:49:68:79:B5:7D:40:A7:97:A0:C2:BD:EA`
- **核心升级内容**：
  - Windows 端新增高 DPI 暗色「软件设置与更新」弹窗、`settings.json` 持久化、用户级开机自启（`HKCU\...\Run`）、GitHub Releases 异步版本检测与 `.exe` / `.apk` 资产解析、启动静默检查横幅及托盘快捷入口。
  - 双端协议 v3 向后兼容协同扩展：握手上报 `clientVersion` / `serverVersion` 与动态 `capabilities`、`host_state` 实时推送、手机顶部平滑局域网 RTT 延迟显示、电脑端草稿锁定窗口可视化、手机端提交模式持久化、白名单安全快捷按键条、以及隐私可控的按需拉取电脑纯文本剪贴板。
- **使用、构建与升级说明**：见 [README.md](../README.md) 与 [UPGRADE-1.1.1.md](./UPGRADE-1.1.1.md)
- **自动化验证**：
  - Windows `pytest`：**40 / 40 通过**（含设置持久化、开机自启注册表、GitHub 更新解析/HTTP 状态、白名单快捷键与部分注入保护、剪贴板只读保护与 WSS 协同集成测试）
  - Windows 单文件 EXE 打包 + PE `RT_MANIFEST` 资源段校验通过
  - Android JUnit：**14 / 14 通过**（`AirRemoteUnitTest` 7 + `DraftAndInputSafetyTest` 5 + `TlsPinningTest` 2）+ Release `apksigner` 正式签名校验通过（GitHub Actions `Build AirRemote Android APK` 通过）
  - GitHub Actions `Build AirRemote Windows EXE` 与 `Build AirRemote Android APK` 均已通过
