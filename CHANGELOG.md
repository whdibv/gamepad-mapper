# Changelog

本项目遵循 [Keep a Changelog](https://keepachangelog.com/zh-CN/1.1.0/) 格式。

## [Unreleased]

### Added

- **首次启动权限引导**：`AppSettings` 新增 `permissionOnboardingDone`（默认 false，旧配置缺字段回落 false），
  `MainActivity` 首次进入弹 Material3 `AlertDialog`「初次使用需要几个权限」，逐项解释用途：
  通知（Android 13+ `POST_NOTIFICATIONS`，`ActivityResultContracts.RequestPermission` 运行时弹窗）、
  悬浮窗（`ACTION_MANAGE_OVERLAY_PERMISSION` 带包名 URI，返回时 `Settings.canDrawOverlays` 复查）、
  Shizuku（纯提示，走状态页已有申请入口）。「稍后再说 / 完成 / 全部开启」都把完成标记写回 settings.json
  （只弹一次）；「全部开启」依次请求通知并最多跳一次悬浮窗设置，不循环弹系统页面。
  纯逻辑抽到 `ui/PermissionOnboarding.kt`（`shouldShowPermissionOnboarding` / `permissionItemsForSdk` /
  `shouldRequestNotificationFirst` / `shouldJumpToOverlaySettings` / `hasPendingPermissionGrants`），
  对话框在 `ui/PermissionOnboardingDialog.kt`；新增 `PermissionOnboardingTest`（7 项）与
  `SettingsStoreTest` 3 项（默认 false / 跨实例读回 / 旧 JSON 回落）。
- **通知权限补开入口**：首次引导只弹一次，用户拒绝通知后状态页「映射服务」卡片内显示
  「通知未开启：不会显示常驻通知，也无法从通知栏停止监听」+「去开启」按钮
  （跳 `ACTION_APP_NOTIFICATION_SETTINGS` 带 `EXTRA_APP_PACKAGE`）；仅 Android 13+ 且未授权时显示，
  `ON_RESUME` 复查权限状态（`shouldShowNotificationPermissionHint`，补单测）。
- **T6 映射方案编辑收尾（Material3 三入口 + 方案持久化闭环）**：
  - 方案**重命名**：去首尾空白后非空校验（空名报错不许保存）；重名允许但给提示（按 id 区分）。
  - **绑定直接编辑**：点已有绑定带出当前 keyCode / 动作 / 起点 / SWIPE 终点 / 时长；改键位先移除旧键再 `upsert`（同键只留一条，改成被占用键覆盖旧绑定并提示）。
  - **SWIPE 终点 (x2, y2)** 选「滑动」时显示并校验 0..1（默认终点 0.80/0.50，避免滑动退化成原地）；`holdMs` / `durationMs` 可见可改（0..60000 / 1..60000 整数校验）。
  - **删除方案二次确认**（AlertDialog，显示将一并删除的绑定条数）。
  - **新建方案 id 防撞**：`profile-<ts>` 同毫秒冲突时追加 `-2`、`-3`…。
  - 纯逻辑抽到 `mapping/ProfileEdit.kt`（`normalizeProfileName` / `newProfileId` / `BindingDraft.validate` / `MappingProfile.putBinding` / `BindingDraft.withAction`），新增 `ProfileEditTest`（23 项）与 `ProfilePersistenceTest`（3 项：改名 + SWIPE 绑定跨实例读回、activeId 持久化、共享 store 会话即时生效）。
- **T4 第二步：局域网发现 + 配对码 + 测试包**：
  - `Discovery.kt`（`protocol`）：UDP 19529 广播发现。`MsgType.DISCOVER` / `ANNOUNCE`；
    **必须开 `SO_BROADCAST`**；广播地址优先取网卡 `InterfaceAddress.getBroadcast()`（子网定向广播），
    拿不到才回落 `255.255.255.255`；收包超时、socket 必关、按 `IP + 设备名` 去重；版本不匹配应答忽略。
    `DiscoveryResponder` 常驻运行（不只在互射页），发现后点结果行即填入地址，手动输入保留。
  - **配对码**（唯一鉴权）：接收端 `SecureRandom` 生成 6 位数字并在 UI 大字显示，可「换一个」；
    `HELLO` payload 追加 `codeLen + code` 字段；错误/空码直接 `FAILED` 并显示原因，不静默放行；
    旧格式无该字段按空串处理并拒绝。
  - `MsgType.TEST` 与「发送测试包」按钮：5 条带序号的时间戳包，对端**只计数不注入**；
    计数拆成「按键」与「测试包」两行，UI 显示最近测试序号。
  - 配置外部注入：`crossfire.json` 明文落盘，**每次连接前重读**（flush 待写 → load），
    改完文件点连接即生效、不用重启；接收端首次生成配对码立刻落盘，避免 UI 与连接时用的码不一致。
- **T4 多端互射（TCP/UDP 传输层 + 断线重连）**：
  - `protocol` 新增 `transport/` 包（纯 JVM，PC 端可直接复用）：
    - `FrameReader`：TCP 流的**增量分帧**。缓冲区跨调用保留，逐字节读（最坏半包）与一次读多条（粘包）行为一致；
      magic 不匹配时逐字节滑动重同步（吃掉垃圾前缀）；payload 超过 4KB 上限**在读之前**就判协议错误（防 OOM）。
    - `FrameChannel` / `TcpFrameChannel` / `UdpFrameChannel`：把两种传输的差异收敛在一层。
      UDP 一包一帧、坏包只丢一包、从收到的包学习对端真实地址（容忍 NAT 与端口不对称）。
    - `HelloPayload` + `Handshake`：握手带 `version / deviceName / role`；版本不匹配与角色相同**明确失败**，不静默降级。
    - `CrossfireLink`：状态机 `IDLE → CONNECTING → HANDSHAKING → CONNECTED → RECONNECTING → FAILED/CLOSED`，
      对外暴露 `StateFlow<ConnectionState>` 与 `StateFlow<LinkStats>`；单工作线程 + `soTimeout` 轮询，心跳与超时判定在同一线程完成。
    - `Backoff` / `HeartbeatPolicy`：退避与超时判定的**纯函数**，可逐毫秒断言；`Clock` / `Sleeper` 可注入，单测不真等。
  - `CrossfireConfig`（`@Serializable`）+ `CrossfireConfigStore`：角色/传输/地址/端口/监听开关全部持久化到 `crossfire.json`。
  - `CrossfireSession`（app 侧）：转发与注入各走独立单线程，socket 写与 `su` 注入都不会阻塞按键链路；
    接收事件经 `PassThroughEvent.build` 注入（`deviceId=-1` + `SOURCE_GAMEPAD`），**复用既有回注通道**。
  - `MappingSession.setCrossfireSink`：`SENDER` 时把**被映射**的按键同时转发出去；为空时链路与 T3 完全一致，零副作用。
  - 界面 `CrossfireScreen` 从占位改为可操作：角色/传输/地址/端口/监听开关、连接/断开、保存配置，
    实时显示状态机当前态、已发送/已接收条数、重连次数、最近错误、对端设备名；文案抽到 `CrossfireText` 纯函数并有单测。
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
- **T4 协议编解码**：`protocol` 模块的消息编解码（magic/version/type/seq/payloadLen/CRC-8）、`KeyPayload` / `TouchPayload`，Android 与 PC 端共用（传输层见上方 T4 条目）。
- **T6 界面骨架**：Material 3 三入口（状态 / 映射方案 / 多端互射），状态页显示手柄信息、权限档位徽标与探测顺序。
- **T5 前台服务保活 + 息屏暂停 + 状态悬浮窗**：
  - `MappingForegroundService` 重写为 `LifecycleService`：随 `session.start()/stop()` 启停，通知文案反映真实状态（`监听中 · 方案名` / `已暂停（息屏）` / 附加 `互射:已连接`），通知带「停止」按钮。
  - **被杀恢复**：`START_STICKY` 重启（`intent == null`）后等待档位探测结果再恢复监听（上限 15s），修复"杀一次进程就永久丢监听"的探测竞态；探测期间用户点停止会被正确取消。
  - **息屏暂停（方案级可配置）**：`MappingProfile.pauseOnScreenOff`（默认 true，旧 JSON 兼容）。SCREEN_OFF 暂停、SCREEN_ON 恢复；**暂停只停注入不停捕获**（`pausedSkippedCount` 计数），亮屏即时恢复且暂停期间日志可诊断。已确认语义：本机息屏暂停**不影响互射转发**，对端照常注入（双机当键位扩展、轮流接手的场景）。
  - **状态悬浮角标 + 防烧屏**：`TYPE_APPLICATION_OVERLAY` + `FLAG_NOT_TOUCHABLE`（纯展示、点击穿透，实测下层能收到事件）；`burnInOffset` 60 秒圆轨迹游走（位移 ≤ 8dp 半径），避免角标长时间钉在同一像素烧屏；`SYSTEM_ALERT_WINDOW` 未授权时静默不显示，设置页有授权引导；退出时移除。
  - `settings.json`（照 `CrossfireConfigStore` 模式）存悬浮窗开关与角标方位。
- **T5 前台服务骨架**：`MappingForegroundService`（`specialUse` 类型）。
- **单元测试**：`app` 228 项 + `protocol` 137 项。T4 第一步新增 `protocol` 86 项（分帧半包/粘包/垃圾前缀/超长 payload、
  握手版本拒绝、心跳超时、真实 socket 100 条往返、断开后 3 秒内重连、UDP 坏包与重复包）与 `app` 23 项（互射文案诚实性、
  接收事件→注入转换、配置持久化与损坏回落）；第二步再新增 `protocol` 29 项（发现编解码/广播地址/去重/真实 UDP 应答、
  配对码正确/错误/空码/旧格式、测试包不进注入路径）与 `app` 5 项（测试包与按键分列、配对码生成）；
  D-T4-UDP-1 修复另加 `protocol` 5 项与 QA 的 2 项双链路回归。
- **测试报告**：`test-reports/t1/status_root_tier.png`（MuMu 实测档位显示）、`test-reports/t4/REPORT.md`（互射设备侧取证）。

### Changed

- **互射默认传输改为 UDP（延迟最低）**：`CrossfireConfig` 默认 `transport = UDP`、默认端口 19528（原默认 TCP 19527）。UDP 无重传/保序，丢包乱序时按既有"坏包不拖垮链路"策略处理；要可靠可在界面切回 TCP。`openUdp()` 额外设 `IPTOS_LOWDELAY`（0x10）流量等级。

### Fixed

- **左上的菜单键（M 键）按了没反应（0.1.7）**：K40 实测（第九份日志）X5 Lite 的 M 键
  `BTN_MODE → KEYCODE_BUTTON_MODE(110)` 被 0.1.3 引入的 `SYSTEM_HOME_KEYS = {HOME, BUTTON_MODE}`
  「防 Home 类误触」默认吞掉（`route=SWALLOWED keyCode=110`）。但 M 键不是 Home ——
  `SYSTEM_HOME_KEYS` 改为只含 `KEYCODE_HOME(3)`，M 键恢复与未监听时一致的行为（透传），
  需要时可在方案里绑定映射（绑定编辑器已有「M」选项，绑定后走 MAPPED）；
  `GamepadKeyCodes.BUTTON_MODE` 常量与映射表保留；`intercept_home` 文案改为「拦截 Home 键」。
- **版本号**：`versionCode` 7 → 8，`versionName` 0.1.6 → 0.1.7。
- **0.1.5 装了十字键仍无响应：Shizuku daemon UserService 跨升级复用旧进程（0.1.6）**：`InputInjectorService`
  跑在 Shizuku 的 daemon UserService 进程（`:gpm`）里，生命周期长于 App 进程，升级安装不会杀掉它；
  0.1.5 改了 `pumpLoop`（十字键 HAT 轴翻译）但 `Shizuku.UserServiceArgs.version()` 仍是常量 2，
  Shizuku 按 version 复用了 0.1.4 的旧进程 → 旧代码只转发 `EV_KEY`，十字键 `EV_ABS` HAT 轴照样被丢
  （K40 两份日志没有任何 544–547 合成 DPAD 键）。修法：version 改绑 `BuildConfig.VERSION_CODE`
  （Shizuku 官方 javadoc：「Use a different version code after upgrade can tell the server to recreate
  the user service」；Shizuku-API issue #89），项目约定每次出包 versionCode +1，所以每次发版都会让
  Shizuku 重建 UserService，以后再改 UserService 实现也不会跑旧代码。`bindService()` 补一行诊断日志
  （tag / version），`ShizukuAdapterArgsTest` 的 version 断言改为 `BuildConfig.VERSION_CODE`。
- **版本号**：`versionCode` 6 → 7，`versionName` 0.1.5 → 0.1.6。
- **独占期间十字键无响应（0.1.5）**：K40 实测 GameSir-X5 Lite 的十字键走 `EV_ABS` 的
  `ABS_HAT0X(0x10)` / `ABS_HAT0Y(0x11)`（不是 `BTN_DPAD_*` 按键），而独占读循环只转发 `EV_KEY`，
  `EV_ABS` 全被丢弃 → 日志里既没有 0x220–0x223 也没有「未映射」行。修法：新增纯 Kotlin
  `DpadHatTranslator`，把 HAT 轴按符号归一（-1/0/+1）翻译成合成 `EV_KEY`
  （`BTN_DPAD_UP/DOWN/LEFT/RIGHT` = 0x220–0x223，换向先旧 UP 再新 DOWN，X/Y 两轴独立），
  Shizuku 的 `InputInjectorService.pumpLoop` 与 Root 的 `RootInjectorMain.pumpLoop` 共用同一翻译器；
  后续 `captured → route → PASS_THROUGH/SWALLOWED/MAPPED` 原样工作（默认策略未绑定 → 回注 DPAD 键，
  绑定了十字键 → MAPPED 注入触摸）。顺带修正 `LinuxInputCodes` 里 `ABS_HAT0X/Y` 的错误常量
  （0x08/0x09 → 0x10/0x11），并补 `BTN_DPAD_*` / `ABS_HAT0*` 常量。绑定编辑器新增
  「十字↑/↓/←/→」四个可选键位，`keyName()` 对 19..22 显示「十字↑/↓/←/→」。
- **版本号**：`versionCode` 5 → 6，`versionName` 0.1.4 → 0.1.5。
- **权限重新探测会静默拆掉正在生效的独占且不恢复，按 B 仍返回（0.1.4）**：K40 实测点「重新探测」后
  `PermissionManager.detect()` 无条件 `releaseCurrent()` → `ShizukuAdapter.release()` → `stopExclusive()`
  把已生效的 `EVIOCGRAB` 解除；新适配器不继承独占，`GrabController` 却仍停在本地 `ACTIVE` 的假象里
  （`isGrabbing` 现查为 false）→ B 键路由落到 `IGNORED` → 系统直接收到物理 B → MIUI 翻成返回键。
  修法：① `detect()` 改为「先探测、后决定是否重建」——档位未变且现有适配器可用时**保留现有适配器**
  （不 release、不重建、不触发回调）；② 重建分支触发 `PermissionManager.onAdapterReplaced`，
  `GamepadMapperApp` 接到 `MappingSession.onPermissionAdapterChanged()`：会话运行中立刻重新
  `grabController.sync(needsExclusiveGrab())`；③ 看门狗 `repairStuckKeys()` 最前面加自愈：
  运行中且本地 `ACTIVE` 但 `!isGrabbing` 时重新 sync；④ `detectAsync` / `refreshIfNeeded` 补诊断日志。
  新增 `AdapterChangeResyncTest` 把「重探测重建 → 自动重新独占」整条链路串起来，`PermissionManagerTest`
  / `GrabControllerTest` 补同档位保留、适配器替换回调、新适配器重新 grab 用例。
- **版本号**：`versionCode` 4 → 5，`versionName` 0.1.3 → 0.1.4。
- **MIUI 把回注的 B/Y 翻译成系统返回键，按 B 一路退到桌面（0.1.3）**：0.1.2 的独占已真正生效，但默认策略
  `mode=MAPPED` + 无方案（`profile=null bindings=0`）时 B(97)/Y(100) 不在拦截集合 → 路由 `PASS_THROUGH`
  → 回注 `KEYCODE_BUTTON_B/Y`（`deviceId=-1, source=0x401`）→ MIUI 的 `MIUIInput` 把它翻成 `KEYCODE_BACK`
  （K40 实测，A(96) 不受影响）。修法：`InterceptPolicy` 新增 `interceptGamepadBack`（默认 `true`，
  旧 JSON 兼容、`ProfileBundle.CURRENT_VERSION` 保持 1），开启时无条件拦截
  `GAMEPAD_BACK_KEYS = {BUTTON_B(97), BUTTON_Y(100)}`：未绑定 → SWALLOWED（静音），已绑定 → MAPPED；
  关掉开关恢复旧行为（回注）。「拦截策略」对话框新增开关、方案摘要显示「· 含 B/Y」、状态页被拦键数
  计入 B/Y；`GamepadKeyCodes` 新增 `BUTTON_B` / `BUTTON_Y` 镜像并由 `KeyCodeMirrorTest` 钉住。
- **版本号**：`versionCode` 3 → 4，`versionName` 0.1.2 → 0.1.3。
- **K40（0.1.1）B 键仍退回桌面：独占抢错成手柄的 Consumer Control 附属节点**：`GameSir-X5 Lite` 在 K40 上
  拆成多个 evdev 节点，`GameSir-X5 Lite Consumer Control`（`/dev/input/event12`，只有 KEY_* 位图、不产生手柄按键）
  排在前面且名字同样命中 "gamesir"/"x5"，旧 `pick()` 名字优先就选中了它，真手柄节点照常给系统送键，
  B 键仍被翻译成 KEYCODE_BACK。修法：`EXCLUDE_HINTS` 增加 `consumer control`；`pick()` 改为
  **位图优先、名字兜底**（位图+名字 > 只有位图 > 只有名字）。
- **导出日志被 `InputEventSender` 刷屏挤掉关键行**：K40 上 1500 行导出窗口里 1289 行是
  `InputEventSender: Received 'finished' signal for unknown seq number`，把 `gpm-diag` 的 scan / 设备枚举行
  全挤出窗口。`LogExporter.filterLogcat` 过滤该噪音行（纯函数，有单测），`logcat -t` 1500 → 3000；
  `GrabController` 设备枚举日志给每个设备标 `[gp]`（有手柄按键位图）。
- **版本号**：`versionCode` 2 → 3，`versionName` 0.1.1 → 0.1.2。
- **K40（Android 13 / MIUI）B 键触发系统返回、拦截完全失效**：`EvdevDeviceScanner.scan()` 在 `getevent -pl`
  之外新增第二路 `dumpsys input` 解析（`parseDumpsysInput`：从 `Event Hub State` 的 `Devices:` 段取
  `Path:` 与 `Classes:`，`Classes` 含 GAMEPAD/JOYSTICK 或 `Input Reader State` 的 `Sources` 位
  （`SOURCE_CLASS_JOYSTICK` 0x10 / `SOURCE_GAMEPAD` 0x401）判定手柄；`<virtual>` 与无 `Path` 的设备丢弃）。
  三路顺序：`getevent -pl` → `dumpsys input` → `cat /proc/bus/input/devices`，任一解析出设备即返回。
- **真机日志没有 grab 线索**：设备发现每路命令都打 `gpm-diag` 日志（命令 / 返回字符数 / 解析出几个设备 /
  失败原因或输出首行）；`GrabController.doSync` 打 needGrab / adapter / grabSupported / currentState、
  扫描到的设备列表与 pick 结果、`startExclusive` 结果码；`ShizukuAdapter.registerKeyListener` 在
  `injector == null` 时改为打警告（原先静默返回空 handle，日志看不出只读捕获没起来）。
- **版本号**：`versionCode` 1 → 2，`versionName` 0.1.0 → 0.1.1；README 新增「出包版本约定」：
  每次出包前递增 `versionCode` 与 `versionName`（patch 位 +1），并在本文件记一条。
- **前台服务被杀后永久丢监听**：`START_STICKY` 重启时档位探测尚未完成（`tier=NONE`），直接 `start()` 会优雅退出——杀一次进程监听就没了。改为等待探测结果（上限 15s）后重试恢复。
- **app 模块缺序列化插件**：`AppSettings` 是 app 模块首个 `@Serializable` 类，缺插件时 `settings.json` 静默保存失败（不报错但配置存不下来）。

- **D-T4-UDP-1 UDP 晚 bind 造成"假连接"**：原先任一端进入 `CONNECTED` 后就不再发 `HELLO`，
  晚 bind / 重连窗口内漏掉首轮 `HELLO` 的对端会永远卡在 `HANDSHAKING` → 超时重连，
  而先连上的一端显示"已连接"却收不到任何按键。修法：`serve()` 收到 `HELLO` 时回发自己的 `HELLO`
  （500ms 节流、仅 CONNECTED 后 5 秒窗口内），并在窗口内按心跳周期**主动补发 3 次**；
  补发原样复用握手时那份含已校验配对码的 `HELLO`，不重新生成、不二次校验；
  UDP 弱去重对 `HELLO` 例外（对端重发同一 seq 不能被吞掉）；全部逻辑仅 UDP 生效，
  `handle(HELLO)` 只改展示信息不回退状态。新增 5 项护栏单测（HELLO 上限/配对码原样保留/
  重复 HELLO 幂等/TCP 不受影响/晚 bind 两端都连上），QA 的 `UdpDualLinkTest` 两条全绿。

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
