# 华为 P50 Pro 遥控 Windows 11 电脑 — 最终实施方案

## 目标说明

将手头现有的 **华为 P50 Pro（HarmonyOS 4.2）** 改造成一台 **Windows 11 局域网无线空鼠 + 语音指令输入器**，无需额外购买硬件，解决离开键盘时的两类核心场景：
1. **单手控鼠与拖拽**：转动手腕控制电脑光标（空鼠），配合**屏幕触控板微调 + 滚轮翻页**，并支持**实体音量键与屏幕按钮**两种方式的点击与稳定拖拽。
2. **听写校对后精准发指令**：利用手机现有输入法（如小艺、微信输入法）在手机草稿框内语音听写并改字，电脑目标框保持不动；点“确认发送”后，通过剪贴板原子注入写入 Codex / IDE / 任意窗口并提交，绝不误发或重复提交。

---

## 本机环境现状（已实测）

经检查，当前 Windows 11 x64 开发机已具备以下条件：
- **已安装**：`Python 3.14.7`、`Node.js v24.19.0`、`Git`、`winget`、`.NET 7/8 Desktop Runtime`
- **未安装**：`JDK`、`Android SDK / ADB`、`.NET SDK`

因此本方案将 Windows 接收端选型为 **轻量 Python 方案（直接复用本机 Python 3.14，后期可打单文件 EXE）**，并采用**两阶段推进策略**，先用最低成本验证物理手感，再构建最终原生 Android APK。

---

## 需要确认的设计决策 (User Review Required)

> [!IMPORTANT]
> 本方案在吸收原方案优秀设计的基础上，做了以下 **5 项关键架构优化**，请在开工前确认是否同意：
> 1. **两阶段推进（先验证手感，再装 Android 工具链）**：
>    - **阶段 1**：先完成最终版 Windows 接收端 + 内置轻量手机网页版（本地自签 HTTPS 以启用手机浏览器陀螺仪），**无需安装 Android SDK 即可在 10 分钟内真机验证空鼠、触控板、滚轮和语音确认发送**。
>    - **阶段 2**：确认手感满意后，通过 `winget` 安装轻量 **JDK 17 + Android 命令行 SDK**（无需安装笨重的完整 Android Studio），编译安装 **Kotlin 原生 APK**，解锁**物理音量键点击/拖拽**与后台/常亮深度控制。
> 2. **文本注入改用「剪贴板原子粘贴」替代 `SendInput + Unicode`**：
>    - 收到确认发送后：`备份原剪贴板 → 写入 UTF-8 文本 → 模拟 Ctrl+V → 模拟提交键 → 延时还原剪贴板`。彻底解决 Codex / Electron / 终端下逐字注入中文丢字、Emoji 异常和多行换行误触发提交的问题。
> 3. **补充「触控板微调 + 滚轮翻页 + 拖拽降速防抖」**：
>    - 手机重约 195g，纯靠空鼠瞄准小按钮且无法滚屏会很累。遥控页将同屏集成 **体感空鼠 + 触控板微调 + 侧边滚轮条**，并在按住左键拖拽期间支持自动降低灵敏度（默认 `0.55x`）防手抖。
> 4. **首版简化配对与传输，砍掉过度工程**：
>    - 用 **局域网 UDP 自动发现 + 4 位一次性配对码**（及手填 IP 兜底）替代 `CameraX + ZXing` 扫码，零相机权限、代码量大幅减少。
>    - 原生 APK 首版采用局域网 `ws://` + 配对颁发的随机 256-bit Token 鉴权（开启 `TCP_NODELAY`），砍掉首版自签证书指纹 Pinning 的复杂联调（仅限可信局域网，v2 可按需补 TLS）。
> 5. **Windows 端优先采用 Python 3.14（可打包单文件 EXE）**：
>    - 直接调用 Win32 原生 API（`ctypes`），零 SDK 安装等待；若你坚持希望 Windows 端用 C# / .NET 8 WPF 实现，请在下方反馈切换。

---

## 待确认问题 (Open Questions)

