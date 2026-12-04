# T3 按键冲突拦截与重定向 —— QA 独立验收报告

- 验收对象：commit `53edd81`（T03 拦截路由 + 回注编排、T04 无障碍消费修正 + 拦截 UI），前一提交 `e1834b1`
- 本次验收产出：commit `14ee0fc`（66 个新测试 + 证据）与 `b9b10c9`（日志证据补入）
- 验收人：QA（严过关），独立复核，**不采信工程师结论**
- 环境：MuMu 模拟器（Android 12 / x86_64 / root，`127.0.0.1:7555`），屏幕 720×1280（应用 `displayMetrics` = 720×1216）
- 设备手柄节点：`/dev/input/event5`（`Xiaomi Joystick`）
- 结论：**26 条判据中 25 条通过、1 条部分通过（牵出 P0 缺陷 D1）；另 4 项本环境无法验证**

---

## 0. 一句话结论

代码层的拦截决策、帧协议、设备发现、回注事件构造**全部经得起独立验证**（新增 66 个测试，全部为真断言，含 Robolectric 真对象断言）。
设备层的 Home 两态、排他性、异常退出释放、双触发告警也都跑通了。

但 **PASS_THROUGH（未拦截键回注）在 MuMu 上存在无限自激循环**：按一次 `BTN_SOUTH` 会触发 **25,781 条**回注事件（41 秒内，两次实验均复现），CPU 被打满。工程师声称的「PASS_THROUGH 打回桌面即证明生效」只对 `BTN_MODE` 成立，对 `BTN_SOUTH/BTN_A` 是**灾难性**的。这是本次验收最重要的发现（缺陷 D1）。

---

## 1. 判据逐条结论表

### 1.1 代码层（新增纯 JUnit / Robolectric 测试）

| # | 判据 | 结论 | 证据 |
|---|---|---|---|
| C1 | `InterceptRouter` 六行真值表全覆盖 + 边界（NONE / ALL / MAPPED_AND_EXTRA / 零副作用） | **通过** | `InterceptRouteMatrixTest` 8 例，其中 `every combination matches the six row truth table` 逐格校验 **320 种组合**（4 模式 × 2 Home 开关 × 2 passThrough × 2 绑定集 × 5 键 × 2 独占态） |
| C1a | `InterceptMode.NONE` → 任何键都不拦、`needsExclusiveGrab()==false` | **通过** | `mode NONE never intercepts any key even when home switch is on` |
| C1b | `InterceptMode.ALL` → 任意键都拦，且 `interceptKeyCount == -1` 哨兵成立 | **通过** | 单测：`mode ALL uses the -1 sentinel...`（`InterceptKeyCountTest`，9 例）；设备侧另见 D7 |
| C1c | `MAPPED_AND_EXTRA` + `extraKeys` 含/不含该键 | **通过** | `mapped and extra intercepts extra keys only when listed`；`extra keys are ignored by mode MAPPED` |
| C1d | **`hasAnyInterception()==false` 时绝不允许 grab**（零副作用硬约束） | **通过** | 路由侧：`no interception need never routes anything but IGNORED`；执行侧：`GrabControllerTest.sync false never grabs even when the tier could` + `repeated sync false stays side effect free`；设备侧：D8 |
| C2 | Home 键回归：`map(0xAC)==KEYCODE_HOME`、`0x66` 可映射、`0x13C` 可映射、**`0x172` 必须不映射** | **通过** | `HomeKeyCrossLayerTest` 7 例。除逐条断言外，新增**跨层不变式**：三条 Home 路径映射出的 keyCode 必须都被默认策略拦截（防「映射对了但策略没拦」） |
| C3 | `RawEventFrame`：21B KEY / 3B STATE 往返、截断帧、未知帧类型、`uptime` 大端 i64 | **通过** | `RawEventFrameWireTest` 11 例。**字节级**断言（逐字节钉死布局与端序），截断 1..20 字节全部抛 `EOFException`，`Long.MIN_VALUE` 往返 |
| C4 | `EvdevDeviceScanner.parse()`：真实 `/proc` 片段 + 「KEY 位图高位字在前」坑 | **通过** | `EvdevBitmapOrientationTest` 9 例。**关键**：MuMu 真实位图是 9 个字，第 304 位落在正中（下标 4），正着数/倒着数下标相同 —— 工程师那组夹具**抓不到方向写反**。新增 5 字位图夹具（304 位只出现在第一个打印字），倒序实现必然判 false |
| C5 | `PassThroughEvent`：`deviceId == -1`、`source == SOURCE_GAMEPAD`、**不是 0** | **通过** | `PassThroughEventTest` 8 例，**Robolectric 真对象断言**（纯 JVM 下 `KeyEvent` 是桩，断言等于没断言）。实测 `build()` 产出的对象 `deviceId=-1`、`source=SOURCE_GAMEPAD`、`repeatCount=0`；并证明 10 参构造器传 0 时 `normalize()` 能纠正 |
| C6 | `GrabController` 硬约束：失败诚实 / 卡键补 UP 顺序 / 假独占防护 | **通过** | `GrabControllerTest` 14 例。含「补 UP 必须早于 ungrab」（调用序列断言）、「适配器失去独占后 `isGrabbing` 立刻 false」、五种 `GrabResult` 的原因文案 |

