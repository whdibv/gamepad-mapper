# T4 多端互射 —— 验证报告

> 范围：需求书 P0-3「多端互射（TCP/UDP 传输层 + 断线重连）」。
> 环境：MuMu 12（`127.0.0.1:7555`，720×1280，`tier=ROOT`）+ 宿主 Windows / JDK 17。
> 结论：**传输层与接收链路已在真机（模拟器）上跑通并留证；发送链路与 UDP 仅由 JVM 真实 socket 单测覆盖**。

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
