# T5 QA 独立验收报告

- 验收对象: commit `4103384`（feat(T5): 前台服务保活 + 息屏暂停（可配置）+ 状态悬浮窗与防烧屏）
- 验收人: software-qa-engineer（Edward），独立复核，未沿用工程师结论
- 日期: 2026-12-05
- 环境: MuMu 双机 `192.168.0.105:5555`（FIX-A，发送端）/ `192.168.0.106:5555`（FIX-B，接收端），Android 12，tier=ROOT，App 已装并核对 APK 哈希
- 证据目录: `test-reports/t5/qa/`（逐条索引见文末）

## 0. 前置核对

| 项 | 结果 | 证据 |
|---|---|---|
| 工作区干净、HEAD=4103384 | ✅ | `git status` 仅新增 `test-reports/t5/` |
| 三端 APK 哈希一致 | ✅ 本地 = 105 = 106 = `7ebfa376715de46bf8e313060001cedc` | 验收前实测发现 105/106 安装的是**两个不同构建**（105=`dd27145a`、106=`913415c4` 工程师旧包）；QA 重新 `assembleDebug` 并 `install -r` 双机后三端一致。注：APK 打包非字节可复现，哈希与工程师的 `913415c4` 不同属正常，同源 commit 4103384 |

## 1. 逐条判据结论

### P0-1 保活与恢复

| # | 判据 | 结论 | 实测数字 / 证据 |
|---|---|---|---|
| 1.1 | kill 进程 → 新进程出现 `服务被系统回收后重启（intent == null）` 并最终 `监听已启动` | ✅ PASS | pid 13755 `kill -9` → 1s 内新 pid 14069；日志序列 `重启（intent==null）` → `档位探测尚未完成，等待探测结果后重试恢复` → `监听已启动，档位=ROOT`（13:46:06.747 → 13:46:07.135，恢复耗时 ≈1.1s） |
| 1.2 | 杀后立刻连续 3 次（1s 间隔）状态查询，最终恢复不卡 NONE | ✅ PASS | poll1/2/3 均 pid=14069；t+3s 后监听已恢复；无「杀一次丢监听」 |
| 1.3 | 恢复后独占与通知正常 | ✅ PASS | 新进程 `独占生效 Xiaomi Joystick (/dev/input/event5)`、`MSG_STATE(GRABBED)`；通知 `监听中 · T4验证` |
| 1.4 | 通知「停止」按钮 → session 停、服务销毁、角标消失 | ✅ PASS | `用户从通知请求停止监听` → `监听已停止` → `前台服务已销毁`；ServiceRecord=0；overlay 窗口无残留；AlertWindowNotification `mDeleted=true` |
| 1.5 | 通知三态文案 | ✅ PASS | 实测 4 种组合：`监听中 · T4验证` / `已暂停（息屏）` / `监听中 · T4验证 · 互射:已连接` / `已暂停（息屏） · 互射:已连接`（均 dumpsys notification 抓取） |

### P0-2 息屏暂停两态 + 语义

> ⚠️ **非真实息屏**：MuMu `mWakefulness` 恒 Awake，用 `su 0 am broadcast -a android.intent.action.SCREEN_OFF/SCREEN_ON` 驱动动态注册的 receiver（与真实息屏同一代码路径）。**PowerManager/Doze/锁屏层未覆盖，真机需补按 POWER 键验证**（见 §4）。

