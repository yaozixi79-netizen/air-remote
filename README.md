# AirRemote — 华为 P50 Pro 遥控 Windows 11 电脑

将现有华为 P50 Pro（HarmonyOS 4.2）变成 Windows 11 的局域网无线空鼠 + 触控板 + 语音校对发送器。

## 快速启动（阶段 1：Windows 接收端 + 手机网页极速体验版）

1. 在 PowerShell 中运行：
   ```powershell
   powershell -ExecutionPolicy Bypass -File "D:\air-remote\windows\start.ps1"
   ```
   （如果不想要系统托盘图标，可追加 `--no-tray`。）
2. 控制台会打印本机局域网 HTTPS 地址（优先显示真实 Wi-Fi/有线局域网地址，例如 `https://10.39.145.17:27184`）以及 **4 位一次性配对码**。
3. 确保华为 P50 Pro 与电脑在同一 Wi-Fi 下，用手机浏览器打开该地址：
   - 首次打开本地自签 HTTPS 页面时，点 **“高级 → 继续前往”**（浏览器需在 HTTPS 下才会开放陀螺仪传感器）。
   - 输入 4 位配对码即可连通并开始试手感。

## 常见排查
- **手机打不开页面**：通常是 Windows 防火墙拦截了专用网络入站，在管理员 PowerShell 中放行：
  ```powershell
  New-NetFirewallRule -DisplayName "AirRemote LAN" -Direction Inbound -Protocol TCP -LocalPort 27183,27184 -Action Allow -Profile Private
  New-NetFirewallRule -DisplayName "AirRemote Discovery" -Direction Inbound -Protocol UDP -LocalPort 27182 -Action Allow -Profile Private
  ```
- **高权限 IDE/终端无法输入**：Windows UIPI 禁止普通权限进程向管理员权限窗口注入输入；如目标 IDE 以管理员身份运行，请以同样权限启动 `start.ps1`。
- **空鼠方向反了或太灵敏**：点手机页右上角 **「调参」**，可实时调灵敏度、拖拽防抖降速、死区、反转 X/Y 轴及切换 Gamma 水平轴。

## 运行自动化测试
```powershell
cd D:\air-remote\windows
.\.venv\Scripts\python.exe -m pytest -v
```

