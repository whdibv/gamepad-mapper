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

## 按键拦截（T3）

只读捕获（`getevent`）拦不住按键——系统照样收到，于是映射键会"一边注入触摸、一边又触发系统动作"，Home 键直接把人带回桌面。要真正吃掉按键必须**独占设备**。

### 三档位能力

| 档位 | 独占手段 | 能拦 Home | 备注 |
|---|---|---|---|
| ROOT | `ioctl(fd, EVIOCGRAB, 1)`，在 root 常驻进程内 | 能 | 模拟器调试桩 |
| SHIZUKU | 同一套 `EvdevIoctl`，跑在 UserService（uid=shell） | 能（需真机验 SELinux） | 实机唯一路径 |
| ACCESSIBILITY | 无独占 API，只能 `onKeyEvent` 消费 | 基本不能（Home 被 `PhoneWindowManager` 先处理） | 兜底 |

### 独占后必须回注

一旦独占，这个手柄对系统就**完全沉默**了。所以未被拦截的键必须由 App 自己 `injectKeyEvent` 回注，否则手柄等于报废——比不拦截更糟。

两条硬约束（代码里有注释与单测守着）：

1. `exclusiveActive == false` 时**永不回注**，否则系统 + 回注双触发。
2. ungrab 前必须给仍按住的回注键补发 UP，否则卡键。

回注的 `KeyEvent` 必须 `deviceId = -1`（`KeyCharacterMap.VIRTUAL_KEYBOARD`）、`source = SOURCE_GAMEPAD`。用默认构造器的 `deviceId = 0` 不对应任何已注册设备，`PhoneWindowManager` 会**静默丢弃**——日志全绿但功能整体无效。

### 三道护栏（都是踩坑加出来的）

| 护栏 | 触发条件 | 作用 |
|---|---|---|
| 回环抑制 | 同 `(key, action)` 30ms 内重复 | 注入事件被 ROM/模拟器反射回 evdev 时防自激 |
| 速率兜底 | 单键 20/s 或全局 100/s | 防任何未预料回环把 CPU 打满 |
| 卡键看门狗 | 注入过 DOWN 且**已松手**、2s 仍无配对 UP | 补发 UP，防孤儿 DOWN 让按键永久按住 |

三者的丢弃/修复次数都会显示在状态页（为 0 时不占版面），不静默。

**为什么抑制窗口不放大**：回声 DOWN 延迟 90–150ms，要吃掉它窗口得放到 200ms 以上，那 200ms 内的第二次物理按键就全被吃了（人类连点 5 次/秒很正常）。宁可让偶发孤儿 DOWN 存在，交给看门狗兜底。实测连按 5 次（间隔 140–150ms）物理事件 **10/10 全部注入**，抑制 10 次全是回声。

**看门狗为什么还要求"已松手"**：只按超时判定会误伤真机长按——用户按住开镜/蓄力超过 2s，`heldKeys` 里就是货真价实的未配对 DOWN，2s 一到就补假 UP，游戏里表现为"按住 2 秒自动松开"。这个误伤与有没有回声无关，是真机必现的。

### 已知限制

- **独占期间摇杆轴（EV_ABS）不转发**。Android 的注入 API 表达不了摇杆轴，所以独占时该手柄只服务映射，摇杆在游戏里不可用。要解决需做 uinput 透明代理（独占读 → 虚拟设备写出），属后续任务。UI 上已明写这一行。
- 独占建立窗口期（约 0.6–8s，取决于 JVM 冷启动）内按 Home 仍会回桌面。

## 多端互射（T4）

传输层在 `protocol` 模块（纯 JVM，PC 端复用同一份代码），app 侧只做粘合。

```
捕获按键 ──MAPPED──▶ CrossfireLink.sendKey ──TCP/UDP──▶ 对端 CrossfireLink
                                                          └─▶ PermissionAdapter.injectKeyEvent
```