| # | 判据 | 结论 | 实测数字 / 证据 |
|---|---|---|---|
| 2.1 | 默认开: SCREEN_OFF → 暂停（日志+通知+状态页） | ✅ PASS | `已暂停：息屏（只停注入，捕获与互射照常）`；通知 `已暂停（息屏）` |
| 2.2 | SCREEN_ON → 恢复 | ✅ PASS | `已恢复注入`；通知恢复 `监听中 · T4验证` |
| 2.3 | 暂停期间注入真被跳过（非没发生） | ✅ PASS | 真实 evdev 键（sendevent BTN_EAST）×3 → 6 条 `暂停中跳过注入 keyCode=97`（DOWN+UP 各计 1）；状态页显示 `暂停期间已跳过注入 6 次` |
| 2.4 | 恢复后注入链路真恢复 | ✅ PASS | EchoPad 实测落点 (480.0, 768.0) = 绑定 (0.25, 0.75)，端到端 3ms，DOWN+UP 各一次 |
| 2.5 | 关掉方案开关: SCREEN_OFF 不暂停 | ✅ PASS | UI 开关 OFF → JSON `"pauseOnScreenOff": false` → `息屏：当前方案 pauseOnScreenOff=false，不暂停`；通知保持监听中；息屏下按键照常 `route=MAPPED`（0 条跳过）。**同一进程同会话即时生效，无需重启** |
| 2.6 | 互射语义（用户拍板: 本机暂停≠转发停） | ✅ PASS（按预期行为验证） | 105 暂停中：4 条 `暂停中跳过注入`（本机停）+ 4 条 `[local→peer] keyCode=97`（转发照常）；106：4 条 `[remote→inject] keyCode=97 ... ok=true tier=ROOT`（对端照常注入）。**这是用户确认过的预期语义，不是缺陷** |

### P0-3 悬浮窗

| # | 判据 | 结论 | 实测数字 / 证据 |
|---|---|---|---|
| 3.1 | 窗口类型与标志 | ✅ PASS | dumpsys: `ty=APPLICATION_OVERLAY`，`fl=NOT_FOCUSABLE NOT_TOUCHABLE NOT_TOUCH_MODAL`，尺寸 105×49px = 60×28dp@1.75 |
| 3.2 | **穿透（硬约束）** | ✅ PASS | 对角标中心 `input tap 1858 123`（mFrame=[1806,99][1911,148] 正中心）→ 下层 EchoPad 收到 DOWN+UP @ (1858.0, 81.0)（=123−窗口顶42，坐标自洽），角标窗口仍在 |
| 3.3 | 防烧屏: ≥2 分钟两帧对比有移动、位移≤半径 | ✅ PASS | 8 个样本跨 ~30 分钟全部 \|offset\|≤14px（=8dp 半径@1.75）；定时对: frame A 14:15:47 `[1781,109]` vs frame B 14:21:45 `[1807,105]`（Δ5min58s），A→B 中心位移 26.4px ≈ 2×半径（相位差≈半圈，两帧各自均在半径内） |
| 3.4 | 未授权: 不显示、不崩、只有一条日志 | ✅ PASS | `cmd appops set ... SYSTEM_ALERT_WINDOW deny` → 会话正常启动，仅 1 条 `未授予悬浮窗权限（SYSTEM_ALERT_WINDOW），角标不显示…`（permissionWarned 去重），无 overlay 窗口，无 FATAL |
| 3.5 | 设置页权限引导 | ✅ PASS | 权限行实时态：授权时「已授权」；deny 后经 HOME→重进（ON_RESUME 刷新）显示「未授权」+「去授权」按钮 |
| 3.6 | App 退出角标移除、无残留 | ✅ PASS | 两处独立验证：通知「停止」（13:49）与状态页「停止监听」（14:17）后 dumpsys 均无 app overlay 窗口 |
| 3.7 | 状态色 | ✅ PASS | 截图: 运行=绿点`● 运行`，暂停=琥珀点`● 暂停`（p03_overlay_running/paused.png） |

### P1-4 不回归

| # | 判据 | 结论 | 实测 / 证据 |
|---|---|---|---|
| 4.1 | T3 独占与映射 | ✅ PASS | 全程 `独占中 · Xiaomi Joystick (/dev/input/event5)`、`GRABBED`、真实键 `route=MAPPED keyCode=97`、EchoPad 落点与端到端 3ms；kill 恢复后独占自动重取 |
| 4.2 | T4 互射 | ✅ PASS（带操作约束） | 双机 UDP `已连接 · FIX-B`、重连 0 次、错误无；暂停期间 105→106 转发+注入全通（见 2.6）。**约束**：两侧「连接」需几乎同时点（间隔>~15s 时后连方 5 次重连耗尽握手超时）——T4 既有行为，非 T5 引入 |
| 4.3 | pauseOnScreenOff 换方案立即生效 | ✅ PASS | UI 开关切换 → JSON 即时落盘 → 下一次 SCREEN_OFF 行为立即改变（同一会话未重启） |

