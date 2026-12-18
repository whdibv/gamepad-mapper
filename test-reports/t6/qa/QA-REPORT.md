# T6 QA 独立验收报告

- 验收对象: commit `ed7997b`（feat(T6): 补齐映射方案编辑与持久化闭环；parent `47d1713`）
- **D1 修复复验**: 工程师修复 `withAction` 防退化预填（`ProfileEdit.kt` 候选终点顺延），QA 同步更新 `ProfileEditBoundaryTest` 断言并新增候选起点枚举用例；`--rerun-tasks` 复验 **app 339 + protocol 141 = 480 例 0 失败**、lint 0 Error / 14 Warning。详见 §2 D1 与 `test-and-lint-summary-d1fix.txt`（修复与复验改动尚未提交，由工程师统一提交）
- 验收人: software-qa-engineer（Edward），独立复核，未照抄工程师结论
- 日期: 2026-12-18
- 环境: 本机无在线设备（`adb devices` 空；`127.0.0.1:7555` / `192.168.0.105:5555` / `192.168.0.106:5555` 均 Connection refused）；JDK 17 + Gradle + Robolectric（sdk 34）纯 JVM/单测验证
- 证据目录: `test-reports/t6/qa/`（`wiring-and-diff.txt` / `hygiene.txt` / `test-and-lint-summary.txt` / `gradle-rerun.log` / `device-check.txt`）

## 0. 前置核对

| 项 | 结果 | 证据 |
|---|---|---|
| HEAD = `ed7997b`，工作区干净（验收开始时仅有本次 QA 未跟踪产物） | ✅ | `wiring-and-diff.txt` §git status |
| `git show --stat ed7997b` = 6 文件 +947 / −77，与工程师口径一致 | ✅ | `wiring-and-diff.txt` §git show --stat；实际改动文件仅 CHANGELOG/README/ProfileEdit.kt/ProfilesScreen.kt/ProfileEditTest.kt/ProfilePersistenceTest.kt |
| 工程师声称「app 286 + protocol 141 = 427」 | ✅ 复核一致 | 验收开始前已有 XML（工程师 12-18 21:53 运行产物）：app 29 类 286 例、protocol 13 类 141 例、0 失败；首轮 `--rerun-tasks` 重跑 335 + 141（含 QA 新增 49 例）；D1 修复后再次 `--rerun-tasks` 重跑 **339 + 141 = 480**（QA 新增 50 例 + 工程师 D1 修复新增 3 例） |
| 工程师声称 `ProfileEditTest` 23 例 / `ProfilePersistenceTest` 3 例 | ✅ 实测 23 / 3，全绿 | `test-and-lint-summary.txt` |

## 1. 逐条判据结论

### P0-1 纯逻辑边界（新增 `ProfileEditBoundaryTest`，40 例，独立于工程师用例）

