# Changelog

本项目遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 格式。

## [Unreleased]

### Added

- **T2 捕获→映射→注入链路**：
  - `protocol` 新增 `KeyBinding` / `MappingProfile` / `ProfileBundle`（kotlinx.serialization），坐标为归一化比例，手机与 PC 共用同一份 JSON 格式。
  - `MappingEngine` 侧 `InjectionExecutor`：把一条绑定编排成 MotionEvent 序列，支持 TAP（按下保持后抬起）、HOLD（抬键才释放）、SWIPE（分 10 步插值）。
  - `ProfileStore`：方案持久化，写临时文件再原子重命名，解析失败回落空方案并备份坏文件。
  - `MappingSession`：串起捕获与注入，事件经独立调度线程处理，界面经 StateFlow 观察。
  - **Root 快速注入通道**：`RootInjectorMain` 由 `app_process` 以 root 拉起常驻 JVM，进程内反射 `injectInputEvent`；替代逐事件 fork `input` 命令（后者实测 33ms/次，直接超门禁）。
  - **坐标回显测试板** `EchoPadActivity`：全屏接收注入事件，显示落点十字准星、事件日志、注入/落地延迟分位数，含无手柄时的模拟触发按钮。
  - `LatencyRecorder`：注入延迟与端到端落地延迟两段统计，最近秩法算 p50/p95/max，环形容量上限 500。
  - 映射方案界面：新建/删除/设为生效、按 keyCode 增删绑定，坐标输入带范围校验。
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

- **面键映射错位**：原先 `BTN_EAST`(0x131) 被映射成 `KEYCODE_BUTTON_A`，但标准布局里 A 是 `BTN_SOUTH`(0x130)、EAST 是 B、WEST 是 X、NORTH 是 Y。原映射会让真机全键位测试整体错位，已按标准修正并补 `BTN_SOUTH` 常量。
- 未映射的 evdev code 现在也会打日志（门禁①「无漏报」需要靠日志发现漏报）。
- 常驻注入通道握手：`readByte()` 有符号，`0xAA` 读出 -86，改为 `and 0xFF` 比较。
- 常驻通道连接方向：App 连常驻进程恒为 `ECONNREFUSED`，改为 App 监听、进程反向连入。
- 注入调度移出主线程：降级路径 fork `su -c input` 会阻塞数十至数百毫秒，在 UI 线程触发 ANR。
- 回显测试板的 `pointerInteropFilter` 曾吞掉子按钮点击，改为捕获层在底、覆盖层在上的分层结构。
- 十字准星用 `padding` 拼坐标不生效，改用 `Modifier.offset`。
- 分位数算法改为标准最近秩法（原实现在 n=100、p=0.5 时取到第 51 个样本）。
- `ShizukuProvider` 的 `android:multiprocess` 必须为 `false`，否则启动即抛 `IllegalStateException`。
- 档位探测改为异步：原实现在 `Application.onCreate` 同步探测，su 授权弹窗会卡死主线程，导致 Activity 恢复超时。
- 补齐 `SYN_REPORT` 等同步事件常量，修复 getevent 解析漏报。
- 补充 `android.permission.ACCESS_SUPERUSER` 声明，MuMu 的 su 实现要求显式声明才弹授权框。

[Unreleased]: https://github.com/whdibv/gamepad-mapper/commits/main