### P1-5 全量回归与卫生

| # | 判据 | 结论 | 实测数字 |
|---|---|---|---|
| 5.1 | 单元测试全绿 | ✅ PASS | `--rerun-tasks` 强制重跑: **app 260 + protocol 141 = 401 例，0 失败 0 跳过**（XML 汇总）。工程师口径「260 例」= app 模块数；「新增 37」实测**新增 36**（SessionPause 10 + BurnInOffset 7 + ServiceTexts 7 + SettingsStore 8 + ProfilePauseCompat 4），±1 属计数口径出入，不影响结论 |
| 5.2 | lint | ✅ PASS | `--rerun-tasks` 强制重跑: **0 Error**，14 Warning、4 Information |
| 5.3 | 无验证残留 | ✅ PASS | `grep -rn "TEMP\|event99"` 仅命中 `ATTEMPTS`（单词内含 temp 的假阳性），无 event99 |
| 5.4 | 无本机绝对路径/密钥/IP 入库 | ✅ PASS | 生产源码（app/protocol 的 main）grep 无 `C:\`、`D:\`、`/Users/`、`192.168.0.10x`；测试源码中的配置均走设备上 JSON |
| 5.5 | git 状态 | ✅ PASS | 除本次验收产物 `test-reports/t5/` 外无改动 |

## 2. 新发现缺陷

**无 T5 范围内缺陷。**

观察项（不计缺陷，建议知悉）:
1. **状态栏高度双重计入（纯视觉）** — `StatusOverlay.applyPosition` 的 params.y 已含状态栏高度，而 WindowManager 对 TYPE_APPLICATION_OVERLAY 的 containing frame（top=42px）又含一次，最终角标顶=105px（规格意图约 63px）。只会更低不会顶进状态栏，不影响功能。文件: `app/src/main/java/icu/wldwz/gamepadmapper/service/StatusOverlay.kt:153-183`（applyPosition 的 inset 用法与 gravity 锚点叠加）。
2. **设置页悬浮窗权限行仅在 ON_RESUME 刷新** — 用 `cmd appops` 原地改权限时文案短暂滞后；真实用户路径（去系统设置页授权→返回）会触发 ON_RESUME，实测刷新正确（判据 3.5）。无需修改。
3. **互射连接时序约束**（T4 既有）— 两侧连接间隔 >~15s 时后连方握手超时。T5 验收中按「同时连接」操作，非本迭代问题。

## 3. 测试资产

- 新增设备验收证据: `test-reports/t5/qa/`（p01/p02/p03 三份逐条证据 + dumpsys 原始件 + UI dump + 截图）
- 生产代码零改动；测试代码零改动（工程师交付的 36 例新测试全部复核，断言与规格一致、无放宽）
- 本报告: `test-reports/t5/qa/QA-REPORT.md`

## 4. 本环境无法验证的项（遗留）

| 项 | 原因 | 建议补验方式 |
|---|---|---|
| 真实息屏（PowerManager mWakefulness / Doze） | MuMu 恒 Awake，broadcast 只达动态 receiver | 真机按 POWER 息屏/亮屏，重复判据 2.1–2.5 |
| Doze/电池优化对前台服务与 START_STICKY 的影响 | 模拟器无真实省电策略 | 真机开启电池优化后长测（>24h）观察恢复率 |
| 锁屏/键盘锁下的通知可见性与停止按钮 | 模拟器未设锁屏 | 真机设 PIN 后验证 |
| OLED 烧屏缓解的实际效果 | 模拟器无 OLED | 真机长时间运行观察残影（短期无观测意义，靠 3.3 的位移约束代证） |
| 无障碍/Shizuku 档位下的息屏暂停与恢复 | 双机均 ROOT 档 | 有条件时切档复验（代码路径共用 pause/resume，风险低） |

## 5. 结论

**T5 验收通过。** 保活恢复（含竞态修复）、息屏暂停两态与互射语义（用户拍板口径）、悬浮窗穿透/防烧屏/未授权/清理，以及 T3/T4 不回归全部实测通过；单测 401 例 0 失败、lint 0 Error。遗留项均属环境限制（真实息屏/Doze），已列明真机补验方式。
