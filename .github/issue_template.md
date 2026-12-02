---
name: Bug 报告
about: 报告应用问题帮助我们改进
title: "[BUG] "
labels: bug
assignees: ''

---

## 问题描述

请清晰简洁地描述这是什么 bug。

## 复现步骤

复现这个 bug 的步骤：

1. 打开应用
2. 点击...
3. ...
4. 看到错误

## 预期行为

应该发生什么？

## 实际行为

实际上发生了什么？

## 环境信息

- **手机型号**: 例如 Xiaomi 13 Pro
- **Android 版本**: 例如 Android 14
- **应用版本**: 例如 v1.1.6
- **Shizuku/Sui 版本**: 例如 Shizuku 13.5.4
- **启动方式**: 
  - [ ] 无线调试
  - [ ] ADB
  - [ ] Root 直启

## 截图或日志

如果适用，请添加截图或应用日志帮助说明问题。

### 获取日志方法

优先在应用内导出：进入「模块 → 日志」查看诊断日志（`日志.log`）、模块/执行日志，附在 Issue 中。服务端启动日志位于 `/data/local/tmp/Lin-Shizuku/`，需 Root 才能读取。

如无 Root，再用 ADB 补充抓取 logcat：

```bash
adb logcat moe.shizuku.privileged.api > logcat.txt
```

## 其他信息

其他可能相关的信息。

---

## 问题排查清单

在提交之前，请确认：

- [ ] 我已经更新到最新版本 (v1.1.6)
- [ ] 我已检查是否有相关的现有 Issue
- [ ] 我已尝试重启应用
- [ ] 我已尝试重启手机
- [ ] 我已给予应用必要的权限
- [ ] Shizuku/Sui 服务正在正常运行

感谢反馈！
