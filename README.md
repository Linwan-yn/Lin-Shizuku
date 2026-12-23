# Lin-Shizuku

> **本仓库已归档：项目更名为 [LinCore](https://github.com/Linwan-yn/LinCore)，1.1.9.2 起的开发与发布都在新仓库进行。**
>
> - 最新版本：[LinCore 1.1.9.2](https://github.com/Linwan-yn/LinCore/releases/tag/v1.1.9.2)（2026-12-23）
> - 本仓库保留 1.1.9.1 及更早版本的历史存档与源码，不再更新
> - **包名分叉提醒**：`v1.1.7 / v1.1.8 / v1.1.9.1` 是 `moe.shizuku.privileged.api`（本仓库），可互相覆盖升级；`v1.1.9`（试验版，不建议安装）与 `v1.1.9.2` 是 `lin.core`（LinCore 仓库），属于另一个应用，需单独安装；从 1.1.7 / 1.1.8 升级请直接装 `v1.1.9.1`

基于 Shizuku 13.5.4 与 Sui 深度定制的授权管理工具，在原版基础上新增大量实用功能，让手机更好用。

## 核心功能
- **三种启动方式**：无线调试（无需电脑）、连接电脑 ADB、Root 直启
- **开机自启**：开机广播后按 Root → 本地 TCP 回环 → 无线调试 mDNS 三通道恢复，重启后自动拉起服务
- **无线调试断 WiFi 不断服务**：切换 TCP 模式后，断开 WiFi 服务依然运行
- **刷新率锁定**：支持锁定设备刷新率（部分设备受驱动限制可能不生效）
- **应用授权管理**：一键管理应用的使用情况访问、悬浮窗等权限
- **电池优化白名单**：防止后台被系统杀死
- **进程守护**：双进程互守，崩溃自动恢复
- **内置浏览器与检查更新**：内置下载器，一键检测并安装新版本

## 与原版 Shizuku 的区别
原版只提供授权服务本身。Lin-Shizuku 在保留原版全部功能的基础上，加了无线调试自启、刷新率锁定、电池白名单、进程守护、内置浏览器、自动更新等系统级优化，开箱即用，不需要额外装其他工具。

## 下载与安装

| 版本 | 发布日期 | 更新说明 | 下载 |
| :--- | :---: | :--- | :---: |
| v1.1.9.2 | 2026-12-23 | 更新包下载改由前台服务承载 + 常驻进度通知；Shizuku UserService 构造链修正；模块卡片 banner；WebUI 改 https 虚拟域。详见 [LinCore 仓库](https://github.com/Linwan-yn/LinCore) | [下载](https://github.com/Linwan-yn/LinCore/releases/tag/v1.1.9.2) |
| v1.1.9.1 | 2026-12-19 | 回退 `applicationId` 至 `moe.shizuku.privileged.api`，保证 1.1.7 / 1.1.8 可直接覆盖升级；UI 重绘收口、ADB / Shell 脚本链路修复 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.9.1) |
| v1.1.9 · 试验 | 2026-12-19 | 更名 LinCore、`applicationId` 迁至 `lin.core`、迁移只做导出未做导入。方向未确认的试验版本，不建议安装，旧版请升 1.1.9.1 | [LinCore 仓库](https://github.com/Linwan-yn/LinCore/releases/tag/v1.1.9) |
| v1.1.8 | 2026-12-17 | 图标去重与现代色板规范；玻璃卡片精致化与布局宽度收口；动效收口；电量曲线平滑重绘并放开采样点数上限 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.8) |
| v1.1.7 | 2026-12-07 | 配对端点 host 兜底与复位：握手 IP 内存为空时回读 mDNS 快照；重新配对清理旧局域网 IP 残留 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.7) |
| v1.1.6 | 2026-12-01 | 配对链路重构收口（结果分类、共享 mDNS 发现、阶段状态同步）；保活自愈与 `:guard` 跨进程 Binder 同步；双开/分身按 uid 独立授权与残留清扫；终端快捷命令收藏、搜索与独立日志面板；电池双子 Tab 与电量曲线持久化；启动链路内嵌 native 优先并补诊断留痕；裁剪冗余 ABI。完整明细见 [CHANGELOG.md](CHANGELOG.md) | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.6) |
| v1.1.5 | 2026-11-19 | 命令支持后台运行/停止；新增后台任务管理区 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.5) |
| v1.1.4 | 2026-11-14 | 修复 Android 17 本地网络设备选择重复弹窗 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.4) |
| v1.1.3 | 2026-11-09 | 进一步完善功能与稳定性 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.3) |
| v1.1.2 | 2026-11-05 | 新增一个功能卡片 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.2) |
| v1.1.1 | 2026-10-21 | 模块推荐页新增功能；优化服务端 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.1) |
| v1.1.0 | 2026-10-16 | 修复 MT 管理器授权超时问题 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.1.0) |
| v1.0.9 | 2026-10-13 | 日志路径统一；无线调试流程重构；底栏与卡片布局优化；补充多 ROM 方案；修复配对/端口/通知/弹窗问题 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.9) |
| v1.0.8 | 2026-10-08 | 服务端优化，API 升级 1.0.2，自启与无线配对改进 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.8) |
| v1.0.7 | 2026-10-05 | 终端页长输出遮挡修复 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.7) |
| v1.0.6 | 2026-10-03 | WebUI 兼容性热修复 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.6) |
| v1.0.5 | 2026-10-01 | 完善模块体系、优化功能逻辑 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.5) |
| v1.0.4 | 2026-09-30 | UI 与内存优化、设置页整理 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.4) |
| v1.0.3 | 2026-09-29 | 优化 API、新增功能 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.3) |
| v1.0.2 | 2026-09-27 | UI 优化 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.2) |
| v1.0.1 | 2026-09-21 | UI、功能、性能优化 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.1) |
| v1.0.0 | 2026-09-19 | 首版发布 | [下载](https://github.com/Linwan-yn/Lin-Shizuku/releases/tag/v1.0.0) |

每个版本的 APK 文件在对应的 Release 页面内，点击版本链接即可进入下载。

### 安装说明
1. **注意包名分叉**：本仓库的 `v1.1.7 / v1.1.8 / v1.1.9.1` 同为 `moe.shizuku.privileged.api` 且签名一致，可直接覆盖升级；`v1.1.9 / v1.1.9.2` 起改用 `lin.core`，属于另一个应用，需单独安装
2. 打开应用，按引导开启**无线调试**并配对：开发者选项 → 无线调试 → 使用配对码配对设备，在通知栏或应用内输入 6 位配对码
3. 配对成功自动启动服务，首页显示「正在运行中」

## 源码与构建
- 本仓库源代码为 1.1.9.1 及更早版本的存档，克隆即可构建；构建步骤见 [BUILD.md](BUILD.md)
- 后续版本的源码见 [LinCore](https://github.com/Linwan-yn/LinCore)（`main` 分支，附 `release/` 归档 APK）
- 详细版本记录见 [CHANGELOG.md](CHANGELOG.md)
- **推荐安装最新版本**（v1.1.6）以获得最佳体验

### 说明
- 部分实验性功能仍在完善中；个别定制 ROM（如 MIUI / HyperOS）可能需要额外权限配置
- 仓库不附带签名私钥；第三方如需自行构建签名，请使用自己的 keystore

## 开源协议
[LICENSE](LICENSE)：MIT License（Copyright (c) 2026 Linwan-yn）
