# T7 模拟器回归门禁 —— Round 2

- 时间：2026-12-19 08:13–08:17
- 被测：commit `a80bc53` 构建（含 T7 Shizuku 授权链路、覆盖率测试、日志导出、手柄自动识别）
- 环境：MuMu 实例 1，Android 12（SDK 32），SELinux Permissive，`shizuku_server` root 运行，720×1280
- 通道：`MuMuManager.exe sh` + 共享文件夹

## 结果

| 门禁 | 本轮结果 | 判定 |
|---|---|---|
| ① 全键位 | **19/19** 捕获→`route=MAPPED`（经 Shizuku 档位） | ✅（Home 仍只能真机） |
| ② 插拔重绑 | 无硬件 | ⬜ 真机项 |
| ③ 注入延迟 | 注入 p50=1/p95=1/max=2ms（n=31）；落地 p50=2/p95=4/max=4ms（n=12） | ✅ |
| ④ 覆盖率 | permission 77.1%（1303/1691）、crossfire 68.9%、总 52.46%（见 GATE4-COVERAGE.md） | ✅ |
| ⑤ Lint | 0 Error / 14 Warning / 3 Information | ✅ |
| ⑥ ShizukuAdapter | `tier=SHIZUKU`（READY，UserService connected）、`grabDevice 成功`、按键经 Shizuku 捕获注入 | ✅ |

## 关键日志

```
ShizukuAdapter: UserService connected: ...InputInjectorService
PermissionManager: tier=SHIZUKU (shizuku=READY su=true a11y=false)
MappingSession: 监听已启动，档位=SHIZUKU needGrab=true
InputInjector: grabDevice 成功 path=/dev/input/event5 shape=ioctlInetAddress(...)+ioctlInt(...)
GrabController: 独占生效 Xiaomi Joystick (/dev/input/event5)
```

- 状态页「手柄」卡片：`已连接 · ● Xiaomi Joystick · evdev 手柄 · /dev/input/event5`
- 状态页「当前方案：ALLKEYS（19 条绑定）」
- EchoPad 落点 108.0, 144.0（= 绑定 0.15,0.15 → 屏幕 108,192 减状态栏 48）

原始键位日志：`round2/keymap.log`（19 键 × down/up 全部 `captured` + `route=MAPPED`）