> [!NOTE]
> 请在回复中确认以下 2 个偏好（如无异议，将按括号内推荐值执行）：
> 1. **Windows 端技术栈**：是否采用本机即用的 **Python 3.14（推荐，最终可打包为免安装 EXE）**，还是改用 **C# / .NET 8 WPF**（需先 `winget` 安装 `.NET 8 SDK`）？
> 2. **实施节奏**：是否先做 **阶段 1（Windows 接收端 + 手机网页版快速试手感）**，你真机满意后再继续推进 **阶段 2（原生 Kotlin APK 接管物理音量键）**，还是直接跳过阶段 1 一步到位安装 JDK/Android SDK 做原生 APK？

---

## 系统总体架构与交互流程

### 1. 系统模块与通信架构

```mermaid
flowchart LR
    subgraph Phone["华为 P50 Pro (HarmonyOS 4.2)"]
        Gyro["陀螺仪传感器 (零偏校准/滤波/拖拽降速)"]
        Touch["屏幕触控板 & 滚轮条 & 暂停回正"]
        Keys["左/右键状态机 (实体音量键 + 屏幕按钮)"]
        Draft["手机草稿框 (原生输入法听写/校对)"]
        Client["WebSocket 客户端 (TCP_NODELAY + 250ms 心跳)"]
        Gyro --> Client
        Touch --> Client
        Keys --> Client
        Draft --> Client
    end

    subgraph PC["Windows 11 接收端 (AirRemote Server)"]
        UDP["UDP 局域网发现 (27182)"]
        WS["WebSocket 服务端 (27183) & Token 鉴权"]
        Guard["心跳看门狗 (1s 超时自动松键) & 幂等去重"]
        WinMouse["Win32 SendInput (光标移动/点击/滚轮)"]
        WinText["前台窗口校验 + 剪贴板原子注入 + 提交"]
        Tray["系统托盘 UI (配对码/状态/暂停/解除配对)"]
        UDP -. 广播响应 IP/端口 .-> Phone
        Client <== "LAN WebSocket" ==> WS
        WS --> Guard
        Guard --> WinMouse
        Guard --> WinText
        Tray --- WS
    end
```

### 2. 语音听写到安全提交时序

```mermaid
sequenceDiagram
    participant U as 用户
    participant P as 手机 App
    participant W as Windows 接收端
    participant C as 目标窗口 (Codex/IDE)

    U->>P: 用空鼠/触控板点中电脑输入框，切到草稿页
    P->>P: 暂停体感、交还音量键给系统
    P->>W: draft_begin
    W->>C: 读取前台窗口 HWND、标题与焦点控件类型
    W-->>P: draft_target(hwnd, title, isPassword)
    Note over P: 顶部提示 "将发送至: Codex / VS Code"
    U->>P: 使用手机输入法语音听写，预览并手工修改错别字
    U->>P: 点击 "确认发送" (生成唯一 requestId)
    P->>W: text_submit(requestId, text, submitMode)
    W->>W: 校验 requestId 未重复 & 当前前台 HWND 未变化 & 非密码框
    alt 窗口一致且校验通过
        W->>W: 备份剪贴板 -> 写入文本 -> Ctrl+V -> 提交键 -> 还原剪贴板
        W-->>P: text_result(requestId, status="sent")
        P->>P: 清空草稿并返回遥控页
    else 窗口已切换或为密码框
        W-->>P: text_result(requestId, status="aborted_window_changed")
        P->>P: 保留草稿并弹窗提示，绝不写入错误窗口
    end
```

---

## 核心技术设计细节

### 1. 通信协议与安全边界
- **网络发现**：Windows 端监听 UDP `27182`；手机端发起局域网广播 `AIR_REMOTE_DISCOVER`，电脑返回 `{ name, ip, wsPort, httpsPort }`；若路由器开启 AP 隔离，支持手机端手动输入电脑 IP。
- **一次性配对与鉴权**：
  - Windows 托盘/状态窗显示 **4 位一次性配对码**（120 秒过期，配对成功即失效）。
  - 配对成功后电脑签发 256-bit `deviceToken` 并保存在 `%APPDATA%\AirRemote\paired.json`。首版同一时间仅允许一台已配对手机控制，支持一键“暂停控制”与“解除配对”（旧 Token 立即作废）。
