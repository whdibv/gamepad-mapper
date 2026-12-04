# Changelog

本项目遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 格式。

## [Unreleased]

### Added

- **T0 工程骨架**：Gradle 多模块（`app` + `protocol`）、version catalog、wrapper 8.9、`.gitignore`、Apache-2.0 LICENSE、README。
- **T1 权限适配层**：
  - `PermissionAdapter` 统一接口（`injectKeyEvent` / `injectMotionEvent` / `registerKeyListener` / `execShell` / `release`）。
  - `ShizukuAdapter`：实机唯一授权路径，通过 Shizuku UserService 在 shell 进程内反射调用 `InputManager.injectInputEvent`；未绑定/未授权时 `isAvailable()` 返回 false 触发降级。
  - `RootAdapter`：模拟器调试桩，su 执行 `getevent` / `input`；su 探测带 1.5s 超时，避免授权弹窗无限阻塞。
  - `AccessibilityAdapter` + `GamepadAccessibilityService`：兜底档位，`dispatchGesture` + `performGlobalAction`。
  - `PermissionManager`：按 Shizuku > su > 无障碍 > 未授权 探测，后台线程执行，结果经 `StateFlow` 推送。
  - `EvKeyToAndroidKeyCode`：Linux EV_KEY → Android KeyCode 映射，覆盖 A/B/X/Y、十字键、LB/RB、LT/RT、摇杆下压、M 键、Home 键。
  - `InputInjectorService`：shell 进程内的注入实现，含 `getevent -lt` 事件流解析与 `input` 命令降级。
- **T4 协议层（部分）**：`protocol` 模块的消息编解码（magic/version/type/seq/payloadLen/CRC-8）、`KeyPayload` / `TouchPayload`，Android 与 PC 端共用。
- **T6 界面骨架**：Material 3 三入口（状态 / 映射方案 / 多端互射），状态页显示手柄信息、权限档位徽标与探测顺序。
- **T5 前台服务骨架**：`MappingForegroundService`（`specialUse` 类型）。
- **单元测试**：`app` 21 项（档位优先级、切换释放、getevent 解析、键位映射全覆盖）+ `protocol` 15 项（编解码往返、粘包拆分、CRC 校验、非法输入拒绝）。
- **测试报告**：`test-reports/t1/status_root_tier.png`（MuMu 实测档位显示）。

### Fixed

- `ShizukuProvider` 的 `android:multiprocess` 必须为 `false`，否则启动即抛 `IllegalStateException`。
- 档位探测改为异步：原实现在 `Application.onCreate` 同步探测，su 授权弹窗会卡死主线程，导致 Activity 恢复超时。
- 补齐 `SYN_REPORT` 等同步事件常量，修复 getevent 解析漏报。
- 补充 `android.permission.ACCESS_SUPERUSER` 声明，MuMu 的 su 实现要求显式声明才弹授权框。

[Unreleased]: https://github.com/whdibv/gamepad-mapper/commits/main