| # | 判据 | 结论 | 实测 / 证据（测试名） |
|---|---|---|---|
| 1.1 | `normalizeProfileName` 空串 / 纯空格 / 全角空格 `　` / 混合空白 → null | ✅ PASS | `normalizeProfileName treats every blank-only input as null`（含 `\u3000`、`\u00A0` NBSP、`\t\n\r` 混合） |
| 1.2 | 首尾去空白、中间空白保留 | ✅ PASS | `... trims mixed edges and preserves inner whitespace`（`" \t\u3000A  B\u3000\n\r "` → `"A  B"`；内部全角空格保留） |
| 1.3 | 超长名（1000 字符） | ✅ PASS（原样不截断，无崩溃） | `... keeps 1000 char names as is without truncation`。需求未规定长度上限 → 记观察项 O3，非缺陷 |
| 1.4 | 零宽空格 `\u200B` 仅含该字符的名字 | ⚠️ 记录现状（低危） | `... keeps zero width space as content (documented limitation)`：`trim()` 不去 Cf 类字符 → 视觉空名可通过。见观察项 O1 |
| 1.5 | `newProfileId`：`profile-123` + `profile-123-2` 已占用 → `-3` | ✅ PASS | `newProfileId skips base and consecutive suffixed collisions` |
| 1.6 | 空档回填：有 `-3` 无 `-2` → `-2`；只有 `-2` 无 base → base | ✅ PASS | `... fills the first free suffix gap`、`... returns base when only suffixed ids exist` |
| 1.7 | 极端 `existingIds` 是否无限循环 | ✅ PASS（不会） | `... walks past a huge occupied suffix block without looping forever`：base + `-2..-10000` 全占用 → 返回 `profile-7-10001`，实测 <1s（断言 <1000ms）。`n` 单调递增、集合有限 → 数学上必终止 |
| 1.8 | 同毫秒批量生成不重复 | ✅ PASS | `... never repeats across 2000 creations within one millisecond`：2000 个 id 全唯一（含 `-2`…`-2000`） |
| 1.9 | `validate`：NaN / ±Infinity / `1e39` / `-1e39` | ✅ PASS（全部 Invalid） | `validate rejects NaN and infinities in start coordinates`、`... swipe end point ... rejects NaN infinity` |
| 1.10 | 负坐标 / `1.0001` / 越界；端点 0、1 合法 | ✅ PASS | `validate rejects out of range start coordinates including 1 point 0001`（`1.0001`、`-0.0001`、`2`、`-1` 全 Invalid；`0`/`1`/`0.999999` Valid） |
| 1.11 | 科学计数法 `1e-4` / `1.0E-4` / `5E-1` | ✅ PASS | `validate accepts scientific notation for coordinates`：解析为 `1.0E-4f`/`0.5f` 精确相等；`1.5e0`、`1.0001e0` 仍被拦 |
| 1.12 | 空串 / 乱码 / 逗号小数 `0,5` / `0.5x` | ✅ PASS（Invalid） | `validate rejects empty garbage and comma decimal coordinate text`；数字两侧空白可解析（`validate trims whitespace around numeric coordinate input`） |
| 1.13 | `holdMs`：0、60000 合法；−1、60001、1.5、1e3、溢出 Long、空串非法 | ✅ PASS | `validate enforces holdMs boundaries 0 and 60000 inclusive` |
| 1.14 | `durationMs`：1、60000 合法；0、−1、60001、2.0、2e2 非法 | ✅ PASS | `validate enforces durationMs boundaries 1 and 60000 inclusive` |
| 1.15 | TAP/HOLD 时终点输入被忽略并回填起点 | ✅ PASS | `validate ignores garbage end point text for tap and hold`（x2=`abc`、y2=`NaN` 仍 Valid 且 x2==x） |
| 1.16 | `withAction` TAP→SWIPE 且 x2==x → 预填 0.80/0.50 | ✅ PASS | `withAction tap to swipe prefills non degenerate end point when equal to start`；数值比较而非文本比较：`... compares points numerically not textually`（`0.5` vs `0.50` 判重合） |
| 1.17 | `withAction` 保留已有非退化终点；幂等；起点不可解析不预填 | ✅ PASS | `... keeps a non degenerate end point`、`... is idempotent`、`... does not prefill when start text is not numeric` |
| 1.18 | SWIPE→TAP / →HOLD：x2/y2 是否回填为起点 | ✅ PASS（`withAction` 草稿文本不动，`validate` 时回填为起点） | `withAction swipe to tap leaves draft text but validate collapses end point to start`、`... to hold leaves draft end point untouched and validate fills it with start` |
| 1.19 | 起点恰好 = 默认终点 (0.80, 0.50) 时 TAP→SWIPE 的预填 | ✅ PASS（D1 修复后复验） | `withAction to swipe prefills non-degenerate end when start equals default end point`：预填 x2="0.80"、y2="0.20"（≠起点），可校验通过；`withAction to swipe never prefills an end point equal to the start across candidate starts`：12 个起点（4 个候选终点自身、0/1 边界、文本精度变体）预填结果均不与起点重合且在 0..1；其余起点仍预填 0.80/0.50（`withAction tap to swipe prefills non degenerate end point when equal to start`） |
| 1.20 | `putBinding` 同键只改坐标：不误删、数量不变 | ✅ PASS | `putBinding with same original key updates in place without changing count` |
| 1.21 | `putBinding` 改到被占用键：数量 −1、旧键移除、占用者被覆盖、无重复 | ✅ PASS | `... changing to an occupied key replaces the occupant and drops count by one`（2→1，`find(96)==null`，`find(97)==edited`，`mappedKeys()=={97}`）；`... never leaves duplicate key codes`（5 种组合） |
| 1.22 | `putBinding` 边界：旧键不存在（+1）、历史重复键去重、保留 id/name/intercept/pauseOnScreenOff、null 即 upsert | ✅ PASS | `... with a missing original key simply adds`、`... deduplicates legacy duplicate key codes on edit`、`... preserves profile identity policy and pause flag`、`... with null original key behaves as plain upsert` |
| 1.23 | `MappingProfile.upsert` / `remove` 既有语义不回归 | ✅ PASS | `upsert replaces same key and appends the replacement at the end`（[96,97] → [97,96]）、`upsert appends a brand new key and does not mutate the original`、`remove deletes all bindings with the key and is a no-op when absent`、`upsert on empty profile starts a list and mappedKeys mirrors keys`（含重复键去重 / find 取第一条） |

