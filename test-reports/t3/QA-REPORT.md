# T3 按键冲突拦截与重定向 —— QA 独立验收报告

- 验收对象：commit `53edd81`（T03 拦截路由 + 回注编排、T04 无障碍消费修正 + 拦截 UI），前一提交 `e1834b1`
- 本次验收产出：commit `14ee0fc`（66 个新测试 + 证据）与 `b9b10c9`（日志证据补入）
- 验收人：QA（严过关），独立复核，**不采信工程师结论**
- 环境：MuMu 模拟器（Android 12 / x86_64 / root，`127.0.0.1:7555`），屏幕 720×1280（应用 `displayMetrics` = 720×1216）
- 设备手柄节点：`/dev/input/event5`（`Xiaomi Joystick`）
- 结论：**26 条判据中 25 条通过、1 条部分通过（牵出 P0 缺陷 D1）；另 4 项本环境无法验证**
- **第二轮（P0 修复回归，针对 `fcd8519`）**：6 条判据全部通过，D1 已修复（25,781 → 4 条/10s，CPU 0%）；
  另记录一条**观察 D4（P2，用户可见影响未证实）**：回环回声仍有一次 DOWN 逃逸注入，序列不对称；详见文末「第二轮」章节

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

---

# 第二轮：P0 修复回归（commit `fcd8519`）

> 工程师针对 D1 新增 `intercept/PassThroughGuard.kt`（闸 1 同键同动作 30ms 抑制窗口、闸 2 单键 20/s + 全局 100/s 速率兜底），
> 并修了 D2（`normalize` 同时校验 source）、D3（真值表文档）。本轮**只验修复面**，不重跑第一轮 26 条。
> 方案仍用 `test-reports/t3/profiles-A.json`（`BTN_EAST(97)→tap(0.25,0.75)`，`interceptHome=true`，`passThrough=true`），
> 被测键 `BTN_SOUTH=304`（未绑定、不在 Home 集合 → `PASS_THROUGH`）。

## R0. 结论表

| # | 判据 | 结论 | 实测数字 / 证据 |
|---|---|---|---|
| R1 | **抑制窗口不吃正常连按**（同键连按 5 次，间隔 100–150ms） | **通过** | 5 次物理按键的 DOWN/UP **全部注入**，时间线 5 组 DOWN/UP、同向间隔 **140–150ms**；`route=PASS_THROUGH` 25 条 / 5 次按键（含回声），`已回注 15 次`（10 物理 + 5 回声 DOWN）；`logs/06-burst-140ms.log` |
| R1a | `suppressedEchoCount` 不该随连按暴涨 | **通过（口径需说明）** | 10 次抑制 / 5 次按键 ≈ 2 次/按键，且抑制对象都是**回声**（紧跟物理事件 1–18ms 到达），物理事件一条都没被抑制 |
| R2 | 正常操作不触发速率兜底 | **通过** | `已抑制回环 10 次 · **限流 0 次**`（连按全程）；两次连按实验（120ms 脚本 / 140ms 脚本）限流均为 0 |
| R3 | **D1 原缺陷用原参数复现** | **通过（已修复）** | 单次 304 → 10 秒内 `route=PASS_THROUGH` **4 条**（第一轮同路径 25,781 条），再等 20 秒仍 **4 条**（无慢速泄漏），App/helper CPU **0.0%**；`logs/04-single-press-and-forcestop.log` |
| R4 | D2 修复语义是否正确 / 是否「改测试迁就代码」 | **通过** | 语义正确（见 R4 说明）；另加**独立契约测试** `PassThroughNormalizeContractTest`（5 例）交叉验证，不依赖被改写的用例 |
| R5 | 设备未变砖 | **通过** | `force-stop` → 等 8s → 无残留 `app_process` → 单次 `sendevent 316` → **Lawnchair**（未触发 10s 去抖问题） |
| R6 | 全量测试 + lint | **通过** | `:protocol:test` **52** + `:app:testDebugUnitTest` **186** = **238 全绿**（工程师报 226 = 52+174，本轮 QA 追加 12 个后为 238）；`:app:lintDebug` **0 Error** / 8 Warning / 4 Info（与修复前同一批既有告警） |

## R1/R2. 连按实验细节（团队最关心的数字）

设备侧每次 `sendevent` 都要 fork 一个进程（实测 ~40ms），直接用 `sendevent` 连按只能做到 ~500ms 间隔。
为真正打到 100–150ms，改用**单进程写 24 字节 `input_event`**（`cat down.bin syn.bin > /dev/input/event5`，x86_64 结构体 = 24 字节，已实测 16 字节会被 EINVAL 拒绝）：

```bash
# 5 次连按，DOWN→UP 约 70ms，同向间隔约 140–150ms
adb shell "su -c 'for i in 1 2 3 4 5; do \
  cat /data/local/tmp/down24.bin /data/local/tmp/syn24.bin > /dev/input/event5; usleep 30000; \
  cat /data/local/tmp/up24.bin   /data/local/tmp/syn24.bin > /dev/input/event5; usleep 30000; done'"
```

实测时间线（`logs/06-burst-140ms.log`，节选，`action=0` 为 DOWN、`action=1` 为 UP）：

