# T4 多端互射 —— QA 独立验收报告

> 验收人：严过关（QA）｜ 被测提交：`1ce46b0` + `501343e`（HEAD `501343e`，工作区干净）
> 环境：两台桥接 Android 模拟器（`192.168.0.105` A / `192.168.0.106` B，均 ROOT、均装当前 APK），
> 宿主 Windows + JDK17，同网段 `192.168.0.0/24`，双向 ping 0% 丢包。
> 方法：配置经 root 热注入 `/data/data/icu.wldwz.gamepadmapper/files/crossfire.json`，
> UI 用 `uiautomator dump` 精确定位，日志用 `logcat -v threadtime`，截图 `screencap`。
> **所有结论均有证据，未通过项照实写"未通过"，不放宽断言换绿。**

---

## 1. 结论速览

| 判据 | 结论 | 实际数字 / 关键证据 |
|---|---|---|
| P0-1 两台 App 互相发现 | **通过** | A 扫到 B（`QA-B · 192.168.0.106:19527`），B 扫到 A（`QA-A · 192.168.0.105:19527`）；各 2 台（自身+对端），设备名各异证明非自发现；点结果后地址从 `1.2.3.4` 自动改为 `192.168.0.106` |
| P0-2 配对码正确 | **通过** | 双端 `已连接 · QA-B` / `已连接 · QA-A`，对端设备名正确 |
| P0-2 配对码错误 | **通过** | 双端 `连接失败：配对码错误（对端发来的码与本机不一致）`，重连 0 次，**无"已连接"** |
| P0-2 空码 | **通过** | `连接失败：请填写配对码…` + `配置不可用：…`，logcat `配置不合法，拒绝连接` |
| P0-3 UDP 业务传输 | **未通过** | A 侧真实按键 `[local→peer] keyCode=97` 与 5 条 TEST 均 `sent=true`，B 侧 `已接收 0 条 · 重连 35 次 · 丢弃坏包 41 个`，**无 `[remote→inject]`**；根因见 §3 缺陷 D-T4-UDP-1 |
| P0-4 心跳超时（设备侧） | **通过** | iptables 掐断 B→A 后，A 报 `心跳超时：600ms 内未收到对端任何消息` 并进入重连（重连 1 次）；恢复iptables 后回到 `已连接 · QA-B` |
| P0-4 3 秒内重连（设备侧） | **通过** | B 在 **+452ms** 恢复监听，A 在 **+2751ms（<3s）** 自动重连成功，重连计数 4→6 |
| P1-5 无配对码绝不连上 | **通过** | 见 P0-2 空码 |
| P1-5 TEST 只计数不注入 | **通过** | B：`测试包 已接收 5 条 · 最近序号 355`、`按键 已接收 0 条`，logcat **无** `[remote→inject]` |
| P1-5 FAILED 显示原因 | **通过** | 见 P0-2 错误码，原因原样上屏 |
| P1-5 配置损坏回落 | **通过** | 写坏 JSON 重启后 App 存活，log `互射配置解析失败，回落到默认配置`，UI 显示默认 `发送端 · TCP → 127.0.0.1:19527` |
| P1-6 全量回归 | **部分通过** | protocol **132 测 1 失败**（新增 2，其中 1 条是 D-T4-UDP-1 回归证据）；app **228/228**；lint **0 Error / 8 Warning**；assembleDebug 成功 |
| P1-7 工程卫生 | **通过** | `grep TEMP/TODO_VERIFY/验证用IP` 无残留（仅 `ATTEMPTS` 误命中）；`git status` 仅新增测试与证据；无本机绝对路径/密钥；双机证据文件均在库 |

---

## 2. 逐条取证

### P0-1 两台真实 App 互相发现（工程师只验过自发现）

- 关键防假通过：A 配 `deviceName=QA-A`、B 配 `deviceName=QA-B`，各扫出 2 条：
  - A：`QA-A · 192.168.0.105:19527 · 发送端`（自身）、**`QA-B · 192.168.0.106:19527 · 接收端`（真对端）**
  - B：`QA-B · 192.168.0.106:19527 · 接收端`（自身）、**`QA-A · 192.168.0.105:19527 · 发送端`（真对端）**
  - logcat 两侧均 `局域网扫描完成，发现 2 台设备`。
- 点结果自动填入：先把 A 的 `peerHost` 注入为 `1.2.3.4`（UI 确认 `发送端 · TCP … → 1.2.3.4:19527`），
  扫描后点 `QA-B …` 条目，UI 变为 `… → 192.168.0.106:19527`，logcat `采用发现结果：QA-B · 192.168.0.106:19527`。
- ⚠️ 环境问题（已排除后才验收）：A 初始装的是**旧 APK**（md5 `7db4401e…`），UI 无发现卡、
  说明文案仍是"当前协议没有鉴权"；重装当前构建（md5 `48e3b979…`）后才开始验证。
  工程师若复现实验请务必先核对两端 APK 哈希一致。

证据：`logs/A_discovery_all.txt`、`logs/B_discovery_all.txt`、`logs/A_autofill_after.txt`、
`logs/A_ui_all.txt`、`shots/A_discovery.png`、`shots/B_discovery.png`。

