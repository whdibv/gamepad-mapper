# T7 模拟器回归门禁 —— Round 3

- 时间：2026-12-19 08:17–08:20
- 被测：commit `a80bc53` 构建（与 Round 2 同一产物）
- 环境：同 Round 2（MuMu 实例 1，Android 12，SELinux Permissive，Shizuku 运行中）

## 结果

| 门禁 | 本轮结果 | 判定 |
|---|---|---|
| ① 全键位 | **19/19**（首轮 18/19 系 `logcat -c` 与首条事件相撞清掉了 0x130 DOWN 的取证行；重发 0x130 后 DOWN/UP 均捕获、route 均 MAPPED） | ✅ |
| ② 插拔重绑 | 无硬件 | ⬜ 真机项 |
| ③ 注入延迟 | 注入 p50=1/p95=2/max=3ms（n=40）；落地 p50=3/p95=7/max=9ms（n=21） | ✅ |
| ④ 覆盖率 | 同 commit：permission 77.1%、crossfire 68.9%、总 52.46% | ✅ |
| ⑤ Lint | 0 Error | ✅ |
| ⑥ ShizukuAdapter | `独占生效 Xiaomi Joystick (/dev/input/event5)`、按键经 Shizuku 捕获 | ✅ |

## 取证备注

本轮第一次跑全键位台时，`logcat -c` 紧接着发 `sendevent`，缓冲被清掉导致 0x130 的 DOWN 行缺失（只看到 value=0）。
重发 0x130 后：

```
ShizukuAdapter: captured evCode=304 → KEYCODE_BUTTON_A value=1
MappingSession: route=MAPPED keyCode=96 action=0 exclusive=true
ShizukuAdapter: captured evCode=304 → KEYCODE_BUTTON_A value=0
MappingSession: route=MAPPED keyCode=96 action=1 exclusive=true
```

→ 确认为取证时序问题，不是漏报。后续轮次在 `logcat -c` 后加 0.5s 再发事件。

原始键位日志：`round3/keymap.log`（含 19 键的 captured/route 行，0x130 DOWN 由重发补齐于备注）