### 1.2 设备层（本轮实机执行，参数与工程师不同）

| # | 判据 | 结论 | 证据 |
|---|---|---|---|
| D1 | 映射键不回注：换个键和坐标复现（`BTN_EAST=305` → tap `(0.25,0.75)`） | **通过** | `logs/01-mapped-key.log`：`route=MAPPED keyCode=97 action=0/1 exclusive=true`；EchoPad 落点 **`180.0, 912.0`**（0.25×720 / 0.75×1216，精确命中）；注入延迟 p95 **3ms**、落地延迟 p95 **7ms**；焦点全程留在 EchoPad（未回桌面）。截图 `shots/01-mapped-landing.png` |
| D2 | 未映射键 + `passThrough=true` → `PASS_THROUGH`，系统真收到回注 | **部分通过（发现 P0 缺陷 D1）** | `BTN_MODE=316`：`route=PASS_THROUGH keyCode=110`，**恰好 2 条**事件，焦点变为 lawnchair → 回注确实被系统接受（证明 `deviceId=-1` 修复有效）。**但** `BTN_SOUTH=304` → **25,781 条** `route=PASS_THROUGH`（41s），复现 3s 内 **2,392 条** → 无限自激，见 §2 缺陷 D1 |
| D3 | 同配置 `passThrough=false` → `SWALLOWED`，不回桌面 | **通过** | `route=SWALLOWED keyCode=96`，仅 2 条事件，焦点留在 EchoPad |
| D4 | Home 两态（**两态都跑**） | **通过** | 开：`route=SWALLOWED keyCode=110`，焦点仍 EchoPad（不回桌面）；关：`route=PASS_THROUGH keyCode=110`，焦点变 lawnchair（回桌面）。⚠️ 只能用 `316(BTN_MODE)`，见 §4 |
| D5 | 异常退出后设备必须释放（`am force-stop`） | **通过** | force-stop 后：`ps` 无 `app_process`/App 进程；回注循环立即停止（3s 内 0 条）；独立 `getevent -lt /dev/input/event5` 重新读到 4 行事件；`sendevent 316` 能正常回桌面 → 设备未变砖 |
| D6 | 独占期间排他性：另起 `getevent` 读不到事件 | **通过** | 独占生效后 `getevent -lt /dev/input/event5` 输出 **0 行**，同一时刻 App 日志仍有 `route=MAPPED ... exclusive=true` → 只有 grab fd 能读 |
| D7 | 双触发诚实性（非 ACTIVE + 有绑定 → UI 必须告警） | **通过** | 强制 `DEVICE_NOT_FOUND`（见 §3 方法）：状态页显示 **红字**「未拦截」+「未拦截：设备不存在或已被移除（/dev/input/event5）」+ 红字「系统键仍会同时响应（可能回桌面）」。截图 `shots/03-failed-state.png`。双触发本身也实测复现：同一按键既注入触摸**点中桌面图标把 App 拉回前台**（`route=MAPPED keyCode=110 exclusive=false` → 焦点 launcher→MainActivity），系统侧也响应了 Home |
| D8 | 无拦截需求时绝不独占（G4） | **通过** | `mode=none` + `interceptHome=false` + 无绑定：日志「无需独占（策略没有可拦截的键），保持只读捕获」，`ps` 无 `app_process`，独立 `getevent` 读到 4 行；UI 显示「未独占 / 本方案无需独占（没有需要拦截的键）」（`shots/06-idle-no-need.png`） |
| D9 | `InterceptMode.ALL` 哨兵在 UI 上渲染为「全部按键」 | **通过** | UI 文本「被拦 **全部按键** · 已回注 0 次 · 已静音 0 次」（`shots/07-all-mode-sentinel.png`） |
| D10 | 缺陷 B 回归：`onResume` 不得拆掉正在生效的 grab | **通过** | 独占生效 → 返回主界面（触发 `refreshAsync`）→ 日志无「已解除独占」；随后按键仍为 `exclusive=true` |
| D11 | 工程师声称的「降级诚实：`DEVICE_NOT_FOUND`」 | **通过（用不同方法复现）** | 未改代码、未用 `event99`：把设备节点 `mv` 走再启动会话，`GrabController` 记 `独占失败 /dev/input/event5 → DEVICE_NOT_FOUND`，UI 红字告警（同 D7） |

