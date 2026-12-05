# PageHop — 项目约定

## 开发循环：模拟器优先，真机收尾

**不要改一次就装真机**（无线经 Tailscale 中继，装一次约 2 分钟）。一律用：

```powershell
# 内循环：构建 → 装模拟器 → 启动 → 截图 → 抓 logcat，一条命令约 26 秒
pwsh -NoProfile -File tools/dev.ps1

# 只改了资源/已确认能编译
pwsh -NoProfile -File tools/dev.ps1 -NoBuild

# 功能验证：启动后点击/按键，再截图 + 导出控件树
pwsh -NoProfile -File tools/dev.ps1 -Shell "input tap 540 1600" -Ui

# 真机验收（自动点掉 vivo/iQOO「安全守护」弹窗）
pwsh -NoProfile -File tools/dev.ps1 -Target device
```

- AVD `PageFlow_API34` 不在线会自动 headless 起（约 15 秒），**跑完不要关**，下次直接复用。
- 模拟器与真机同时在线时，**任何 adb 命令都必须显式 `-s`**，否则会打到随机设备。
- 优先局域网地址（`192.168.*`），`100.64/10` 是 Tailscale 中继，只有 0.3MB/s。

## 验证边界

- **样式、布局、交互逻辑**：模拟器收口即可。
- **PDF 渲染效果、字体、DPI、性能、厂商行为**：必须回真机确认（模拟器用 swiftshader 软渲染，颜色/抗锯齿会和真机不同）。
- 模拟器默认是无文档占位页；要复现具体文档先 `-Clean` 再打开或推 PDF 进设备。

## 提交前

- `versionCode` / `versionName` 在 `app/build.gradle.kts` 顶部，改完记得同步。
- 截图放 `shots/`，不要提交进版本库（除非是文档用的）。
- **改完功能顺手同步文档**：功能清单看 `README.md`（有一张总表 + 更新日志），"为什么这么做"/踩过的坑看 `DESIGN.md`。新加的手势、设置项、持久化字段都应该在这两处有名字。
- 更新 `PageHop-latest.apk`：`cp app/build/outputs/apk/debug/app-debug.apk PageHop-latest.apk`。
