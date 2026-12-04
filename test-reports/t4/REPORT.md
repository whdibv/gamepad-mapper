# T4 多端互射 —— 验证报告

> 范围：需求书 P0-3「多端互射（TCP/UDP 传输层 + 断线重连）」，含第二步的局域网发现、配对码与测试包。
> 环境：MuMu 12（桥接模式，`192.168.0.105:5555` / `192.168.0.106:5555`，均 `tier=ROOT`）+ 宿主 Windows / JDK 17。
> 分两次提交：核心传输 `1ce46b0`，发现/配对/测试包见文末 commit。
> 结论：**核心传输、接收链路、发现、配对码、测试包、配置热注入全部在设备上跑通并留证；
> SENDER 转发链路与 UDP 业务传输仅由 JVM 真实 socket 单测覆盖**。

---

## 1. 门禁结果

| 项 | 结果 |
|---|---|
| `:protocol:test` | **101 通过 / 0 失败**（新增 86 项：分帧、握手、心跳、重连、TCP/UDP 真实 socket） |
| `:app:testDebugUnitTest` | **222 通过 / 0 失败**（新增 23 项：互射文案、接收→注入、配置持久化） |
| `:app:assembleDebug` | 成功 |
| `:app:lintDebug` | **0 Error**（`abortOnError = true`） |

## 2. 设备侧验证（真实 socket，不是 mock）

### 2.1 拓扑

MuMu 里跑不了第二个 App 实例，所以用「宿主当对端」：

```
宿主 python3 test-reports/t4/peer_probe.py
   │  TCP 127.0.0.1:19527
   ▼
adb forward tcp:19527 tcp:19527
   │
   ▼
设备 App：角色=接收端 · 传输=TCP · 本机监听 19527
```

`peer_probe.py` 自己拼字节帧（magic/version/type/seq/len/payload/CRC-8），不依赖本工程代码，
因此它是**独立实现**，能反过来校验协议实现是否真的兼容。

### 2.2 验到了什么

| 断言 | 证据 |
|---|---|
| 设备在监听模式下接受连接并**先发 HELLO** | `peer_probe.py` 收到 `version=1 role=RECEIVER name='Android'` |
| 版本/角色校验通过后进入 CONNECTED | 后续 KEY 帧被正常投递 |
| 对端 `KEY` 被转成 `KeyEvent` 并**走既有回注通道注入** | logcat：`[remote→inject] keyCode=96 down=true ok=true tier=ROOT`，UP 同样 `ok=true` |
| 计数器：已接收 / 重连次数 | 界面显示 `已发送 0 条 · 已接收 2 条 · 重连 1 次` |
| 对端身份可见 | 界面显示 `对端设备：host-probe（发送端）` |
| 对端断开后原因可见 | `最近错误：对端关闭连接` |
| 断开后状态诚实 | 断开后显示「已断开」，不显示「已连接」 |
| `FAILED` 显示**真实原因**且不谎报 | 连一个没人监听的端口，5 次退避后显示：`连接失败：重连 5 次仍失败：failed to connect to /127.0.0.1 (port 19527) … ECONNREFUSED` |
| 配置持久化 | 杀进程重启后，角色=接收端、TCP、127.0.0.1、19527 全部保留 |
| 界面可操作 | 角色/传输/地址/端口/监听开关/连接/断开/保存配置均可点，见截图 |

截图（`test-reports/t4/shots/`）：
- `01-main.png` 三入口
- `02-crossfire.png` 互射页初始态（发送端 · TCP · 127.0.0.1:19527）
- `03-scrolled.png` 切到接收端 + 打开监听
- `04-listening.png` 监听中
- `05-status.png` **接收 2 条 + 对端设备 + 最近错误**
- `06-after-disconnect.png` 断开后（计数与错误保留）
- `07-dial-mode.png` 关闭监听（主动连接模式）
- `08-failed.png` **FAILED 带完整原因 + 重连 5 次**
- `09-persisted.png` 重启后配置仍在