### P0-2 持久化闭环（新增 `ProfilePersistenceBoundaryTest`，10 例，Robolectric 真实 filesDir + 真实 ProfileStore）

| # | 判据 | 结论 | 实测 / 证据（测试名） |
|---|---|---|---|
| 2.1 | 含 SWIPE 全字段（x2/y2/durationMs/holdMs）+ intercept 全字段 + pauseOnScreenOff=false 的 bundle → 新 ProfileStore 实例读回逐字段相等、activeId 正确 | ✅ PASS | `full field bundle survives a fresh ProfileStore instance`：`assertEquals(saved, loaded)` 整包数据类相等；`p2` 为 activeId；JSON 原文含 `"x2" "y2" "durationMs" "holdMs" "extraKeys" "pauseOnScreenOff": false "interceptHome": false "passThrough": false`；无 `.tmp` 残留 |
| 2.2 | 激活切换后重启仍保持 activeId；activate 不存在 id 不改 | ✅ PASS | `activating another profile then restarting keeps the new active id`（首次保存自动生效 `a` → activate `b` → 新实例读回 `b`；`ghost` 无效） |
| 2.3 | 旧 JSON（无 pauseOnScreenOff / intercept / x2 / y2 / holdMs / durationMs）解析出默认值 | ✅ PASS | `legacy json without t3 t5 t6 fields decodes with documented defaults`：x2/y2 回填起点（tap: 0.25/0.75；swipe: 0.1/0.2）、holdMs=50、durationMs=200、`intercept == InterceptPolicy()`（mode MAPPED / interceptHome=true / passThrough=true / extraKeys=[]）、pauseOnScreenOff=true；读旧文件后保存改名再读回不丢字段 |
| 2.4 | 半截 intercept / 未来未知字段 | ✅ PASS | `partially specified intercept falls back per field defaults`（`{"mode":"all"}` → 其余逐字段默认）；`unknown future fields are ignored instead of failing the whole file` |
| 2.5 | 损坏 JSON 回落空方案 + `.bad` 备份，不崩 | ✅ PASS | `corrupted json falls back to empty bundle and keeps a bad backup`：profiles 空、activeId null、`profiles-qa-*.json.bad` 存在且内容 == 损坏原文；之后仍可正常保存并读回。另有 `structurally wrong json also falls back without crashing`（`profiles:"oops"`）、`empty file falls back to empty bundle` |
| 2.6 | UI 与 MappingSession 共用同一 ProfileStore 实例 | ✅ PASS（grep 复核） | `wiring-and-diff.txt`：main 源码中 `ProfileStore(` 仅 `GamepadMapperApp.kt:67` 一处构造；`MappingSession(... profileStore = profileStore)`（:79）；`MainActivity.kt:42 store = app.profileStore` → `MainScreen` → `ProfilesScreen(store, session, …)`（:108）；`MappingForegroundService.kt:252 app.profileStore.load()`；`MappingSession` 构造点也仅 `GamepadMapperApp.kt:78` 一处 |
| 2.7 | `MappingSession.onProfileChanged()` 后 profileName / bindingCount 更新 | ✅ PASS | `session state follows add edit rename activate delete on the shared store`：新增(甲,1) → 加绑定(1→2, currentBinding(97)==b2) → 重命名(乙) → 新增第二套不抢 active → activate(丙,1) → 删除生效方案回落(乙,2) → 删光(null,0) |
| 2.8 | 「下次启动生效」在会话层成立 | ✅ PASS | `fresh session on a fresh store after restart sees the persisted active profile`：新 store + 新 session → profileName=重启后生效、bindingCount=1、`currentBinding(96)==swipe` |