### 1.3 工程卫生

| # | 判据 | 结论 | 证据 |
|---|---|---|---|
| H1 | 无 `TEMP`/`event99`/`TODO`/`FIXME` 临时残留 | **通过** | `grep -rnE "\bTEMP\b\|event99\|\bTODO\b\|\bFIXME\b\|\bXXX\b\|HACK" app/src protocol/src` → 无命中 |
| H2 | 无本机绝对路径（`D:/tools`、`/c/Users`）进库 | **通过** | 全仓 grep（排除 build/ 与 test-reports/）→ 无命中 |
| H3 | 无密钥 / token | **通过** | grep `api_key|bearer|password|secret|token` → 无命中 |
| H4 | `git status` 干净（提交前） | **通过** | 仅本次新增的 7 个测试文件与 `test-reports/t3/` 为 untracked |
| H5 | `:app:lintDebug` 无 Error（门禁⑤） | **通过** | `BUILD SUCCESSFUL`；报告统计 **Error 0 / Warning 8 / Information 4**，且 8 条 Warning 均为 T3 之前既有问题（manifest label、allowBackup、mipmap-anydpi-v26、4 条 `tier_*` 字符串未使用），无一条指向 T3 新代码 |

---

## 2. 新发现的缺陷

### D1（P0）PASS_THROUGH 回注形成无限自激循环 —— 手柄按键变「事件炸弹」

**现象**：`passThrough=true` 且独占生效时，按一次 `BTN_SOUTH`（evCode 304 → `KEYCODE_BUTTON_A`），App 会以约 **600 条/秒** 的速度无限回注同一个键，CPU 打满，直到 App 被杀。

**证据**：
- `logs/02-passthrough-loop.log`（已裁剪为首尾各若干行 + 统计头）：41 秒内 **25,781 条** `route=PASS_THROUGH keyCode=96 action=0/1 exclusive=true`
- 复现实验：单次 `sendevent` 后 3 秒内 **2,392 条**（两次实验均可复现，确定性）
- 反证：同一次按键在 `passThrough=false` 下只有 **2 条** `SWALLOWED`；`BTN_MODE`(110) 回注也只有 **2 条** → 循环由「注入」驱动，不是事件通道重复投递
- `am force-stop` 后循环立即停止 → 循环闭环在 App 进程内

**复现步骤**：
```bash
# 1) 写入方案：BTN_EAST(97) 绑 tap，interceptHome=true，passThrough=true（见 test-reports/t3/profiles-A.json）
adb shell "am force-stop icu.wldwz.gamepadmapper"
adb push test-reports/t3/profiles-A.json /sdcard/profiles.json
adb shell "su -c 'cp /sdcard/profiles.json /data/data/icu.wldwz.gamepadmapper/files/profiles.json; chown u0_a42:u0_a42 /data/data/icu.wldwz.gamepadmapper/files/profiles.json; chmod 660 /data/data/icu.wldwz.gamepadmapper/files/profiles.json'"
# 2) 启动并进入独占（打开回显板即自动 start）
adb shell "am start -n icu.wldwz.gamepadmapper/.ui.MainActivity"
adb shell "su -c 'am start -n icu.wldwz.gamepadmapper/.ui.EchoPadActivity'"
# 3) 按一次 BTN_SOUTH（未被映射、不在 Home 集合里）
adb shell "su -c 'sendevent /dev/input/event5 1 304 1; sendevent /dev/input/event5 0 0 0; sendevent /dev/input/event5 1 304 0; sendevent /dev/input/event5 0 0 0'"
adb logcat -d -s MappingSession:* | grep -c "route=PASS_THROUGH"   # → 数千条并持续增长
```

**判断的根因**：`MappingSession.passThrough()` 注入的 `KeyEvent`（`deviceId=-1`、`source=SOURCE_GAMEPAD`）被模拟器的输入层反射回被独占的虚拟手柄设备 `/dev/input/event5`，独占通道再读回 → 再次 `PASS_THROUGH` → 再注入，**没有任何自注入抑制（echo suppression）**。
`BTN_MODE` 不循环，是因为它被系统直接消费为 Home 动作，没有回到 evdev。