- **序列与断线保护**：
  - 每条消息携带 `sessionId` 和单调递增 `seq`；相邻 `move` 消息可合并丢旧帧，但绝不跨越 `btn`（按下/松开）或 `text_submit` 乱序。
  - 手机每 `250ms` 发送 `ping`；电脑超过 `1000ms` 未收到有效消息，立即调用 Win32 API 强制松开已按下的鼠标键并断开旧会话（保证断网后 `1.5s` 内松键）。
  - 接收端严格采用指令白名单，**不提供任何任意系统命令执行接口**。

### 2. 空鼠算法与防抖设计
- **姿态映射**：
  - 读取 `Sensor.TYPE_GYROSCOPE`（`SENSOR_DELAY_GAME`）角速度与采样间隔 `dt`，结合 `TYPE_GRAVITY` 将角速度投影到重力坐标系（即使手机倾斜握持，左右转腕依然保持水平移动，不斜着飘）。
  - 启动静止 `0.5s` 自动估算静态零偏；加入角速度死区阈值过滤微小手抖；采用分段非线性增益曲线（慢转精准瞄准、快甩跨越屏幕）。
  - **小数位移累积**：保留未满 1 像素的浮点余数累加到下一帧，消除慢速移动“推不动”的顿挫感。
  - **拖拽降速**：当左键处于按住拖拽状态时，灵敏度自动乘以阻尼系数（默认 `0.55`，可在手机端滑动调节），大幅降低拖拽抖动。
  - **暂停回正**：点击或按住“暂停体感”时停止输出移动量，恢复时清空历史时间戳与余数，光标从原位平滑续接不跳动。

### 3. 单持有者按键与拖拽状态机
- 遥控页同时提供 **音量减/加**（原生 APK）和 **屏幕左/右键**。
- 状态机仅维护一个 `activeDragOwner ∈ { NONE, VOLUME_DOWN, SCREEN_LEFT }`：
  - 忽略物理按键长按触发的系统 `repeatCount > 0` 重复按下事件。
  - 仅在 `activeDragOwner == NONE` 时接受新的按下并发送 `btn(left, down)`；按住音量减期间误触屏幕左键再松手，不会中断拖拽。
  - 原持有键松开、切入草稿页、App 进入后台、锁屏或触摸被系统取消（`ACTION_CANCEL`）时，立刻发送 `btn(left, up)` 并清零状态。
- 遥控页强制开启 `FLAG_KEEP_SCREEN_ON` 防止息屏停传感器。

### 4. 手机草稿与安全提交边界
- **输入法组词保护**：点“确认发送”时强制调用 `clearComposingText()`/读取最终已确认文本；草稿为空时不发送；提交返回前锁定按钮防连点。
- **窗口核对与 UIPI 提示**：
  - 提交前再次校验 `GetForegroundWindow() == latchedHwnd`，并通过 Windows UI Automation 检查焦点控件是否为密码框（`IsPassword == true` 时拒绝提交）。
  - **权限提示**：Windows 端默认普通用户权限运行；若目标 IDE/终端是以“管理员身份”运行，因 Windows UIPI 隔离，普通权限程序无法向高权限窗口注入输入，托盘界面和文档会明确提示“保持同权限级别运行”。
- **剪贴板注入细节**：
  - 使用 Win32 `CF_UNICODETEXT` 写入完整多行 UTF-8 文本，模拟 `Ctrl+V`（注意先释放可能残留的修饰键），等待 `60ms` 后按选定模式（`Enter` / `Ctrl+Enter` / `仅粘贴不回车`）提交，再等待 `80ms` 恢复原剪贴板内容（若原剪贴板为文本/简单格式则自动还原）。
  - 断线未收到回执时，手机提示“发送结果未确认，请先查看电脑”，**禁止重连后自动补发**。

---

## 拟建项目目录与变更计划 (Proposed Changes)

所有代码新建于默认项目目录 `C:\Users\13034\.gemini\antigravity\scratch\air-remote`（执行阶段建议将其设为工作区）。

### 组件一：Windows 11 接收端 (`windows/`)

轻量 Python 3.14 实现，无重型运行时依赖，同时服务阶段 1 网页原型与阶段 2 原生 APK。