### P1-3 界面 / 回归（无设备：静态审查 + 全量测试 + lint）

| # | 判据 | 结论 | 实测 / 证据 |
|---|---|---|---|
| 3.1 | `MainActivity` 三 Tab 仍存在且可达 | ✅ PASS（代码审查） | `MainActivity.kt:69-73` `Tab { STATUS, PROFILES, CROSSFIRE }`；`NavigationBar` 遍历 `Tab.entries`；`when(tab)` 三分支 `StatusScreen` / `ProfilesScreen(store, session, …)` / `CrossfireScreen` 全部存在（`wiring-and-diff.txt` §MainActivity tabs） |
| 3.2 | `StatusScreen` 权限档位徽标未被改坏 | ✅ PASS | `git diff --name-only 47d1713 ed7997b -- StatusScreen.kt` = 0 行（文件未动）；徽标代码仍在 `StatusScreen.kt:83-87`（`AssistChip { Text(tier.label) }`） |
| 3.3 | 全量测试（`--rerun-tasks` 强制重跑） | ✅ PASS | 首轮 `gradle-rerun.log`：BUILD SUCCESSFUL in 2m 39s，**app 31 类 335 例 + protocol 13 类 141 例 = 476 例，0 失败 0 错误 0 跳过**（335 = 工程师 286 + QA 新增 49）；**D1 修复后** `gradle-rerun-d1fix.log`：BUILD SUCCESSFUL in 2m 17s，**app 31 类 339 例 + protocol 13 类 141 例 = 480 例，0 失败 0 错误 0 跳过**（339 = 工程师 286 + 3 D1 新例 + QA 50；`ProfileEditBoundaryTest` 40、`ProfileEditTest` 26、`ProfilePersistenceBoundaryTest` 10、`ProfilePersistenceTest` 3） |
| 3.4 | lint（`--rerun-tasks`） | ✅ PASS | `lint-results-debug.xml`：**0 Error，14 Warning，3 Information**；14 Warning 全部落在未改动文件（StatusOverlay.kt ×7、AndroidManifest.xml ×2、strings.xml ×4、ic_launcher.xml ×1），**新增/修改的 ProfileEdit.kt / ProfilesScreen.kt 0 条**；与工程师口径一致 |
| 3.5 | `ProfilesScreen` 新增代码逻辑审查（对话框状态重置等） | ✅ PASS（逐项核对） | ① 绑定编辑器：`onDismiss → editing=null`、`onSave → editing=null`（:134/:138）；「加入/保存修改」后 `resetForm()` 清 `editingKey`/`draft`/`error`（:371-375, :564-565）；移除正在编辑的绑定会 `resetForm()`（:417-419）；② 重命名：空名置 `error` 且不调 `onSave`（对话框不关、不落盘），`onValueChange` 清 error（:273-276, :299-306）；重名仅提示不拦（:264, :282-288）；成功/取消都 `renaming=null`（:159/:163）；③ 删除：点「删除方案」只置 `deleting`（不落盘），确认才 `deleteProfile`，取消 `deleting=null`（:126, :168-178）；④ 策略对话框 `editingPolicy=null` 两条路径齐全（:146/:150）；⑤ 所有 7 处写操作后都调了 `session.onProfileChanged()`（:97/114/123/137/149/162/174）；⑥ 对话框 `remember` 依赖 `?.let` 离开组合后重置，无跨方案串状态路径（对话框模态，无法在打开时切到另一方案）。未发现逻辑 bug |
| 3.6 | 三入口可达 / 徽标 / 对话框真机交互 | ⛔ 未验证（无设备） | 见 §4 |