| 关注点 | 做法 |
|---|---|
| TCP 分帧 | `FrameReader` 内部缓冲区**跨调用保留**：不足帧头/不足整帧就继续读（半包），够一条就切一条并把余下字节留在缓冲区（粘包）；magic 不匹配逐字节滑动重同步（垃圾前缀）；`payloadLen > 4KB` 在读 payload **之前**判协议错误（防 OOM） |
| UDP | 一包一帧，不走 `FrameReader`；坏包/截断包只丢这一包并计数，**绝不因此断链**；同一 `seq` 连续重复只投递一次 |
| 握手 | 互发 `HELLO`（版本 + 设备名 + 角色）。版本不匹配、两端角色相同 → **直接 FAILED 并显示原因**，不静默降级 |
| 心跳 | 每 1s 发 `HEARTBEAT`；连续 3 个周期**一个字节都没收到**才判超时（对端狂发按键时不会误判） |
| 重连 | 300ms 起指数退避，**上限 3 秒**（300/600/1200/2400/3000…），最多 5 次；每次重连次数与原因都进 `LinkStats` 并显示在界面上 |
| 连接方向 | 默认本机主动连对端；TCP 可切「本机监听」等待对端连入。地址栏不限制形态，`10.0.2.2` 这类模拟器宿主别名可直接填 |
| 默认传输 | **UDP（19528）**——延迟最低、无重传；要可靠可在界面切 TCP（19527） |
| 局域网发现 | UDP **19529** 端口广播 `DISCOVER` → 单播 `ANNOUNCE`，扫描约 3 秒；广播地址优先子网定向广播（`InterfaceAddress.getBroadcast()`），拿不到才回落 `255.255.255.255`；必须开 `SO_BROADCAST`；按 `IP + 设备名` 去重。点结果行填地址，手动输入保留 |
| 配对码 | 接收端 `SecureRandom` 生成 6 位数字，UI 大字显示可「换一个」；`HELLO` 里追加 `codeLen + code`；错码/空码直接 `FAILED` 并显示原因，绝不静默放行 —— 这是本协议**唯一**鉴权 |
| 测试包 | 「发送测试包」发 5 条 `TEST` 帧，对端只计数不注入；按键与测试包两行分开计，UI 显示最近测试序号 |
| 配置注入 | 明文 `/data/data/icu.wldwz.gamepadmapper/files/crossfire.json`，**每次连接前重读**；改完文件点连接即生效、不用重启 |

**已知限制（必须在界面上看得见，不许含糊）**

- **无鉴权**：协议里没有密钥/配对，同网段任何人连上来都能注入按键。只在可信网络使用，UI 上已标红。
- **单向互射**：一个链路只有一个角色，`SENDER` 只发、`RECEIVER` 只收；双向留 TODO。
- **UDP 没有可靠性保证**：丢包、乱序、重复都可能发生，只保证「坏包不会拖垮链路」和「连续重复包不重复触发」。要可靠就用 TCP。
- **只转发被映射（MAPPED）的按键**：未拦截的键在本机已原样回注给系统，再转发会让对端重复触发。
- **`AXIS` / `TOUCH` 收到但未注入**：只实现 `KEY`，其余类型记日志后丢弃。
- 互射链路未接入前台服务，`MainActivity` 销毁即断开（与映射监听一致）。

## 前台保活与息屏暂停（T5）

### 保活

开监听即启动前台服务（`specialUse` 类型），通知栏常驻提升进程优先级。通知文案反映真实状态：
`监听中 · 方案名` / `已暂停（息屏）`，互射连接时附加 `互射:已连接`。

服务被系统杀死后 `START_STICKY` 重启，**等档位探测出结果再恢复监听**（上限 15s）——直接 `start()`
会因探测未完成（`tier=NONE`）退出，杀一次进程监听就没了，这是个真实踩过的竞态。

### 息屏暂停

`MappingProfile.pauseOnScreenOff`（默认 **true**）：息屏暂停注入、亮屏自动恢复。
**暂停只停注入、不停捕获**——亮屏即时恢复，且暂停期间的捕获日志可用来诊断"息屏那会儿手柄发没发键"。

已确认语义：本机息屏暂停**不影响互射转发**，对端照常注入并工作。这是"双机当键位扩展、轮流接手"场景下的设计。

### 状态悬浮角标与防烧屏

右上角小角标显示状态（绿点●运行 / 琥珀点●暂停），窗口带 `FLAG_NOT_TOUCHABLE`——纯展示，
**点击会穿透到下层**，不会挡游戏操作（实测验证过）。

防烧屏：角标以基准点为圆心、8dp 半径内 60 秒一圈缓慢游走，避免长时间钉在同一像素。
`SYSTEM_ALERT_WINDOW` 未授权时静默不显示（设置页有授权引导）；关掉监听即移除，无残留。

### MuMu 上验不了的

模拟器 `mWakefulness` 恒为 Awake，无法真实息屏。验收用的是 root 广播 `ACTION_SCREEN_OFF/ON`
（与真实息屏走同一动态 receiver 路径），但 **PowerManager / Doze / 锁屏层行为要在真机按 POWER 补验**。

## 任务进度

对照需求书 7.5 任务清单：

| # | 任务 | 状态 |
|---|---|---|
| T0 | 仓库初始化 + 多模块骨架 | ✅ 完成 |
| T1 | PermissionAdapter 三档位 + 运行时探测 + 单测 | ✅ 完成（MuMu 实测 `tier=ROOT`） |
| T2 | HID 按键捕获 → 坐标映射 → 注入链路 + 坐标回显 Demo | ✅ 完成（MuMu 实测端到端 p50=3ms / p95=19ms，坐标正确） |
| T3 | 按键冲突拦截与重定向（含 Home 键） | ✅ 完成（EVIOCGRAB 独占 + 未拦截键回注；Home 两态实测通过；详见 `test-reports/t3/`） |
| T4 | 多端互射 TCP/UDP 协议层 + 断线重连 | ✅ 完成（分帧/握手/心跳/退避重连 + 界面 + 配置持久化 + 局域网发现 + 配对码 + 测试包；设备侧验到接收链路/发现/配对/热注入，发送与 UDP 由 JVM 真实 socket 测试覆盖，详见 `test-reports/t4/`） |
| T5 | 前台服务保活、息屏防误触、防烧屏 | ✅ 完成（杀进程恢复、息屏两态、穿透与游走均实测；真实息屏的 Doze 层待真机补验） |
| T6 | Material3 三入口界面 + 映射方案持久化 | ✅ 完成（三入口可达、权限档位徽标随环境显示；方案改名/绑定编辑（含 SWIPE 终点与时长）/删除二次确认/id 防撞；单测 + Robolectric 覆盖，设备侧待复验） |
| T7 | MuMu12 跑满 3 轮回归门禁 | ⬜ 待做 |
| T8 | K40 Shizuku 真机回归 | ⬜ 待做 |