#### [NEW] `windows/pyproject.toml` & `windows/requirements.txt`
- 依赖极简：`aiohttp`（WebSocket + 阶段 1 静态页服务）、`pystray` + `Pillow`（系统托盘图标与状态菜单）、`cryptography`（仅阶段 1 生成本地临时 HTTPS 自签证书供手机浏览器开启陀螺仪）、`uiautomation` 或原生 `comtypes`（焦点密码框检测，可选降级）。

#### [NEW] `windows/air_remote/win_input.py`
- 基于 `ctypes` 封装 Win32 原生能力：
  - `move_mouse_relative(dx, dy)` / `mouse_button(button, down)` / `mouse_wheel(delta)`（使用 `SendInput`）
  - `get_foreground_target()`（获取 `HWND`、进程名、窗口标题、密码框检测）
  - `paste_and_submit(text, submit_mode)`（原剪贴板备份与还原 + `Ctrl+V` + 可选提交键）

#### [NEW] `windows/air_remote/protocol.py`
- 定义消息解析、会话序号校验、邻近 `move` 合并、`requestId` 幂等缓存、心跳看门狗（`1000ms` 超时自动释放所有按键）和配对 Token 持久化管理。

#### [NEW] `windows/air_remote/server.py`
- 启动 `aiohttp` WebSocket 服务（开启 `TCP_NODELAY`）、UDP `27182` 局域网广播应答器，以及阶段 1 的 HTTPS 网页原型服务。

#### [NEW] `windows/air_remote/tray.py` & `windows/main.py`
- 系统托盘与轻量状态窗口：显示当前局域网 IP、4 位一次性配对码、已连接手机名称，提供“生成新配对码 / 暂停控制 / 解除配对 / 退出”按钮。
- 提供 `windows/build_exe.ps1`（可选用 PyInstaller 打成单文件免安装 EXE）。

---

### 组件二：阶段 1 手机端极速手感验证页 (`web_prototype/`)

零 Android SDK 依赖，跑在 Windows 接收端内置的本地 HTTPS 服务上，供 P50 Pro 浏览器直接访问试手感。

#### [NEW] `web_prototype/index.html` & `web_prototype/app.js` & `web_prototype/style.css`
- 复用正式版同一套 WebSocket 协议，实现：
  - 配对码连接 + 陀螺仪（`DeviceMotionEvent.rotationRate`）空鼠映射 + 暂停回正。
  - 屏幕大号左键（点/长按拖拽）、右键、**单指触控板微调区 + 右侧滚轮条**。
  - 草稿页（调用手机原生输入法听写、显示电脑目标窗口名、切换提交模式、确认发送）。
  - *边界说明*：受浏览器安全限制，网页版无法拦截实体音量键，仅用于 10 分钟内快速验证 195g 手机单手空鼠/触控板/语音流手感。

---

### 组件三：阶段 2 原生 Android Kotlin 应用 (`android/`)

阶段 1 手感验收通过后启动。通过 `winget` 安装轻量 `Microsoft.OpenJDK.17` 与 Android Command-Line Tools（`platform-tools`, `platforms;android-34`, `build-tools;34.0.0`），无需完整 Android Studio。

#### [NEW] `android/app/build.gradle.kts` & `android/settings.gradle.kts`
- 固定 Gradle 与极简依赖：`OkHttp`（WebSocket 客户端）、`Kotlin Coroutines`、AndroidX Core/AppCompat/Material（不引入 CameraX/ZXing 相机库，APK 体积精简）。

#### [NEW] `android/app/src/main/java/com/airremote/sensor/GyroAirMouse.kt`
- `SensorManager` (`TYPE_GYROSCOPE` + `TYPE_GRAVITY`) 采集、静止零偏校准、重力投影水平校正、死区过滤、非线性和拖拽阻尼曲线、浮点余数累积、60Hz 限流合并。

#### [NEW] `android/app/src/main/java/com/airremote/input/DragStateMachine.kt`
- 单持有者拖拽状态机，统一协调 **音量减/加物理键**（过滤 `repeatCount > 0`）与 **屏幕左/右键**（追踪 `pointerId`），处理切页/后台/取消触摸强制释放。