### P1-4 工程卫生

| # | 判据 | 结论 | 证据 |
|---|---|---|---|
| 4.1 | `git status` 干净 | ✅ PASS | 提交后 `git status --porcelain` 为空（验收产物已随 QA commit 入库） |
| 4.2 | 无 TEMP / 调试残留 | ✅ PASS | `hygiene.txt`：新文件无 `println`/`System.out`；全仓 grep 仅命中既有代码（`RootInjectorMain.kt:450` CLI 的 stderr 输出、`CrossfireLink.kt` 既有 TODO），均不在 `ed7997b` 改动范围内 |
| 4.3 | 无本机绝对路径 / 密钥入库 | ✅ PASS | `hygiene.txt`：`app/src/main`、`protocol/src/main` 对 `C:\`、`D:\`、`/Users/`、`/home/`、`192.168.0.`、token/secret 等 grep 0 命中；`ed7997b` 的 6 个改动文件亦无 |
| 4.4 | `git show --stat ed7997b` 与工程师口径一致 | ✅ PASS | 6 files changed, 947 insertions(+), 77 deletions(-) |

## 2. 新发现缺陷 / 观察项

**无阻塞验收的缺陷。** 以下为独立发现，供知悉（D1 已在验收后修复并复验通过；O1–O4 为观察项，未改）：

| 编号 | 级别 | 位置 | 现象 | 复现 | 根因判断 / 处置 |
|---|---|---|---|---|---|
| D1 | 低（不阻塞）→ **已修复复验通过** | `app/src/main/java/icu/wldwz/gamepadmapper/mapping/ProfileEdit.kt`（`withAction`，修复后 :101-138） | 原：起点恰为 (0.80, 0.50) 时预填的 `DEFAULT_X2/DEFAULT_Y2` 正好等于起点 → 滑动仍退化。**修复后**：候选终点顺序 `0.80/0.50 → 0.80/0.20 → 0.20/0.50 → 0.50/0.20` 取第一个与起点不重合的；起点=(0.80,0.50) 时预填 `0.80/0.20`；其它起点行为不变（仍 0.80/0.50） | 原复现：`BindingDraft(TAP, x="0.80", y="0.50", x2="0.80", y2="0.50").withAction(SWIPE)` → 旧 `0.80/0.50`；新 `0.80/0.20`。QA 复验：`withAction to swipe prefills non-degenerate end when start equals default end point` + `withAction to swipe never prefills an end point equal to the start across candidate starts`（12 起点枚举）全绿；工程师新增 3 例（`ProfileEditTest` 23→26）亦全绿；其余 withAction 用例无回归 | 根因：预填值为固定常量未校验与起点关系。修法：4 个互异候选点，任意起点至多与其一重合 → 必选到非退化终点（代码审查确认 `firstOrNull` + `?: first()` 兜底不可达但无害） |
| O1 | 观察（极低） | `ProfileEdit.kt:28`（`normalizeProfileName`） | 仅含 U+200B 零宽空格的名字能通过非空校验（视觉上是空名） | `normalizeProfileName("\u200B")` → `"\u200B"`（非 null） | `String.trim()` 只去 Unicode 空白（Zs 等），零宽空格属 Cf 格式字符。需求措辞「去首尾空白」不覆盖该字符；如要更严可额外剔除 `\u200B\uFEFF` |
| O2 | 观察（UX） | `ProfileEdit.kt:157-160` | `durationMs` 对 TAP/HOLD 也强制校验（字段始终显示、默认 200），清空后保存会报「滑动时长 durationMs …」——提示文案对非滑动动作略拗口 | `BindingDraft(action=TAP, durationMs="").validate()` → Invalid("滑动时长 durationMs 必须是 1 到 60000 之间的整数") | 有意统一校验（工程师声明 durationMs ∈ 1..60000）；仅文案可优化 |
| O3 | 观察 | `ProfileEdit.kt:28` | 方案名无长度上限，1000 字符原样接受 | `normalizeProfileName("名".repeat(1000))` 长度 1000 | 需求未规定上限；单行输入框 + JSON 落盘均不崩。可不处理 |
| O4 | 观察（纯视觉） | `ProfilesScreen.kt:264` | 重名提示把用户输入（已 trim）与 `otherNames` 原始名比较；若历史方案名带首尾空白，提示不会亮（仍允许保存） | 构造 otherNames=["甲 "] 输入「甲」→ duplicate=false | 新 UI 保存的名单已 trim，仅历史脏数据可能触发；不影响保存语义 |

## 3. 测试资产

- 新增 `app/src/test/java/icu/wldwz/gamepadmapper/mapping/ProfileEditBoundaryTest.kt`（40 例，纯 JVM；含 D1 修复后的 2 条复验用例）
- 新增 `app/src/test/java/icu/wldwz/gamepadmapper/mapping/ProfilePersistenceBoundaryTest.kt`（10 例，Robolectric sdk 34，真实 filesDir + 真实 ProfileStore + 真实 PermissionManager/MappingSession）
- D1 修复：工程师改 `ProfileEdit.kt`（候选终点顺延）并新增 3 例（`ProfileEditTest` 23→26）；QA 同步更新 `ProfileEditBoundaryTest` 的 D1 断言（不再钉退化行为）并加 1 条 12 起点枚举用例；生产代码除该修复外零改动
- 证据：`test-reports/t6/qa/` — `QA-REPORT.md`（本文件）、`wiring-and-diff.txt`、`hygiene.txt`、`test-and-lint-summary.txt`（首轮）、`test-and-lint-summary-d1fix.txt`（D1 复验）、`gradle-rerun.log`、`gradle-rerun-d1fix.log`、`device-check.txt`

## 4. 本环境无法验证的项（设备侧离线）

| 项 | 原因 | 建议补验方式 |
|---|---|---|
| 三入口实机切换与 Material3 渲染 | `adb devices` 空；7555/105/106 均 refused | 真机/模拟器安装 `assembleDebug` 产物，点三 Tab 截图 |
| 重命名 / 绑定编辑 / 删除确认对话框的真机点击流（含 SWIPE 字段显隐、错误红字、覆盖提示） | 无 Compose UI 测试依赖（未新增依赖），仅代码审查 + 纯逻辑单测 | 真机走一遍：空名保存→红字；重名→提示可存；点已有绑定→字段带出；改占用键→提示；取消删除→方案仍在 |
| 权限档位徽标随环境显示（ROOT/Shizuku/无障碍/NONE） | 设备离线；徽标代码未被本 commit 改动，T5 已实测过 | 真机切换档位复看 `StatusScreen` 徽标 |
| 真机 `filesDir` 上的跨进程重启持久化 | Robolectric filesDir 已覆盖同一 `ProfileStore` 代码路径；真实进程重启未做 | 真机保存方案 → 杀进程冷启动 → 方案仍在且生效 |
| 真实触摸注入与 SWIPE 落点 | 无设备 | 真机 EchoPad 验证 SWIPE x2/y2 落点 |

## 5. 结论

**T6 验收通过（设备侧未验证，已如实列明）。**

三入口可达（代码审查）、权限档位徽标未被改坏（文件未动 + 代码在）、映射方案可保存并在下次启动生效（Robolectric 真实 ProfileStore 跨实例读回整包相等 + 会话层重启读回）、改名/绑定编辑/SWIPE 终点/时长校验/删除二次确认/id 防撞的纯逻辑边界全部通过独立测试；首轮全量 476 例 0 失败（`--rerun-tasks` 强制重跑），lint 0 Error / 14 Warning（均在既有未改文件），工程卫生无异常。唯一独立发现为低危边界缺口 D1（`withAction` 在起点=(0.80,0.50) 时预填仍退化），**工程师已修复**（候选终点顺延），QA 同步更新断言并加 12 起点枚举用例后 `--rerun-tasks` 复验 **480 例 0 失败、lint 0 Error / 14 Warning**，D1 关闭。设备侧离线项见 §4。
