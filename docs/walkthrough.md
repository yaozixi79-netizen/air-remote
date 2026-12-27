# AirRemote v1.2.1 交付与验证记录

- **Windows 10 / 11 (x64) 桌面软件**：`AirRemote.exe`（25.14 MB，无黑框单文件 EXE，内置 Win10/11 原生应用清单与 PerMonitorV2 DPI 声明）
  - SHA-256：`1A6C12056A934EBB8F7F5C218D91E3245A652FBC42A5F1ADB8BECF149379C277`
- **全安卓通用安装包**：`AirRemote-android.apk`（4.85 MB，`com.airremote.client`，`versionName = 1.2.1`，`versionCode = 5`，Android 8.0+ / HarmonyOS 2–4 通用，正式签名，支持从 `v1.1.1` / `v1.2.0` 直接覆盖升级）
  - SHA-256：`AFEB86D6E5DDA53A5C43639D7EF695A4FB005E26E8DADB3DA70E78A71283BC29`
  - APK 签名证书 SHA-256：`6B:5F:99:41:1D:B5:88:EF:C7:32:6C:5D:DD:A0:82:7B:61:7B:A4:78:49:68:79:B5:7D:40:A7:97:A0:C2:BD:EA`
- **核心升级内容**：
  - 手机遥控页在底部鼠标键正上方新增单手拇指高频双大键 **`Tab ⇥`（短按 Tab / 长按 Shift+Tab）** 与 **`Enter ↵`（确认 / 执行）**，顶部辅助快捷条同步去重掉重复的「回车」，拖拽中防误触保护并与电脑端快捷按键总开关即时联动。
  - Windows 端白名单按键新增 `Tab`（`VK_TAB`）与 `Shift+Tab`（`VK_SHIFT + VK_TAB`），沿用 `SendInput` 注入校验与部分注入修饰键自动释放保护。
  - 延续 v1.2.0 完整功能：Windows 高 DPI 暗色「软件设置与更新」弹窗、开机自启、GitHub 在线更新检测、双端版本互通、实时延迟显示、草稿锁定提示、记忆提交模式与按需拉取电脑纯文本剪贴板。
- **使用、构建与升级说明**：见 [README.md](../README.md) 与 [UPGRADE-1.1.1.md](./UPGRADE-1.1.1.md)
- **自动化验证**：
  - Windows `pytest`：**40 / 40 通过**（含 `Tab` / `Shift+Tab` 正常注入与 `VK_SHIFT` 部分注入自动释放、协议分发与拦截单测）
  - Windows 单文件 EXE 打包 + PE `RT_MANIFEST` 资源段校验通过
  - Android JUnit：**14 / 14 通过**（含 `HotkeyAction.TAB` / `SHIFT_TAB` / `ENTER` 与 `TOP_BAR_ACTIONS` 去重单测）+ Release `apksigner` 正式签名校验通过