### 2.3 **没**验到什么（如实记录）

1. **发送端（SENDER）链路没在设备上验**。原因：发送只对「被映射（MAPPED）」的按键生效，
   而设备侧没有配好的映射方案；且 `adb shell input keyevent` 走 InputManager，不会被 evdev 捕获，
   `sendevent` 到 `event5` 又会受 MuMu 输入虚拟化干扰（见 README 开发期假设 2/5）。
   该路径由 `TcpLinkTest`（100 条 KEY 按序到达）与 `UdpLinkTest` 覆盖。
2. **UDP 没在设备上验**。`adb forward` 只支持 TCP；UDP 打洞需要两端可路由。
   UDP 的正确性由 `UdpLinkTest` 的三条真实 socket 用例保证（正常收发 / 坏包不影响后续 / 重复包只投一次）。
3. **双机互射没验**。本次只做了单机 + 宿主对端。双机拓扑（A → `10.0.2.2` → 宿主 → B）由 team-lead 编排。
   代码侧已确认：地址栏不做任何形态校验，`10.0.2.2` 这类宿主别名可直接填。
4. **心跳超时没在设备上验**（只验了「对端关闭」这条断线路径）。心跳超时由单测用 100ms 缩短间隔覆盖。

## 3. 复现步骤

```bash
# 1) 装包并启动
adb -s 127.0.0.1:7555 install -r app/build/outputs/apk/debug/app-debug.apk
adb -s 127.0.0.1:7555 shell am start -n icu.wldwz.gamepadmapper/.ui.MainActivity

# 2) 界面：多端互射 → 接收端 → TCP → 127.0.0.1:19527 → 打开「本机监听」→ 连接

# 3) 端口转发 + 扮演发送端
adb -s 127.0.0.1:7555 forward tcp:19527 tcp:19527
python test-reports/t4/peer_probe.py 127.0.0.1 19527 96

# 4) 看注入日志
adb -s 127.0.0.1:7555 logcat -d -s CrossfireSession:V
```

---

## 4. 第二步：局域网发现 + 配对码 + 测试包

### 4.1 配置外部注入（三问三答）

**① 配置文件完整路径**

```
/data/data/icu.wldwz.gamepadmapper/files/crossfire.json
```

调试包（debuggable）也可以不 root 直接改：

```bash
adb -s 192.168.0.106:5555 shell run-as icu.wldwz.gamepadmapper \
  sed -i 's/"deviceName": "old"/"deviceName": "new"/' files/crossfire.json
```

**② JSON 结构**（字段名 / 枚举序列化值 / 默认值）

```json
{
  "role": "receiver",                 // "sender" | "receiver"
  "transport": "tcp",                 // "tcp" | "udp"
  "peerHost": "192.168.0.105",        // 任意 host:port，不做内网 IP 校验
  "peerPort": 19527,
  "localPort": 19527,                 // 0 = 跟随 peerPort
  "listen": true,                     // TCP 监听模式
  "deviceName": "HOT-RELOAD-OK",      // 出现在 HELLO / ANNOUNCE 里
  "pairingCode": "723827",            // 6 位数字，唯一鉴权
  "heartbeatIntervalMs": 1000,
  "heartbeatTimeoutCount": 3,
  "handshakeTimeoutMs": 3000,
  "connectTimeoutMs": 3000,
  "reconnectBaseDelayMs": 300,
  "reconnectMaxDelayMs": 3000,
  "reconnectMaxAttempts": 5,
  "maxPayloadBytes": 4096
}
```

枚举用 `@SerialName` 固定成小写：`Role.SENDER="sender"` / `Role.RECEIVER="receiver"`，
`TransportKind.TCP="tcp"` / `UDP="udp"`。读取用 `ignoreUnknownKeys=true` + `encodeDefaults=true`：
旧文件缺字段自动补默认值，**解析失败回落默认配置并打日志，不会崩**。

**③ 什么时候读文件**

