# AirRemote 阶段 1 完成与验证记录

## 已完成交付内容

项目位于 `C:\Users\13034\.gemini\antigravity\scratch\air-remote`（建议后续将该目录设为工作区）：

### 1. Windows 11 接收端 (`windows/`)
- [win_input.py](file:///C:/Users/13034/.gemini/antigravity/scratch/air-remote/windows/air_remote/win_input.py)：纯 `ctypes` Win32 原生引擎，实现相对鼠标移动、左右中键、滚轮（`MOUSEEVENTF_WHEEL`）、前台窗口 `HWND`/进程名/密码框检测，以及**剪贴板原子注入**（原文本备份 → `CF_UNICODETEXT` 写入 → `Ctrl+V` → 再次核对前台窗口后触发 `Enter`/`Ctrl+Enter` → 延时还原剪贴板）。
- [protocol.py](file:///C:/Users/13034/.gemini/antigravity/scratch/air-remote/windows/air_remote/protocol.py)：一次性 4 位配对码（120s 过期、即用即废）、256-bit 配对 Token 持久化与解除配对、单调序号校验、邻近移动合并（不跨越按键）、`requestId` 幂等防重发、以及 `1.0s` 心跳断线自动松键看门狗。
- [server.py](file:///C:/Users/13034/.gemini/antigravity/scratch/air-remote/windows/air_remote/server.py) & [certs.py](file:///C:/Users/13034/.gemini/antigravity/scratch/air-remote/windows/air_remote/certs.py)：`aiohttp` WebSocket（开启 `TCP_NODELAY`）+ 本地自签 HTTPS 静态服务 + UDP `27182` 局域网广播应答 + 智能局域网 IP 优先级排序（自动将真实 Wi-Fi/局域网 IP 排在 TUN/WSL 虚拟网卡之前）。
- [tray.py](file:///C:/Users/13034/.gemini/antigravity/scratch/air-remote/windows/air_remote/tray.py) & [main.py](file:///C:/Users/13034/.gemini/antigravity/scratch/air-remote/windows/main.py) & [start.ps1](file:///C:/Users/13034/.gemini/antigravity/scratch/air-remote/windows/start.ps1)：系统托盘状态管理（查看连接地址与配对码、生成新配对码、暂停/恢复控制、解除配对）与一键启动脚本。

### 2. 阶段 1 手机端极速验证页 (`web_prototype/`)
- [index.html](file:///C:/Users/13034/.gemini/antigravity/scratch/air-remote/web_prototype/index.html)、[style.css](file:///C:/Users/13034/.gemini/antigravity/scratch/air-remote/web_prototype/style.css)、[app.js](file:///C:/Users/13034/.gemini/antigravity/scratch/air-remote/web_prototype/app.js)：
  - 适配单手握持的暗色界面，支持 Screen Wake Lock 常亮防息屏。
  - **体感空鼠**（静止零偏校准、死区过滤、非线性和拖拽自动降速防抖、暂停回正不跳动、方向反转与轴向切换、实时传感器读数）。
  - **触控板微调 + 右侧滚轮条 + 拖拽锁定**。
  - **语音草稿页**：实时显示电脑前台目标窗口名称、支持手机原生输入法听写改字、按键盘回车仅换行、点“确认发送”才提交、支持 `粘贴+回车 / 粘贴+Ctrl+Enter / 仅粘贴` 切换、断线丢回执绝不自动补发。

---

## 自动化验证结果

| 检查项 | 命令 / 覆盖范围 | 结果 |
| :--- | :--- | :--- |
| **Win32 结构与协议单测** | `pytest tests/test_protocol.py`（x64 `INPUT` 40 字节校验、事件合并保序、配对码过期/复用/解绑、看门狗超时松键、序号防重放、草稿切窗拦截/幂等防重发/密码框拒绝） | **6/6 通过** |
| **服务端集成与网络单测** | `pytest tests/test_server.py`（HTTPS 静态页、WS 配对与看门狗真机超时释放、Token 重连与提交、解绑吊销、UDP 发现应答、虚拟网卡 IP 排序） | **3/3 通过** |
| **前端语法与本机后端冒烟** | `node --check web_prototype/app.js` + `Win32InputBackend.get_foreground_target()` + `get_lan_ips()` | **全部通过**（已自动识别并将本机 `10.39.145.17` 优先于 `198.18.0.1` 等虚拟网卡） |

---

## 下一步：华为 P50 Pro 真机试手感

1. 在你电脑的终端运行启动脚本（**直接在本机运行，确保局域网手机可访问**）：
   ```powershell
   powershell -ExecutionPolicy Bypass -File "C:\Users\13034\.gemini\antigravity\scratch\air-remote\windows\start.ps1"
   ```
2. 用华为 P50 Pro（连同一 Wi-Fi）浏览器打开控制台打印的第一条 `https://<你的局域网IP>:27184` 地址，证书提示点“高级 → 继续前往”，输入 4 位配对码即可体验。
3. 重点体验 **手腕空鼠 + 触控板微调 + 滚轮 + 拖拽锁定 + 小艺/微信输入法听写确认发送**。试完把你的手感反馈告诉我，觉得满意我们就继续推进 **阶段 2（原生 Kotlin APK 接管物理音量键）**！
