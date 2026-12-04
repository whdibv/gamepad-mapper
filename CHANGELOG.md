# Changelog

本项目遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 格式。

## [Unreleased]

### Added

- **T3 按键冲突拦截与重定向**：
  - `InterceptPolicy`（`protocol`，随方案落盘，PC 端共用）：`InterceptMode{NONE,MAPPED,MAPPED_AND_EXTRA,ALL}` + `interceptHome` + `passThrough` + `extraKeys`。默认 `MAPPED` + `interceptHome=true`，用户零配置即不会双触发。
  - **`EVIOCGRAB` 设备独占**：`EvdevIoctl` 反射 `libcore.io` 做 ioctl（Android 12 已无 3 参 `ioctl`，改用 `ioctlInetAddress` + `ioctlInt`），并用"第二个 fd 再抢应得 EBUSY"自验证，防静默失效。
  - root 常驻进程新增 `OP_GRAB`/`OP_UNGRAB`/`OP_STATE` 与**第二条事件 socket**，独占后由 helper 自己成为 reader 并按定长帧推送；三重安全阀（App 死亡、5s 无心跳、进程退出）确保不会把手柄锁死。
  - `InterceptRouter`（唯一决策点，纯函数）：`MAPPED` / `PASS_THROUGH` / `SWALLOWED` / `IGNORED` 四态，六行真值表逐行单测。
  - `EvdevDeviceScanner`：解析 `/proc/bus/input/devices` 定位手柄，KEY 位图按高位字在前。
  - `GrabController`：独占启停闸门 + `InterceptState{IDLE,ACQUIRING,ACTIVE,UNSUPPORTED,FAILED}` + 原因文案，全程后台线程。
  - `PassThroughEvent`：回注事件统一重建为 `deviceId=-1` + `SOURCE_GAMEPAD`。
  - **三道护栏**：回环抑制（同键同动作 30ms）、速率兜底（单键 20/s、全局 100/s）、卡键看门狗（孤儿 DOWN 且已松手、2s 补 UP）。次数均显示在状态页。
  - 界面：状态页「按键拦截」三态卡片（独占中 / 未拦截+原因 / 本方案无需独占），方案页可编辑拦截策略。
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

- **Home 键码写错（0x172 → 0xAC）**：`KEY_HOMEPAGE = 172 = 0xAC`，原先两处都写成 `0x172`(=370，不存在的键码)。因为解析表与映射表用的是同一个错值，文本路径自洽能跑；但独占通道读的是数值 evCode，`map(172)` 返回 null 会 100% 漏报 Home。
- **回注事件 `deviceId` 必须是 -1**：默认构造器给 `deviceId=0`，不对应任何已注册设备，`PhoneWindowManager` 静默丢弃 → "未拦截键回注"整体无效且日志全绿。改用 `KeyCharacterMap.VIRTUAL_KEYBOARD`。
- **回注无限自激**：注入事件被 ROM/模拟器反射回被独占的 evdev → 读回 → 再注入，实测 41s 内 25,781 条。加回环抑制 + 速率兜底后降到 4 条且不再增长。
- **`MainActivity.onResume` 拆掉正在生效的独占**：原调 `detectAsync()` → `releaseCurrent()` 会释放适配器连带 ungrab。改 `refreshAsync()`（档位仍可用就不重建）。
- **无障碍无条件吞键**：`onKeyEvent` 原先挂上回调就 `return true`，把所有键吃掉。改为由 `InterceptRouter` 决定，仅 `MAPPED`/`SWALLOWED` 才消费。
- **`abiFilters` 含非法 ABI 名**：`armeabi-v7a` 等乱码值会让 arm64 真机构建失败，改为 `["x86_64", "arm64-v8a"]`。
- 计数口径不一致：`eventCount`/`passedThroughCount` 跨会话累积而护栏计数按会话重置，UI 上两个数字对不上。统一在 `start()` 归零。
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