- 进程启动时读一次（`CrossfireSession` 构造）；
- **每次点「连接」之前再重读一次**：先把 UI 编辑的待写队列 flush 掉（单线程执行器 barrier，主线程最多等 200ms），
  再 `store.load()` 覆盖内存态。所以改完文件直接点连接就生效，**不必重启 App**；
- 接收端角色若发现文件里 `pairingCode` 为空，会生成 6 位码并**立刻落盘**，
  保证 UI 上显示的码与连接时用的是同一个（这个一致性 bug 已在设备上踩到并修掉）。

设备侧热注入取证：App 运行中把 `deviceName` 改成 `HOT-RELOAD-OK` → 直接点连接 →
日志出现 `连接前重读配置：…（磁盘覆盖了内存编辑态）` → 宿主 `peer_probe.py` 收到
`HELLO name='HOT-RELOAD-OK'`。截图 `shots/15-external-config.png`。

### 4.2 发现（UDP 广播）

| 项 | 实现 |
|---|---|
| 端口 | **19529**（与 TCP 19527 / UDP 19528 错开） |
| 广播地址 | 从 `NetworkInterface.getNetworkInterfaces()` 逐个取 `InterfaceAddress.getBroadcast()`（**子网定向广播**），拿不到才回落 `255.255.255.255`；纯函数 `BroadcastAddress.fromIpAndPrefix("192.168.0.105",24) == "192.168.0.255"` 有单测 |
| `SO_BROADCAST` | `DatagramSocket.broadcast = true` 显式打开（Android 默认禁止，不开就是 `Permission denied`） |
| 收包超时 | 扫描器 100ms 轮询 + 总时长 3s；应答器 500ms 轮询；两者都在退出时关 socket |
| 去重 | 按 `IP + 设备名`（`DiscoveredPeer.key`），`putIfAbsent` 保留第一次 |
| 流程 | 广播 `DISCOVER(version)` → 对端单播回 `ANNOUNCE(version, role, port, requiresPairing, deviceName)` → 版本不匹配的应答直接忽略 |
| 应答器常驻 | 从 App 启动就在跑，不只在互射页，否则对端扫的时候停到别的页就"扫不到" |

**设备实测**：`192.168.0.106` 上点「扫描局域网」，3 秒内列出
`B-recv · 192.168.0.106:19527 · 接收端`（截图 `shots/13-scan-result.png`）。
说明广播地址计算、`SO_BROADCAST`、单播回包、去重、UI 列表整条链路在 MuMu 桥接网络下可用。
结果行可点，点击后地址/端口自动填入输入框；**手动输入仍然保留**。

### 4.3 配对码

| 项 | 实现 |
|---|---|
| 生成 | 接收端 6 位数字，`SecureRandom`（不是 `Random`，因为这是唯一鉴权手段）；UI 大字显示 +「换一个」按钮 |
| 传码 | 追加在 `HELLO` payload 末尾，字段名 `pairingCode`（线上格式：`version 2B \| role 1B \| nameLen 1B \| name \| codeLen 1B \| code`）；JSON 里同名字段 |
| 校验 | 两端比对；错误 → `FAILED("配对码错误（对端发来的码与本机不一致）")`；**空码**（旧版无该字段，按空串处理）→ `FAILED("对端未提供配对码…")`；两种都是 `Fatal`，不重连、不静默放行 |
| 测试包 | `MsgType.TEST(0x08)`，负载 `seq i32 + 时间 i64`；对端**只计数不注入**（`CrossfireLink.handle` 里根本不调 `onMessage`） |

**设备实测**（截图 `shots/14-status-with-pairing.png`）：

1. 配对码正确 `723827`：握手成功，KEY DOWN/UP 注入 `ok=true tier=ROOT`（logcat `[remote→inject]`），
   连发 5 条 TEST 后计数变成 `按键 已接收 2 条` / `测试包 已接收 5 条 · 最近序号 1004`
   —— **测试包没有变成第 3、第 4 次按键注入**，"测试包绝不注入"得到证明。