**涉及文件/行号**：
- `app/src/main/java/icu/wldwz/gamepadmapper/mapping/MappingSession.kt:278-288`（`passThrough()`，注入后仅 `recordPassThrough`，无抑制窗口）
- `app/src/main/java/icu/wldwz/gamepadmapper/intercept/GrabController.kt:128-130`（`recordPassThrough` 只记台账，不参与过滤）
- `app/src/main/java/icu/wldwz/gamepadmapper/permission/RootAdapter.kt`（事件通道回调直接把帧翻译成 `KeyEvent` 上抛，无时间戳/来源比对）

**建议方向**（由工程师定方案）：
1. 注入成功后对 `(keyCode, action)` 记一个 ~50–150ms 的抑制窗口，窗口内读到的同键事件直接丢弃（日志留痕，便于观测）；
2. 或把 helper 侧的事件 `uptime` 与注入时间戳比对，识别「自回环」；
3. 至少在 UI/README 标注「MuMu 上 PASS_THROUGH 对部分按键不可用」，避免验收误判。

> 这条同时说明工程师的 D2 结论「PASS_THROUGH 打回 lawnchair = 生效」是**不完整**的：回注确实生效，但对某些键会失控。当前版本不建议开 `passThrough=true` 上机。

### D2（低危）`PassThroughEvent` 的注释前提不成立，`normalize()` 不校验 `source`

**现象 1（文档级）**：`permission/ExclusiveGrab.kt:91-97` 注释称「`KeyEvent(action, keyCode)` 构造器把 `deviceId` 置 0」。
Robolectric（真实 AOSP 实现）实测：**2 参构造器的 `deviceId` 已经是 -1**（`VIRTUAL_KEYBOARD`），`source` 则不是 `SOURCE_GAMEPAD`。也就是说现场遇到的 `deviceId=0` 只能来自 10 参构造器里显式传 0。注释写错会让后人按错误前提去「修」`normalize`。
**现象 2（潜在风险）**：`normalize()` 只在 `deviceId != -1` 时重建事件；若事件 `deviceId` 已是 -1 但 `source` 是 `SOURCE_KEYBOARD`，会**原样透传**，风险 R5（部分 App 只认带 gamepad source 的按键）会在那种输入下复现。当前调用链（`build()` → AIDL → `normalize()`）不会产生这种输入，故判低危。

**涉及文件/行号**：`app/src/main/java/icu/wldwz/gamepadmapper/permission/ExclusiveGrab.kt:86-129`
**证据**：`PassThroughEventTest` 的 `two arg constructor already uses the virtual keyboard id but no gamepad source`、`normalize does not correct a wrong source when device id is already right`（后者刻意断言**当前行为**并注释说明，避免掩盖真正的回归）

### D3（文档）真值表第二行与实现不一致

`docs/t3-design.md:306-312` 写「被拦 + 未绑定 → `SWALLOWED`（任意独占态）」，实现（`InterceptRouter.kt:70-85`）收紧为「未独占时 `IGNORED`」。
**实现更诚实**（没独占就吃不掉键，标 `SWALLOWED` 会虚报静音数、UI 会骗人），因此判**实现正确、文档需修**，不作为缺陷计入源码。建议把设计文档该行改成两行（`exclusive=true → SWALLOWED` / `false → IGNORED`），与代码注释一致。

---

## 3. 验收方法说明（可复现）

- 全部设备实验用**自己生成的方案**（`test-reports/t3/profiles-*.json`），键位与坐标与工程师不同：工程师用 `BTN_MODE(316) → (0.5,0.5)`，本报告用 `BTN_EAST(305) → (0.25,0.75)`。
- 落点读数取自回显板 UI 语义树（`uiautomator dump`），不是看截图估读：`落点: 180.0, 912.0` = 0.25×720、0.75×1216。
- 降级态不用改生产代码：把 `/dev/input/event5` **重命名**（`mv`，保留 inode，可原样恢复）→ `open` 抛 ENOENT → `DEVICE_NOT_FOUND`；实验后已 `mv` 回并核对。
- 收尾已把设备方案恢复为工程师原配置（`profiles-restored-engineer.json`），并 `force-stop` 清掉 helper 进程。

### 本轮踩到的两个「测试方法」坑（供后续验收参考）

1. **`sendevent` 只能注入设备位图支持的键码**。`event5` 的 KEY 位图只含 `256-265 / 272 / 304-318`，所以 `158(KEY_BACK)`、`172(KEY_HOMEPAGE)`、`102(KEY_HOME)` 写进去会被内核 `input_inject_event` 静默丢弃（第一次尝试 `158` 无任何日志，就是这个原因，不是产品缺陷）。
2. **`BTN_SOUTH(304)` 在 MuMu 上无可见系统动作**，`BTN_MODE(316)` 才会回桌面。所以「未映射键回注生效」的可观测信号必须挑 `316`；而自激循环只会在 `304/305` 这类「系统不消费」的键上暴露。