### P0-2 两台 App 之间配对码三态

- 错误码 `999999`（B 为 `123456`）：双端 FAILED，原因均为 `配对码错误（对端发来的码与本机不一致）`，
  `重连 0 次`（Fatal 不重试），**没有出现"已连接"**。
- 正确码 `123456`：双端 `已连接`，`对端设备：QA-B（接收端）` / `对端设备：QA-A（发送端）`；
  logcat 同时证明连接前热重读 `连接前重读配置：…（磁盘覆盖了内存编辑态）`。
- 空码：A 侧 `连接失败：请填写配对码（对端接收端界面上显示的 6 位数字）`，
  `配置不可用：…`，logcat `配置不合法，拒绝连接…`，未建链路。

证据：`logs/A_wrong_status2.txt`、`logs/B_wrong_status.txt`、`logs/A_correct_status.txt`、
`logs/B_correct_status.txt`、`logs/A_empty_status.txt`、`shots/A_pair_wrong.png`、`shots/B_pair_wrong.png`。

### P0-3 UDP 业务传输（未通过，缺陷 D-T4-UDP-1）

- 两端 UDP 19528、peerHost 互指；A 真实 evdev 按键 `BTN_EAST(305)` → `MappingSession: route=MAPPED keyCode=97
  action=0 exclusive=true` → `CrossfireSession: [local→peer] keyCode=97 down=true/false`；
  A 连发 5 条 TEST 均 `sent=true`。
- B 侧：**无** `[remote→inject]`，`按键 已接收 0 条`，`测试包 尚未发送/接收`；
  状态在 `握手中…（等待对端 HELLO）` / `已断开（握手超时：3000ms 内未收到对端 HELLO）` 间循环，
  `重连 35 次`、`已丢弃坏包/重复包 41 个`。A 曾短暂显示 `已连接 · QA-B`（假连接）。
- 双机启动时间差（B 先启动、A 晚 11s）与 JVM 稳定复现均指向同一根因，见 §3。

证据：`logs/A_udp_status.txt`、`logs/A_udp_counters2.txt`、`logs/B_udp_status2.txt`、
`logs/B_udp_test_status.txt`、`protocol/.../UdpDualLinkTest.kt` 第 2 条用例。

### P0-4 心跳超时 + 3 秒重连（均为设备侧真实链路）

- **心跳**：两端 `heartbeatIntervalMs=300 / heartbeatTimeoutCount=2`（判定 600ms），
  A 与 B 稳定 `已连接 · QA-B`。在 B 上执行
  `iptables -A OUTPUT -d 192.168.0.105 -j DROP`，A 在 **+2313ms**（含 UI 轮询开销）出现
  `最近错误：心跳超时：600ms 内未收到对端任何消息`、`重连 1 次`；
  删除规则后 A 回到 `已连接 · QA-B`、`最近错误：无`。规则已清理（`iptables -S OUTPUT` 无残留 DROP）。
- **重连**：使用 `measure_reconnect.py` 以毫秒时间戳测量：
  - B 主动断开后在 **+452ms** 恢复监听；
  - A 在 **+2751ms** 自动重连成功（`已连接 · QA-B`），重连计数由 4 增至 6；
  - 满足"3 秒内自动重连"判据。B 侧 logcat 有对应时间戳
    `06:53:17.869 互射链路已停止` / `06:53:21.060 互射链路已启动`。

证据：`logs/heartbeat_measure.txt`、`logs/hb_baseline.txt`、`logs/hb_after_cleanup.txt`、
`logs/reconnect_measure.txt`、`logs/reconnect_logcat.txt`、`logs/A_reconnect_before.txt`、
`logs/A_reconnect_after.txt`、`shots/A_reconnected.png`。

### P1-5 安全与诚实性

- TEST 只计数：见速览表，B 收到 5 条 TEST 但按键计数 0、无注入日志。
- FAILED 原因：见 P0-2 错误码。
- 配置损坏：见速览表，`logs/config_fallback.txt`，App 未崩、回落默认值。
- 无码拒绝：见 P0-2 空码。

### P1-6 全量回归

| 项 | 结果 |
|---|---|
| `:protocol:test` | **132 测 / 131 通过 / 1 失败**（工程师基线 130；新增 2 条 QA 用例；失败项即 D-T4-UDP-1 回归证据） |
| `:app:testDebugUnitTest` | **228 / 228 通过** |
| `:app:assembleDebug` | 成功 |
| `:app:lintDebug` | **0 Error / 8 Warning**（工程师报的 0 Error 核实无误） |

基线的 `/25` 广播地址、配对码前导 0、UDP 重复包去重均已有工程师单测覆盖，本次未重复造轮子；
新增的 2 条专门补"两端都是完整 CrossfireLink"这条双机真实路径。

### P1-7 工程卫生

- `grep -rn "TEMP\|TODO_VERIFY\|192.168.0.105:19527" app/src protocol/src`：
  仅命中 `MAX_START_ATTEMPTS` / `RECONNECT_MAX_ATTEMPTS` 中的 `…TEMP…` 子串，**无验证残留**。