2. 配对码错误 `000000`：宿主探针在建连时被服务端直接断开（经典 `ConnectionResetError`），
   界面显示 `连接失败：配对码错误（对端发来的码与本机不一致）` + `最近错误：…`，**没有显示"已连接"**。

### 4.4 第二步测试增量

| 模块 | 新增 | 说明 |
|---|---|---|
| `protocol` | **29 项**（累计 130） | `DiscoveryTest` 16 项：ANNOUNCE/DISCOVER 往返、广播地址纯函数（/24→255、/16、/25、/0、非法输入）、真实 UDP 应答发现、版本不匹配忽略、重复应答去重、关闭后不应答、重复 start 幂等；`PairingCodeTest` 8 项：6 位格式、前导 0、正确/错误/空码、旧格式 HELLO 拒绝、截断保护；`TcpLinkTest` 另加 5 项：配对码错误/空码/缺码拒绝、测试包双向计数且不进注入回调 |
| `app` | **5 项**（累计 228） | 测试包行与按键行分列、无测试包时诚实文案、配对/发现说明、接收端自动生成配对码、换一个会变化 |

### 4.5 发现功能**没**验到的部分（如实）

1. **多网卡场景**：设备只有一条活跃网卡，`BroadcastAddress.resolve()` 遍历多网卡 + 逐网卡发广播的分支只在纯函数层覆盖，没在真机上跑过。
2. **路由器隔离广播 / AP 隔离**：当前桥接网络放行子网定向广播；换成拦广播的路由器时，`255.255.255.255` 回落分支能否奏效没验。
3. **两台设备互相发现**：只验到本机自发现（App 自己的应答器回了自己）。A 扫到 B 的跨设备流程由 team-lead 编排；协议层与本机闭环已通过。
4. **配对码跨设备全流程**：验的是「宿主探针 ↔ 设备 App」；两台 App 之间互填配对码属同一套代码路径，但未在设备上跑。
5. **UDP 业务传输设备侧**：`adb forward` 只支持 TCP；UDP 业务正确性由 `UdpLinkTest` 三条真实 socket 用例保证。

## 5. 复现（第二步）

```bash
# 设备 B：接收端 + 监听（配置可直接外部注入）
adb -s 192.168.0.106:5555 shell run-as icu.wldwz.gamepadmapper \
  sed -i 's/"role": "sender"/"role": "receiver"/' files/crossfire.json
# 界面点「连接」，再到「配对码」卡读 6 位码

# 宿主：发送端探针（正确/错误配对码各跑一次）
python test-reports/t4/peer_probe.py 192.168.0.106 19527 96 723827
python test-reports/t4/peer_probe.py 192.168.0.106 19527 96 000000

# 看注入日志与状态
adb -s 192.168.0.106:5555 logcat -d -s CrossfireSession:V
# 看发现：界面点「扫描局域网」，结果行可点填入
```

### 4.6 双机真实 E2E（team-lead 用第一步构建完成，证据随仓库提交）

`test-reports/t4/dual/` 里的截图与日志是 team-lead 在 `1ce46b0`（配对码加入之前）上做的
**两台设备端到端**验证，路径为 A 真实 evdev 按键 → 网络 → B 触摸注入：

```
# A（发送端 192.168.0.105）
MappingSession: route=MAPPED keyCode=97 action=0 exclusive=true
MappingSession: route=MAPPED keyCode=97 action=1 exclusive=true

# B（接收端 192.168.0.106）
CrossfireSession: [remote→inject] keyCode=97 down=true  ok=true tier=ROOT
CrossfireSession: [remote→inject] keyCode=97 down=false ok=true tier=ROOT
```

这说明 `MappingSession.setCrossfireSink` → `CrossfireLink.sendKey` → 对端
`CrossfireSession.onRemoteMessage` → `PassThroughEvent.build` → `injectKeyEvent` 的**整条发送链路**
也在真双机上跑通了，补齐了我自己只验到接收侧的缺口。
配对码加入后这条链路的额外环节（HELLO 带码比对）由宿主探针 + 设备侧正确/错误码用例覆盖。