## 开发期假设（需求书要求记录，不得静默编造）

1. **手柄接入方式**：手柄需插手机、手机经远程应用连电脑。因此 MuMu 模拟器阶段拿不到真实 X5 Lite 的 HID 事件，注入链路验证改用 `adb shell input` / `sendevent` 造事件。门禁①全键位台、门禁②插拔重绑、门禁③延迟指标**只能到真机阶段验收**。
2. **MuMu 内置输入层**：模拟器内存在 MuMu 自带虚拟设备 `Xiaomi Joystick` / `Xiaomi Input`（见 6.2 双层映射风险）。
   已实证：向 `/dev/input/event5` 写按键后，**即使 App 内一条绑定都没有，前台 App 也会被打回桌面** ——
   MuMu 会把这个虚拟手柄的事件再翻译成系统动作。联调前必须在 MuMu 设置里关闭自定义按键方案与手柄映射。
3. **MuMu Root 授权**：MuMu 的 su 授权策略存放在 `/data/superuser/root_config.xml`，格式为 `包名,策略`（`ask` / `allow`）。开发期可直接写 `allow` 免弹窗；手动授权则需在弹窗选「永久记住选择」。
4. **abiFilters**：`["x86_64", "arm64-v8a"]`，分别对应 MuMu 调试与真机 K40（缺 x86_64 会表现为安装失败，易误判为签名问题）。
5. **MuMu 的 Home 类键是 `BTN_MODE = 316`**，不是 `BTN_SOUTH = 304`。做拦截验证时用 316；304 不会触发回桌面。
6. **Home 键的真实 evdev 码在模拟器上验不了**：MuMu 的 `event5` KEY 位图里不含 `KEY_HOMEPAGE(172/0xAC)` 与 `KEY_HOME(102/0x66)`，`sendevent` 会被内核 `input_inject_event` 丢弃。Home 映射靠单测覆盖，实际拦截效果只能到真机验。同理 `KEY_BACK(158)` 也不能拿来当测试键。
7. **`EVIOCGRAB` 的反射形状**：Android 12 起 `libcore.io.Os.ioctl(fd,int,int[])` 已被 AOSP 删除。当前实现用 `ioctlInetAddress(fd, EVIOCGRAB, "")`（evdev 只判参数指针非 NULL）+ `ioctlInt(fd, EVIOCGRAB)` 做 ungrab，并用"第二个 fd 再抢一次应得 EBUSY"自验证。若未来 AOSP 再改，会表现为 `UNSUPPORTED` 并降级为只读捕获，不会静默假装拦住。
5. **ShizukuProvider**：`android:multiprocess` 必须为 `false`，否则启动即崩（`IllegalStateException`）。

## License

Apache-2.0


## GitHub Actions 正式版打包

`.github/workflows/release.yml` 可在 Actions 页手动触发（或推送 `v*` tag 自动触发）：
JDK 17 + Android SDK → 恢复签名 keystore → `:app:assembleRelease` → 验签 → 上传 Release 资产。

**首次使用需在仓库 Settings → Secrets and variables → Actions 配 4 个 Secret**（keystore 不进代码库）：

| Secret | 内容 |
|---|---|
| `GPM_KEYSTORE_BASE64` | `keystore/gpm-release.jks` 的 base64（`base64 -w0 keystore/gpm-release.jks`） |
| `GPM_STORE_PASSWORD` | keystore 密码 |
| `GPM_KEY_ALIAS` | 签名别名（`gpm`） |
| `GPM_KEY_PASSWORD` | key 密码 |

本地签名的 keystore 与 `keystore.properties` 已在 `.gitignore` 中，**后续升级必须复用同一 keystore**，否则用户无法覆盖安装。

### 出包版本约定

**每次出包前都要递增版本号**：`app/build.gradle.kts` 的 `versionCode` +1、`versionName` 的 patch 位 +1
（例：`0.1.0 (1)` → `0.1.1 (2)`），并在 `CHANGELOG.md` 记一条对应改动。
版本号写进诊断日志头部（`应用版本 : x.y.z (code, buildType)`），真机排查时靠它区分装的是哪一版。