---

## 4. 仍然无法在当前环境验证的项

| 项 | 原因 |
|---|---|
| `0xAC(KEY_HOMEPAGE)` / `0x66(KEY_HOME)` 的真实 evdev 上报 | MuMu 虚拟手柄 `event5` 的 KEY 位图不含 172/102，`sendevent` 会被内核丢弃，无法构造该输入。Home 两态只能用 `316(BTN_MODE)` 验证；`0xAC` 的映射正确性由 `HomeKeyCrossLayerTest` 单测覆盖（跨层不变式：映射出的 keyCode 必须被默认策略拦截） |
| 真机 GameSir X5 Lite 的实际 HID 上报码（R8） | 无真机 |
| Shizuku 档位全链路（含 SELinux 是否允许 shell 对 `/dev/input` 做 ioctl，R3） | MuMu 只有 root，无 Shizuku |
| 无障碍档位（`KeyConsumer`）的端到端「未映射键保持系统原行为」 | MuMu 上 root 优先，不修改生产代码无法强制走 a11y 档位；该分支仅有 `InterceptRouter` 层面的单测（`route==MAPPED/SWALLOWED` 才消费） |
| 真机延迟是否仍满足 p95 < 20ms | 无真机；MuMu 上注入 p95 3ms / 落地 p95 7ms |
| D1 自激循环在**真机**上是否同样发生 | 无真机。当前判断是模拟器输入层反射所致，但**代码层没有任何自注入抑制**，这是客观缺口 |

---

## 5. 测试与门禁结果

| 项 | 结果 |
|---|---|
| `:protocol:test` | **52 / 52 通过**（未改动，回归无破坏） |
| `:app:testDebugUnitTest` | **159 / 159 通过**（基线 93 + 本轮新增 **66**），0 跳过 |
| 新增测试文件 | `InterceptRouteMatrixTest`(8)、`GrabControllerTest`(14)、`InterceptKeyCountTest`(9)、`RawEventFrameWireTest`(11)、`EvdevBitmapOrientationTest`(9)、`HomeKeyCrossLayerTest`(7)、`PassThroughEventTest`(8) |
| 合计 | **211 个单测，211 通过，通过率 100%** |
| `:app:lintDebug` | **BUILD SUCCESSFUL**，Error **0**，Warning 8（均为 T3 之前既有），Information 4 |
| `:app:assembleDebug` | 通过（本轮未改生产代码，产物与 `53edd81` 一致） |

> 新增测试全部是**真断言**：没有放宽断言、没有 `assertTrue(true)`、没有跳过。Robolectric 那 8 条是唯一能在 CI 里守住「回注 deviceId=-1 / source=GAMEPAD」的地方（纯 JVM 下 `KeyEvent` 是桩，断言恒真）。

---

## 6. 证据文件索引

```
test-reports/t3/
├── QA-REPORT.md                       # 本文件
├── profiles-A.json                    # BTN_EAST→(0.25,0.75)，interceptHome=true，passThrough=true
├── profiles-B.json                    # 同上但 passThrough=false
├── profiles-C.json                    # 同上但 interceptHome=false
├── profiles-D.json / D2.json          # Home(110) 绑定 tap；D2 用桌面图标坐标做「触摸真的落地」证据
├── profiles-E.json                    # mode=none + 不拦 Home（零副作用用例）
├── profiles-F.json                    # mode=all（-1 哨兵用例）
├── profiles-restored-engineer.json    # 实验后恢复的工程师原配置
├── logs/
│   ├── 01-mapped-key.log              # 映射键 route=MAPPED + 不回桌面
│   └── 02-passthrough-loop.log        # 回注自激循环 25,781 条（P0 证据，已裁剪）
└── shots/
    ├── 01-mapped-landing.png          # 落点 180.0, 912.0 + 延迟分位数
    ├── 03-failed-state.png            # FAILED 态红字告警（未拦截 + 系统键仍会同时响应）
    ├── 04-double-trigger-launcher.png # 双触发：系统侧回桌面
    ├── 05-double-trigger-touch.png    # 双触发：触摸侧点中桌面图标
    ├── 06-idle-no-need.png            # IDLE「本方案无需独占」
    └── 07-all-mode-sentinel.png       # ALL 模式「被拦 全部按键」
```
