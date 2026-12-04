# gamepad-mapper

跨平台手柄映射应用。基于 GameSir X5 Lite 的原生 HID 模式，用系统级权限（Shizuku / Root / 无障碍）实现全局按键捕获与底层触摸事件注入，并支持多端互射。

## 架构

```
┌─────────────────────────────────────────┐
│  UI (Jetpack Compose, Material 3)        │
│  状态 / 映射方案 / 多端互射 三入口          │
└──────────────┬──────────────────────────┘
               │
┌──────────────▼──────────────────────────┐
│  映射引擎：KeyEvent → 屏幕坐标 (x,y)       │
└──────────────┬──────────────────────────┘
               │  只面向 PermissionAdapter 接口
┌──────────────▼──────────────────────────┐
│  PermissionAdapter（策略模式）             │
├─────────┬─────────┬─────────────────────┤
│ Shizuku │  Root   │  Accessibility      │
│ 实机唯一 │ 模拟器桩 │  兜底，功能受限       │
└─────────┴─────────┴─────────────────────┘
```

**核心约束**：上层业务只面向 `PermissionAdapter` 编程，不判断设备型号、不直接调 su。档位差异只允许存在于适配层内。

### 档位探测顺序

`Shizuku 可用 > su 可用 > 无障碍已开启 > 未授权`

由 `PermissionManager` 在后台线程探测（su 探测要 fork 进程并可能等待授权弹窗，**不得阻塞主线程**），结果通过 `StateFlow` 推送，主界面徽标实时刷新。

## 模块

| 模块 | 说明 |
|---|---|
| `app` | Android 端（Kotlin + Compose），含权限适配层、映射引擎、界面 |
| `protocol` | 互射协议层，纯 Kotlin/JVM，Android 与 PC 端共用 |

## 环境要求

- Android 11+（API 30+）
- JDK 17
- Android SDK：platform-34、build-tools 34.0.0、platform-tools
- Gradle 8.9（wrapper 已附带）

## 构建

```bash
./gradlew :app:assembleDebug        # 产出 APK
./gradlew test                      # 全部单测
./gradlew :app:lintDebug            # 门禁⑤：Lint 不允许 Error
```

### 关于仓库镜像

`settings.gradle.kts` 与 `gradle/wrapper/gradle-wrapper.properties` 里的仓库地址优先走国内镜像（阿里云 / 腾讯云），因为本机 `dl.google.com` 与 `services.gradle.org` 不可达或极慢。镜像只影响下载来源，不影响产物；在可直连的环境里删掉 `maven(...)` 镜像行即可回到官方源。

## 注入链路与性能

```
getevent(root) / UserService(shizuku)
  → 解析 evdev → KeyCode
  → MappingSession（独立调度线程，避开 UI 线程）
  → InjectionExecutor（TAP / HOLD / SWIPE 编排）
  → PermissionAdapter 注入
  → 前台应用收到 MotionEvent
```

### Root 档位的两条注入路径

| 路径 | 实现 | 单次成本 | 用途 |
|---|---|---|---|
| 常驻进程（首选） | `app_process` 以 root 拉起 `RootInjectorMain`，进程内反射 `InputManager.injectInputEvent`，App 与它经抽象 unix socket 通信 | 毫秒级 | 满足 P0-1 的 20ms 门禁 |
| `input` 命令（降级） | 每次 fork `su -c input motionevent ...` | 实测约 33ms | 常驻通道未就绪时的兜底，日志会标记 |

常驻通道有两点实现约束，都是实测踩出来的：

1. **连接方向必须是「进程反向连 App」**。App 主动连常驻进程在 MuMu 上恒定 `ECONNREFUSED`；
   改成 App 先 `LocalServerSocket`、常驻进程再 `connect`，一次成功（约 0.6s 建好）。
2. **握手字节要按无符号比较**。`DataInputStream.readByte()` 有符号，`0xAA` 读出来是 `-86`。

### MuMu 实测数据

发送标准 A 键（`BTN_SOUTH`）10 次，绑定 `A → (0.25, 0.40) 点击`：

| 指标 | p50 | p95 | max |
|---|---|---|---|
| 注入延迟（捕获→注入返回） | 1ms | 2ms | 2ms |
| 落地延迟（捕获→前台收到） | 3ms | 19ms | 19ms |

门禁③要求 Root 通道 < 20ms，通过但 p95 余量很薄。详见 `test-reports/t2/REPORT.md`。

### 坐标口径

绑定里存的是归一化比例（0.0–1.0），注入前乘以屏幕物理尺寸，因此换分辨率不用重配。
回显测试板显示的是 `MotionEvent` 坐标，即**相对窗口**而非相对屏幕 —— 与注入坐标相差一个状态栏高度，
这是正常的，不是映射错误。

## 任务进度

对照需求书 7.5 任务清单：

| # | 任务 | 状态 |
|---|---|---|
| T0 | 仓库初始化 + 多模块骨架 | ✅ 完成 |
| T1 | PermissionAdapter 三档位 + 运行时探测 + 单测 | ✅ 完成（MuMu 实测 `tier=ROOT`） |
| T2 | HID 按键捕获 → 坐标映射 → 注入链路 + 坐标回显 Demo | ✅ 完成（MuMu 实测端到端 p50=3ms / p95=19ms，坐标正确） |
| T3 | 按键冲突拦截与重定向（含 Home 键） | ⬜ 待做 |
| T4 | 多端互射 TCP/UDP 协议层 + 断线重连 | 🟡 协议层编码/解码已完成并有单测，传输层待做 |
| T5 | 前台服务保活、息屏防误触、防烧屏 | 🟡 前台服务已建，暂停/恢复逻辑待做 |
| T6 | Material3 三入口界面 + 映射方案持久化 | 🟡 三入口骨架已建，持久化待做 |
| T7 | MuMu12 跑满 3 轮回归门禁 | ⬜ 待做 |
| T8 | K40 Shizuku 真机回归 | ⬜ 待做 |

## 开发期假设（需求书要求记录，不得静默编造）

1. **手柄接入方式**：手柄需插手机、手机经远程应用连电脑。因此 MuMu 模拟器阶段拿不到真实 X5 Lite 的 HID 事件，注入链路验证改用 `adb shell input` / `sendevent` 造事件。门禁①全键位台、门禁②插拔重绑、门禁③延迟指标**只能到真机阶段验收**。
2. **MuMu 内置输入层**：模拟器内存在 MuMu 自带虚拟设备 `Xiaomi Joystick` / `Xiaomi Input`（见 6.2 双层映射风险）。
   已实证：向 `/dev/input/event5` 写按键后，**即使 App 内一条绑定都没有，前台 App 也会被打回桌面** ——
   MuMu 会把这个虚拟手柄的事件再翻译成系统动作。联调前必须在 MuMu 设置里关闭自定义按键方案与手柄映射。
3. **MuMu Root 授权**：MuMu 的 su 授权策略存放在 `/data/superuser/root_config.xml`，格式为 `包名,策略`（`ask` / `allow`）。开发期可直接写 `allow` 免弹窗；手动授权则需在弹窗选「永久记住选择」。
4. **abiFilters**：已含 `x86_64`，MuMu 安装正常（缺 x86_64 会表现为安装失败，易误判为签名问题）。
5. **ShizukuProvider**：`android:multiprocess` 必须为 `false`，否则启动即崩（`IllegalStateException`）。

## License

Apache-2.0