- `git status`：仅新增 `UdpDualLinkTest.kt` 与 `test-reports/t4/qa/`，**未改任何生产代码**。
- 扫描本机绝对路径与密钥：QA 脚本全部改为 `ADB` 环境变量/脚本相对路径；无凭据入库。
- `test-reports/t4/dual/` 三份证据（`A_sender.png`、`B_receiver_connected.png`、`e2e_logs.txt`）均在版本库。

---

## 3. 新发现缺陷

### D-T4-UDP-1：UDP 任一端进入 CONNECTED 后停止发 HELLO，晚 bind 的对端永远握不上（严重）

- **文件:行号**（`protocol/src/main/kotlin/icu/wldwz/gamepadmapper/protocol/transport/CrossfireLink.kt`）
  - `L261-281` `handshake()`：HELLO 只在握手起点 `ch.send()` 一次；
  - `L284-319` `awaitPeerHello()`：收到对端 HELLO 即 `return`，不再重发；
  - `L380-382` `handle(MsgType.HELLO)`：只更新 `peerName`，**不回 HELLO**；
  - `L322-374` `serve()`：已连接后只发 `HEARTBEAT`，**不发 HELLO**。
- **现象**：UDP 两端只要有一端晚 bind（启动慢、或重连窗口内 socket 短暂关闭），
  早启动端收到对端 HELLO 后进 CONNECTED 并停止发 HELLO；晚启动端错过首批 HELLO 后
  永远收不到对端 HELLO → 3s 握手超时 → 重连 → 再 HANDSHAKING，循环往复。
  早启动端却显示"已连接"，形成**假连接**，业务按键 0 条。
- **复现步骤（纯 JVM，稳定）**：
  `protocol/src/test/kotlin/.../UdpDualLinkTest.kt` 第 2 条 `UDP 接收端晚启动时两端都必须完成握手`：
  A（SENDER, UDP, localPort=pA, peerPort=pB）`start()` → `sleep(600)` → B（RECEIVER, 反向）`start()`；
  5s 后 A=CONNECTED、B=HANDSHAKING，断言 B 应 CONNECTED 失败。
  设备侧同症状：A/B 均 UDP 19528，B 早 11s 启动，B `重连 35 次 / 已接收 0 条`。
- **根因判断**：`awaitPeerHello` 的"HELLO 按心跳间隔重发"只覆盖握手期，
  **对称重发没有跨越 CONNECTED 边界**；UDP 无连接语义，一侧单方面停止重发即破坏对称性。
- **建议修法（供工程师参考，QA 未改生产代码）**：`serve()` 收到 HELLO 时回发一条自己的 HELLO
  （可节流，例如仅连接后前若干秒）；或进入 CONNECTED 后额外重发 HELLO 数个周期，
  让晚 bind 的对端能完成握手。
- **影响**：直接导致 P0-3 UDP 业务传输不通过；工程师"UDP 由 JVM 单测覆盖"的结论不足以证明双机可用。

---

## 4. 无法在本环境验证 / 已知限制

1. **多网卡 / 路由器隔离广播**：本机只有一条桥接网卡，无 AP 隔离、无多网卡；
   `BroadcastAddress.fromIpAndPrefix` 的 `/25`、`/16`、`/0`、非法输入已由纯函数单测覆盖，
   但"拦广播的路由器下 `255.255.255.255` 回落分支"只能标 **无法验证**。
2. **UDP 坏包容错设备侧**：因 D-T4-UDP-1 阻塞，无法在设备侧到达业务态后注入坏包；
   JVM `UdpLinkTest` 三条真实 socket 用例已覆盖（正常收发 / 坏包不影响后续 / 重复包只投一次）。
3. **A→B 真按键经 UDP 注入**：同因 D-T4-UDP-1 未通过；TCP 路径的同类链路在
   `test-reports/t4/dual/e2e_logs.txt` 与工程师报告中已有双机证据。
4. **心跳超时"3 秒内"精确阈值**：设备侧用 iptables 制造静默，判定时间含 UI 轮询开销
   （记录到 +2313ms），证明"会判超时并显示原因"，但精确 600ms 边界由 JVM `HeartbeatPolicy`
   纯函数单测钉死。

---

## 5. 证据索引

- `test-reports/t4/qa/QA-REPORT.md`（本文件）
- `test-reports/t4/qa/logs/`：逐条 UI 文本采集、logcat、计时测量（文件名见各节）
- `test-reports/t4/qa/shots/`：`A_discovery.png`、`B_discovery.png`、`A_pair_wrong.png`、
  `B_pair_wrong.png`、`A_reconnected.png`
- `test-reports/t4/qa/cfg_*.json`：各场景注入配置（可复现）
- `test-reports/t4/qa/{qatap.sh,setcfg.sh,qa_helpers.sh,gen_cfg.py,measure_*.py}`：
  设备自动化与计时脚本（ADB 路径均由环境变量覆盖）
- `protocol/src/test/kotlin/.../UdpDualLinkTest.kt`：新增 2 条双端完整链路用例（1 通过 / 1 失败即 D-T4-UDP-1）
