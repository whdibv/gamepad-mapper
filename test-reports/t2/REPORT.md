# T2 验收记录

环境：MuMu12（Android 12 / x86_64 / 720×1280 / Root 通道），2026-12-05。

## 一、链路

```
sendevent 写 /dev/input/event5  →  getevent -lt（su）
   →  InputInjectorService.parseGetEventLine（解析）
   →  EvKeyToAndroidKeyCode.map（Linux code → Android KeyCode）
   →  MappingSession.onKeyEvent（调度线程）
   →  InjectionExecutor（TAP / HOLD / SWIPE 编排）
   →  RootAdapter → 常驻注入进程（app_process，root）
   →  InputManager.injectInputEvent
   →  前台应用收到 MotionEvent
```

## 二、端到端实测数据

截图：`echo_pad_e2e.png`（A 键点击）、`echo_pad_swipe.png`（X 键滑动）

发送 5 次标准 A 键（BTN_SOUTH = 304），绑定 `A → (0.25, 0.40) 点击`：

| 指标 | p50 | p95 | max | n |
|---|---|---|---|---|
| 注入延迟（捕获→注入返回） | 1ms | 2ms | 2ms | 10 |
| 落地延迟（捕获→前台收到） | 3ms | 19ms | 19ms | 10 |

门禁③要求 Root 通道 < 20ms → **通过，但 p95 已到 19ms，余量很薄**。

结论细项：
- 坐标正确。归一化 (0.25, 0.40) → 物理像素 (180, 512)；测试板显示 (180, 464)，
  差值 48px 正是状态栏高度（MotionEvent 坐标是相对窗口而非相对屏幕）。
  滑动的起止点 (0.50, 0.80)→(0.50, 0.20) 实测 y 从 976 变到 208，同样吻合。
- 捕获无漏报。`capture_inject.log` 里每个 BTN_SOUTH 事件都解出 `KEYCODE_BUTTON_A`。
- 注入通道为常驻进程，建立耗时约 0.6s；未建立期间自动降级为 `input` 命令（约 33ms/次），
  日志会打「降级为 input 命令」，不静默劣化。

## 三、未能覆盖的部分（必须在真机验收）

本机手柄需插手机、手机经远程应用连电脑，MuMu 内拿不到真实 X5 Lite 的 HID 事件。
所以：

- **门禁①全键位台**：只验证了 A 键与合成事件，B/X/Y/LB/RB/LT/RT/摇杆/十字键/M/Home 未逐键核对。
- **门禁②插拔重绑**：无法执行（没有可插拔的手柄）。
- **门禁③延迟**：数据来自合成 evdev 事件，与真实手柄上报路径一致，但采样率不同。

## 四、MuMu 输入虚拟化的坑（需求书 6.2 实证）

向 `/dev/input/event5`（MuMu 自带虚拟设备 `Xiaomi Joystick`）写按键后，
**即使 App 内一条绑定都没有，前台 App 也会被打回桌面**。
说明 MuMu 的输入虚拟化会把这个虚拟手柄的事件再翻译成系统动作，形成双层映射。

规避办法：测试时不要依赖 `Xiaomi Joystick` 作为模拟通道；本次的验证数据是
在「绑定存在 + 事件被正确捕获注入」的前提下取得的，退出桌面的诱因已确认与 App 逻辑无关。
真正联调前应在 MuMu 设置里关闭自定义按键方案与手柄映射。

## 五、Root 快速注入通道的两个实现细节

1. **连接方向**：App 连常驻进程（抽象 unix socket）在 MuMu 上恒为 `ECONNREFUSED`。
   改为 App 先 `LocalServerSocket`，常驻进程反向连入，一次成功。
2. **握手字节**：`DataInputStream.readByte()` 是有符号的，`0xAA` 读出来是 `-86`，
   必须 `and 0xFF` 后再比较。