```
50.228 action=0        ← 第 1 次物理 DOWN（注入）
50.229 action=0 ×5     ← 回声 DOWN 突发，其中 5 条被抑制（isDown=true）
50.310 action=1        ← 物理 UP（注入）
50.323 action=0        ← 回声 DOWN（注入，因距上次 DOWN 已 94ms > 30ms）
50.323 action=1 SUPPRESSED isDown=false
50.378 action=0        ← 第 2 次物理 DOWN（注入）
…（第 3/4/5 次同样，间隔 153/153/160ms）
```

**结论**：物理按键 10/10 全部注入，抑制窗口**没有**吃掉连按；速率兜底**没有**误触发。
另记录一条观察（D4，见下）：回声仍有一次 DOWN 逃逸注入，序列不对称（**未证实用户可见影响**）。

## R4. D2 的测试改写是否合理

工程师把我上一轮那条「断言旧行为」的用例改成了 `normalize rebuilds a keyboard sourced event even when device id is right`。判断：**合理，不是迁就代码**。

1. **语义上确实该重建**：`PassThroughEvent.build` 是回注事件的唯一合法构造入口，固定给出 `deviceId=-1 + SOURCE_GAMEPAD`；source 错等于「注入成功但 App 不认」（风险 R5），与 deviceId=0 是同一类静默失效。重建只丢合成时间戳，而回注事件本来就是每次新建，无信息损失。
2. **新断言更强，且能挡住回退**：`assertNotSame` + `assertEquals(SOURCE_GAMEPAD)`；若把 `normalize` 改回「只校验 deviceId」，该用例立刻变红。
3. **不是唯一防线**：本轮另加 `PassThroughNormalizeContractTest`（Robolectric，5 例）独立钉住 `(deviceId, source)` 四种组合的期望行为，不依赖被改写的用例。
4. 无障碍路径不受影响：`AccessibilityAdapter.injectKeyEvent` 把 keyCode 翻成 GLOBAL_ACTION，不经过 `normalize()`；`normalize` 唯一调用点是 `InputInjectorService`（Shizuku/AIDL 路径）。

## 新发现缺陷

### D4（P2，观察；用户可见影响**未证实**）回环回声仍有一次 DOWN 逃逸注入，注入序列不对称

**事实（可复现）**：`passThrough=true` 时，每按一次未绑定键，App 注入的序列是
`DOWN(物理) → UP(物理) → DOWN(回声) → UP(回声，被抑制)` —— 末尾是一个**没有配对 UP 的 DOWN**。

- 计数：5 次连按 → `已回注 15 次`（10 物理 + 5 回声 DOWN）、`已抑制回环 10 次`、`限流 0 次`
- App 侧台账：停止监听时打印 `ungrab 前补发 1 个回注键 UP（防卡键）`（`logs/05`、`logs/07`），
  说明兜底逻辑认为有 1 个键仍按住 —— 这是**兜底在正常工作**，不是缺陷本身

**为什么把等级降为 P2 并标注「未证实」**：
- 我最初用 `dumpsys input` 看到 `KeyDowns: 1 keys currently down` 并据此判「系统侧卡键」。
  **复查后该证据无效**：`KeyDowns` 属于 InputReader 侧 mapper，而 `injectInputEvent` 绕开 InputReader；
  实测单次按键/5 次连按后，所有 mapper 的 `KeyDowns` 均为 **0**。
- 那一次的 `1 keys down` 是我自己做实验的污染：为验证「16/24 字节结构体」我在**没有 grab** 的情况下
  用 raw write 写过一个只有 DOWN 没有 UP 的 `BTN_SOUTH`，系统（joystick mapper）如实记下了它，
  补一个 UP 后归零 —— 与产品无关。**此处更正第一版结论，避免误伤。**
- 目前无法证明聚焦 App 会因此看到「持续按住」（`dumpsys` 不暴露 dispatcher 侧按键状态，本机也没有按键监听 App）。

**仍然建议修**（成本低、语义更干净，且**不需要放大 30ms 窗口**）：
- 方案 A：抑制判据改为**按 key 的最近一次注入时刻**（不分 action）。回声 DOWN 会与 1–18ms 前的物理 UP 比较 → 被抑制。
  安全性：要误伤必须在 30ms 内完成 `DOWN→UP→DOWN`（33Hz），人类不可能。
- 方案 B：每次成功注入后对该 key 置一个**一次性 echo token**，下一个同键事件无论 action 都视为回声。

### D5（P3，观察）会话计数与护栏计数作用域不一致

`SessionState.eventCount` / `passedThroughCount` 在 `start()` 时**不重置**，而 `PassThroughGuard.reset()` 会重置抑制/限流计数。
结果 UI 上出现「已回注 33 次 · 已抑制回环 10 次」这种**两个口径不同**的并列数字（33 跨两轮会话、10 只算本轮）。建议 `start()` 里一并清零会话计数。

## 本轮证据文件

```
test-reports/t3/logs/
├── 03-burst5.log                    # 连按 5 次（sendevent 版，间隔约 500ms）
├── 04-single-press-and-forcestop.log# 单次按键 10s/30s 计数（4 条）+ force-stop
├── 05-stuck-key-flush.log           # 停止监听补发 1 个 UP（卡键证据）
├── 06-burst-140ms.log               # 连按 5 次（140–150ms，团队最关心那组）
└── 07-stuck-key-flush.log           # 140ms 连按后的卡键补发证据
test-reports/t3/shots/
└── 08-burst5-counters.png           # UI：已回注 18 次 · 已抑制回环 6 次 · 限流 0 次
```