#### [NEW] `android/app/src/main/java/com/airremote/net/RemoteClient.kt`
- UDP 广播局域网发现电脑、4 位配对码认证、本地保存 `deviceToken` 自动重连、250ms 心跳、`TCP_NODELAY`、断线丢回执不自动补发保护。

#### [NEW] `android/app/src/main/java/com/airremote/ui/RemoteActivity.kt` & `DraftFragment.kt`
- 遥控页：常亮防息屏、大触控板微调区、右侧滚轮条、左/右键、暂停体感回正键、灵敏度滑块。
- 草稿页：进入时自动暂停体感并交还音量键给系统，顶部显示电脑目标窗口名，原生 `EditText` 拦截输入法回车不提交，仅点“确认发送”提交。

---

## 验证与验收计划 (Verification Plan)

### 自动化测试 (`pytest` + JUnit)
1. **Windows 端单元测试**（命令：`cd C:\Users\13034\.gemini\antigravity\scratch\air-remote\windows; python -m pytest -v`）：
   - 协议顺序校验：验证相邻 `move` 合并不会跨越 `btn down/up` 或 `text_submit`。
   - 看门狗测试：模拟断线超过 `1.0s`，断言强制触发 `mouse_button("left", False)` 且拒绝旧会话后续消息。
   - 配对安全测试：验证过期配对码、重复使用配对码、错误 Token、解除配对后重连均被拒绝。
   - 提交防呆测试：验证重复 `requestId` 只提交一次；前台窗口 `HWND` 变更时中止粘贴；密码框中止粘贴；原剪贴板内容在提交后被正确还原。
2. **Android 端纯 Kotlin 单元测试**（阶段 2，命令：`cd android; .\gradlew.bat testDebugUnitTest`）：
   - 陀螺仪算法测试：输入静止样本验证零偏收敛与偏移趋零；验证暂停/恢复后余数清零不跳变；验证拖拽阻尼系数生效。
   - 拖拽状态机测试：模拟“先按音量减 → 误触屏幕左键并抬起 → 长按重复事件 → 松开音量减”，断言全程仅发出 1 次 `down` 和 1 次 `up`。

### 真机联调与手感验收（华为 P50 Pro + Windows 11）

| 验收项 | 操作步骤 | 通过标准 |
| :--- | :--- | :--- |
| **1. 局域网发现与配对** | 电脑启动接收端，手机连同一 Wi-Fi 打开工具 | 自动发现电脑名（或手填 IP），输入 4 位配对码连通；未配对设备无法控制 |
| **2. 体感漂移与瞄准** | 手机平放桌面 10 秒；随后常用握姿点选 10 个 40px 按钮 | 平放 10 秒光标偏移 ≤ 5px；连续点选命中 ≥ 8/10，配合触控板微调可轻松点中细小关闭键 |
| **3. 双方式拖拽与断线保护** | 分别用屏幕左键与音量减（阶段 2）各拖动窗口 5 次，中途手停 3 秒；拖动途中关闭手机 Wi-Fi / 切后台 | 手停 3 秒不松手可继续拖；断网或切后台后 **1.5 秒内** 电脑自动松开左键，不卡死鼠标 |
| **4. 滚轮翻页与暂停回正** | 在长代码页面上下滑动滚轮条；点击暂停体感回正手腕后恢复 | 页面顺畅滚动；恢复体感时光标从原位平滑移动不跳动 |
| **5. 语音听写与安全提交** | 点进 Codex 测试会话，手机小艺/微信输入法口述多行中英文并手工改一个错字，按键盘“完成”键，最后点“确认发送” | 按键盘“完成”不提交；点“确认发送”后 Codex 仅收到 1 条完整准确消息，换行与中文无乱码，电脑原剪贴板未丢失 |
| **6. 切窗口防误发与防重发** | 口述中途电脑切到记事本后手机点“确认发送”；模拟发送瞬间断网重连 | 记事本中不出现文字且手机保留草稿；断网丢回执时提示查看电脑，重连不自动补发 |
| **7. HarmonyOS 4.2 安装与常亮** | （阶段 2）直接安装签名 APK 到 P50 Pro 并连续使用 3 分钟 | 正常安装运行，遥控页不自动息屏，音量键无系统音量条干扰，草稿页音量键恢复正常 |
