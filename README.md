# AirRemote

> 用手边的安卓手机，零硬件成本打造一台 **Windows 10 / 11 局域网体感空鼠 + 触控板 + 语音指令输入器**。

[![Release](https://img.shields.io/github/v/release/yaozixi79-netizen/air-remote?color=3b82f6&label=Release)](https://github.com/yaozixi79-netizen/air-remote/releases/latest)
[![Windows CI](https://github.com/yaozixi79-netizen/air-remote/actions/workflows/build-windows.yml/badge.svg)](https://github.com/yaozixi79-netizen/air-remote/actions/workflows/build-windows.yml)
[![Android CI](https://github.com/yaozixi79-netizen/air-remote/actions/workflows/build-android.yml/badge.svg)](https://github.com/yaozixi79-netizen/air-remote/actions/workflows/build-android.yml)
[![Platform](https://img.shields.io/badge/Windows%2010%20%7C%2011-x64%20EXE-22c55e)](https://github.com/yaozixi79-netizen/air-remote/releases/latest)
[![Android](https://img.shields.io/badge/Android-8.0%2B%20%7C%20HarmonyOS%202--4-22c55e)](https://github.com/yaozixi79-netizen/air-remote/releases/latest)

离开键盘、靠在椅背或站立办公时，单手拿起安卓手机就能像空鼠一样转动手腕移动光标、按住实体音量键拖动窗口、滑动滚轮翻页，并用手机自带输入法语音听写、校对错字后一键精准发送给 Codex / VS Code / Cursor / 任意桌面应用。

---

## 核心特性

| 能力 | 设计亮点 |
| :--- | :--- |
| **重力补偿体感空鼠** | 基于 `TYPE_GYROSCOPE + TYPE_GRAVITY` 重力投影算法，平拿、斜拿、竖拿都能保持水平移动；支持静止零偏校准、死区过滤、暂停回正不跳动，以及**按住拖拽时自动降速防抖**。 |
| **实体音量键 + 触控板 + 滚轮** | 遥控页接管物理音量键（音量减 = 左键/按住拖拽，音量加 = 右键），同时配备屏幕触控板微调、双指/侧边条滚轮与一键「锁定拖拽」；无陀螺仪机型自动降级为触控板模式。 |
| **先听写校对、再安全提交** | 复用手机任意输入法（搜狗 / 讯飞 / 微信 / 小艺 / Gboard 等）在手机草稿框内语音输入与改字，电脑目标框保持原样；点击「确认发送」后通过 **剪贴板安全保护与原子粘贴（仅在空或纯文本时借用并准确还原；含图片/文件/富文本时先拒绝防覆盖；中途复制新内容不覆盖）** 写入电脑，完美支持中文、Emoji 和多行文本。 |
| **多重防误触与防卡死** | 断网、暂停、切后台失焦或切草稿页时自动释放包括右键在内的全部按键；双端目标唯一 ID + 会话锁定，切换窗口不粘贴、密码框禁发；`SendInput` 实际注入数量校验与修饰键释放；`requestId` 幂等去重、失败或超时绝不自动重发。 |
| **强制 WSS 加密配对与自愈重连** | 仅允许 **WSS (TLS)** 加密控制，禁用明文且不回落；Windows 每机持久化 TLS 身份（换 IP 不丢失）；首次配对（含手动 IP/PIN）须带外核对电脑与手机本地获取的证书指纹，再通过严格标准 TLS 校验绑定持久身份并完成交互确认；换 IP 后按 `hostId` 发现新地址并校验身份后自动秒连。 |
| **全平台轻量独立成品** | Windows 端为无黑框高 DPI 暗色桌面单文件 `.exe`（支持托盘驻留、开机自启、一键放行防火墙与**内置软件设置 & GitHub 在线更新检测**）；安卓端为全架构通用 `.apk`（无 HMS/GMS 依赖，零相机/定位/录音权限），双端互通版本号并内置在线检查更新。 |
| **PC ↔ 手机深度协同** | 遥控页配备底部拇指高频双键（**`Tab ⇥`** 短按 Tab / 长按 `Shift+Tab` + **`Enter ↵`** 确认执行）、顶部辅助快捷按键条（`Esc` / 退格 / 撤销 / 复制 / 粘贴 / 媒体音量）与实时延迟显示；语音草稿页支持记忆提交模式、电脑端实时展示草稿锁定窗口，并支持隐私可控的**按需拉取电脑纯文本剪贴板**（可在电脑设置随时开关）。 |

---

## 快速开始（直接下载成品，免配置环境）

前往 [**Releases 最新版本页**](https://github.com/yaozixi79-netizen/air-remote/releases/latest) 下载两个文件：

1. **Windows 电脑端（支持 Windows 10 / 11 64 位）**：下载 `AirRemote.exe` 并双击运行。
   - 关闭窗口会自动最小化到右下角系统托盘后台运行；右键托盘图标可随时暂停、解除配对或彻底退出。
   - 如手机搜不到电脑，点击软件内的 **「一键放行防火墙」** 即可放行端口（若 Windows 10 当前 Wi-Fi 为「公用网络」，软件会自动检测并提示切换或放行选项）。
2. **安卓手机端**：下载 `AirRemote-android.apk` 安装并打开（支持所有 Android 8.0+ 手机及兼容 APK 的鸿蒙 2–4 系统）。
3. **同一 Wi-Fi 加密配对（v1.1.1 / 协议 v3）**：
   - 打开手机 App 自动列出局域网内的电脑 → 点击电脑卡片（或手动填写 IP / 4 位配对码）；
   - 手机本地抓取电脑 TLS 证书后弹窗显示 **证书指纹** → 与电脑窗口显示的「本机加密证书指纹」核对一致后点击继续；
   - 核对手机与电脑上的 4 位数字 → 在电脑弹窗点击 **「允许并记住」** 即可开始加密控制；
   - 后续打开 App 自动严格校验持久 TLS 身份并秒连，路由器重启换 IP 也能自愈重连。

> **从 v1.1.0 升级到 v1.1.1 必读**（详见 [docs/UPGRADE-1.1.1.md](docs/UPGRADE-1.1.1.md)）：
> 1. **双端同时升级并重新配对**：v1.1.1 升级至协议 v3 且强制 WSS 加密传输，旧版明文连接与旧配对凭据均已失效，需同时升级 Windows 端与 Android 端并在核对证书指纹后重新配对。
> 2. **安卓正式签名变更**：v1.1.1 保留包名 `com.airremote.client`，但 Release 安装包改为正式签名（不再使用 debug 签名）。从旧版 debug 签名包升级时，安卓系统可能拒绝覆盖安装——请先**记录手机端设置中的灵敏度、死区、轴反转等偏好**，手动卸载旧版后再安装 v1.1.1 并重新配对。

---

## 操控速查

### 遥控页（保持常亮，接管音量键）
- **移动光标**：转动手腕（空鼠），或在中央触控区单指滑屏微调。
- **左键点击 / 拖拽**：
  - 短按/长按手机 **实体音量减**（按住转手腕即可拖动窗口/框选文字，松开即放下）；
  - 或按住底部 **「左键 / 按住拖拽」** / 点击 **「锁定拖拽」**；
  - 触控区单指轻点也可左键单击。
- **右键点击**：短按 **实体音量加**、底部 **「右键」**，或触控区双指轻点。
- **页面滚动**：滑动右侧 **「滚轮 ↕」** 滚动条，或在触控区双指上下滑动。
- **回正与校准**：手腕拧到极限时点 **「暂停 / 回正」** 调整姿势再恢复；感觉光标漂移时将手机放稳点 **「静止校准」**。

### 语音草稿页（自动暂停体感，交还音量键给系统）
1. 先用空鼠/触控板点中电脑上的目标输入框（如 Codex / VS Code / 浏览器）。
2. 点手机右上角 **「语音草稿」**，顶部会实时显示电脑当前锁定的目标窗口名称。
3. 使用手机任意输入法语音听写并手动修改错字（按输入法回车仅换行，绝不提前提交）。
4. 选择提交模式（`粘贴+回车` / `粘贴+Ctrl+Enter` / `仅粘贴`），点 **「确认发送」** 写入电脑。

### 设置与版本更新
- 点击 App 右上角 **「设置」**，可调节空鼠灵敏度、拖拽防抖降速、死区、触控板灵敏度、X/Y 轴反转，并可点击 **「检查版本更新」** 直接检测和下载 GitHub 最新 Release APK。

---

## 系统架构

```mermaid
flowchart LR
    subgraph Android["Android App (Kotlin · minSdk 26)"]
        S["陀螺仪 + 重力投影"] --> C["OkHttp WSS / 严格 TLS 绑定 (TCP_NODELAY)"]
        K["音量键 / 触控板 / 滚轮状态机"] --> C
        D["双端目标锁定草稿 & 确认发送"] --> C
        U["UDP 仅发现地址 & OTA 更新检查"]
    end

    subgraph Windows["Windows 10/11 Desktop (AirRemote.exe)"]
        UDP["UDP 发现应答 (27182)"]
        WS["aiohttp WSS-only (27183 · 持久主机 CA)"]
        G["心跳看门狗 (1s 全键释放) & 双端目标锁"]
        IN["Win32 SendInput 校验 + 剪贴板保护注入"]
        UI["高 DPI 暗色主界面 (含证书指纹) + 系统托盘"]
        WS --> G --> IN
        UI --- WS
    end

    U -. 局域网地址发现 / 换 IP 自愈 .-> UDP
    C <== "LAN WSS (TLS 1.2/1.3) + 250ms 心跳" ==> WS
```

---

## 目录结构

```text
air-remote/
├── windows/                    # Windows 10/11 (x64) 接收端 (Python 3.11+ / Win32 ctypes / Tkinter / pystray)
│   ├── air_remote/
│   │   ├── win_input.py        # Win32 SendInput 与剪贴板原子粘贴注入
│   │   ├── protocol.py         # 配对存储、持久 hostId、事件合并与心跳看门狗
│   │   ├── server.py           # WebSocket 服务端、交互式弹窗配对与 UDP 发现
│   │   ├── gui.py              # 高 DPI 暗色桌面主窗口与防火墙放行
│   │   └── tray.py             # 系统托盘图标与菜单
│   ├── tests/                  # pytest 单元与端到端集成测试
│   ├── main.py                 # 桌面端单实例入口
│   └── build_exe.ps1           # PyInstaller 单文件无黑框 EXE 打包脚本
├── android/                    # 全安卓原生客户端 (Kotlin / Gradle 8.7 / API 34)
│   ├── app/src/main/java/com/airremote/
│   │   ├── sensor/             # 重力投影空鼠与静止校准算法
│   │   ├── input/              # 音量键 + 屏幕左键单持有者拖拽状态机
│   │   ├── net/                # 局域网双广播发现、WebSocket 客户端与 GitHub 更新检查
│   │   └── ui/                 # 触控板、滚轮条与主界面交互
│   ├── app/src/test/           # JUnit 核心算法与协议单测
│   ├── setup_toolchain.ps1     # 便携版 JDK 17 + Gradle + Android SDK 自动准备脚本
│   └── build_apk.ps1           # 单测 + APK 打包脚本
├── .github/workflows/          # GitHub Actions 云端自动测试与构建工作流
└── docs/                       # 实施方案与验收记录
```

---

## 从源码构建（开发者）

### 1. Windows 端测试与打包 EXE
需要 Python 3.11+：
```powershell
cd windows
python -m venv .venv
.\.venv\Scripts\pip.exe install -r requirements.txt pyinstaller
.\.venv\Scripts\python.exe -m pytest -v
powershell -ExecutionPolicy Bypass -File .\build_exe.ps1
# 产物输出至 dist\AirRemote.exe
```

### 2. Android 端测试与打包 APK
可自动下载隔离的便携版 JDK 17 + Gradle 8.7 + Android SDK 34（不污染系统环境）：

- **仅运行单测或打 Debug 包**（无需正式签名环境变量）：
```powershell
powershell -ExecutionPolicy Bypass -File .\android\setup_toolchain.ps1
powershell -ExecutionPolicy Bypass -File .\android\build_apk.ps1 -BuildType Debug
```

- **打正式签名 Release 包**（`assembleRelease` 强制校验以下 4 个环境变量，缺失即构建失败，密钥不得写入仓库）：
```powershell
$env:AIRREMOTE_SIGNING_STORE_FILE     = "C:\path\to\airremote-release.jks"
$env:AIRREMOTE_SIGNING_STORE_PASSWORD = "<keystore-password>"
$env:AIRREMOTE_SIGNING_KEY_ALIAS      = "<key-alias>"
$env:AIRREMOTE_SIGNING_KEY_PASSWORD   = "<key-password>"
powershell -ExecutionPolicy Bypass -File .\android\build_apk.ps1
# 产物输出至 dist\AirRemote-android.apk
```

---

## 常见问题

- **手机搜不到电脑？**
  1. 确认手机和电脑连接在同一个局域网（非访客 Wi-Fi / 未开启 AP 隔离）；
  2. 在 `AirRemote.exe` 中点击 **「一键放行防火墙」**（放行 TCP `27183` 与 UDP `27182`）。**Windows 10 用户特别注意**：Win10 新连 Wi-Fi 默认归类为「公用网络（Public）」，软件检测到后会提示你选择“切换为专用网络”或“对可信 Wi-Fi 同时放行公用网络”；
  3. 若路由器强制屏蔽广播，可在手机底部的「手动连接」中填入电脑窗口显示的局域网 IP。
- **Windows 10 运行说明**
  - 仅支持 **64 位（x64）Windows 10 / 11**（推荐 Win10 1809 及以上，兼容 1607+）。
  - 首次运行未签名单文件 EXE 时若弹出 Microsoft Defender SmartScreen 拦截，点「更多信息 → 仍要运行」即可。
  - Win10 1809（如 LTSC 2019）及更早版本系统不支持 DWM 深色标题栏，标题栏会自动回退为系统默认样式，主界面深色内容与所有功能不受影响。
  - 借用剪贴板粘贴草稿时已附加微软官方排除标记，不会污染 Win10/11 的 `Win+V` 剪贴板历史或云剪贴板。
- **目标 IDE/终端无法移动光标或粘贴文字？**
  - 这是 Windows UIPI 安全限制：普通权限程序不能向“以管理员身份运行”的窗口注入输入。如果目标软件是以管理员权限运行的，请右键 `AirRemote.exe` 选择「以管理员身份运行」。
- **空鼠方向反了或太灵敏？**
  - 点手机 App 右上角 **「设置」**，可实时调整灵敏度、拖拽降速、死区以及反转 X/Y 轴。
