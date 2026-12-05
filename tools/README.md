# tools/dev.ps1 — 一次调用跑完「构建 → 安装 → 启动 → 截图 → 日志」

内循环用模拟器（约 26 秒一轮），真机只在验收时用（Tailscale 中继下约 3 分钟一轮）。

## 常用

```powershell
# 模改完一轮（模拟器不在线会自动 headless 起，约 15 秒；跑完不关）
pwsh -NoProfile -File tools/dev.ps1

# 跳过编译，只重装（改的是资源/已验证过编译时用）
pwsh -NoProfile -File tools/dev.ps1 -NoBuild

# 功能验证：启动后交互，再截图 + 导出控件树
pwsh -NoProfile -File tools/dev.ps1 -Shell "input tap 540 1600; input keyevent 4" -Ui

# 指定截图名（默认 shots/dev-HHmmss.png）
pwsh -NoProfile -File tools/dev.ps1 -Shot close-btn

# 真机验收（自动点掉 vivo/iQOO「安全守护」弹窗）
pwsh -NoProfile -File tools/dev.ps1 -Target device

# 清数据重来（第一次启动引导流程）
pwsh -NoProfile -File tools/dev.ps1 -Clean -Settle 6

# 想看模拟器窗口（默认 headless）
pwsh -NoProfile -File tools/dev.ps1 -Window
```

## 其它脚本

| 脚本 | 用途 |
|---|---|
| `dev.ps1` | 一条命令跑完构建 → 安装 → 启动 → 截图 → logcat（模拟器优先，`-Target device` 切真机） |
| `install.ps1` / `install.cmd` | 只装包；自动点掉 vivo/iQOO 的「继续安装」「安全守护」弹窗 |
| `deploy.ps1` / `deploy.cmd` | 任意 Gradle 安卓项目：编译 → 装 → 拉起 |
| `log.ps1` / `shot.ps1` | 抓 logcat / 抓截图（带时间戳文件名） |
| `wifi-adb.ps1` | 无线调试：mDNS 自动发现并连接，首次用 `-Pair ip:端口 -Code 六位码` |
| `ui-tap.sh` | 按 resource-id 或文本点控件：`ui-tap.sh <serial> id:btnToc` / `text:夜间`（先 dump 再算中心点，适合脚本化验证） |
| `make-icon-v5.py` | 生成启动图标：裁掉白边、圆角外填黑、按 72/108 安全区摆放，出各密度 mipmap + 预览 |
| `state-report.py` | 读手机上的 `books/*.json`，汇总每本书的页码、书签、批注数量与体积 |
| `analyze_crop.py` / `verify_crop.py` | 裁边算法的离线分析/验证（读样张，输出检测框与留白） |
| `fix-bom.ps1` | 给 PowerShell 脚本补 UTF-8 BOM（没有 BOM 时中文会按 GBK 读，`继续安装` 这种字面量会匹配失败） |
| `release-urls.ps1` | 打印发版步骤和产物地址 |

## 参数

| 参数 | 默认 | 说明 |
|---|---|---|
| `-Target` | `auto` | `auto`=有模拟器就复用，否则起 AVD；`emulator`；`device`=真机 |
| `-Avd` | `PageFlow_API34` | 要起的 AVD 名 |
| `-NoBuild` | 关 | 跳过 `assembleDebug` |
| `-Serial` | 自动 | 显式指定设备，优先于 `-Target` |
| `-Settle` | `3` | 启动后等几秒再截图（PDF 首屏渲染需要时间） |
| `-Shell` | 空 | 启动后执行的 adb shell 命令，`;` 分隔 |
| `-Ui` | 关 | dump 控件树到 `shots/ui.xml`（按 resource-id/bounds 定位点击坐标） |
| `-Clean` | 关 | 安装前 `pm clear`，清应用数据 |
| `-Window` | 关 | 模拟器带窗口启动 |
| `-Log` | 关 | 结束后继续跟 logcat，直到 Ctrl+C |
| `-KeepSnapshot` | 关 | 保留 quickboot 快照写回（默认 `-no-snapshot-save`，保持基线干净） |

## 输出

```
OK serial=emulator-5554 build=6.2s install=2.6s start=2737ms shot=...\shots\cycle1.png (53KB) errors=0
```

- `build` / `install`：各阶段耗时
- `start`：`am start -W` 的 `TotalTime`（冷启动性能）
- `errors`：`logcat -d` 里 `FATAL EXCEPTION` / `AndroidRuntime` 的命中数，>0 时会把最后几行打出来
- 最后一行单独输出截图绝对路径，方便直接拿去读图

## 实测（2026-11-13，本机）

| 路径 | 构建 | 安装 | 启动 | 整轮 |
|---|---|---|---|---|
| 模拟器（x86_64, swiftshader） | 6.2s（增量） | 1.8–2.6s | 2.7s | **约 26s** |
| 真机（无线，Tailscale DERP 中继） | 0s | **124.6s** | 0.9s | **约 198s** |

真机慢的根因：手机经 Tailscale 香港中继（DERP），ADB push 只有 0.3MB/s，16MB 的 APK 光推送就要 56 秒。
`tailscale ping` 显示 `direct connection not established`；能建立直连的话这一项会掉到 10 秒级。

## 注意

- 模拟器和真机同时在线时，**任何 adb 命令都要显式 `-s`**，否则会打到随机设备。
- 真机同时存在局域网地址和 Tailscale 地址时，`-Target device` 会**优先选局域网**（`192.168.*` / `10.*` / `172.16-31.*`），因为 `100.64/10` 走 DERP 中继只有 0.3MB/s。手机连回同一 WiFi 后重新 `adb connect <局域网IP>:5555` 即可。
- 模拟器是 x86_64 + `abiFilters` 里已含 `x86_64`，没有 `jniLibs`，所以 ABI 不冲突。
- 渲染效果/性能/厂商弹窗这类问题，模拟器结论不可信，必须回真机。
