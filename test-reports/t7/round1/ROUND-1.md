# T7 模拟器回归门禁 —— Round 1

- 时间：2026-12-18 23:40–23:55
- 环境：MuMu 实例 1（"开发"），Android 12（SDK 32），`tier=ROOT`，720×1280
- 被测：commit `677f06d` 的 debug APK
- 通道说明：本轮 adb 端口不可达（模拟器桥接网卡只有 IPv6、DHCP 没拿到 IPv4），改用
  `MuMuManager.exe sh -v 1 -c "<cmd>"` + 共享文件夹 `E:/MuMu共享文件夹`（设备内 `/mnt/shared/MuMuShared`）取证

## 门禁逐项

| 门禁 | 标准 | 本轮结果 | 判定 |
|---|---|---|---|
| ① 全键位 | 19 个可注入键逐键核对 | 19/19 捕获→映射→`route=MAPPED`，无漏报无误报（见下） | 🟡 部分 |
| ② 插拔重绑 | 运行中插拔 X5 Lite ≤2s 自动重绑 | 无实体手柄、MuMu 不可热插拔 → **无法在模拟器验证** | ⬜ 未验 |
| ③ 注入延迟 | Root 通道 < 20ms | 注入 p50=1/p95=2/max=3ms；落地 p50=2/p95=5/max=12ms（n=29） | ✅ 通过 |
| ④ 覆盖率 | >60%，覆盖 su 与 Shizuku 分支 | 总体 **28.9%**（1175/4064）；权限适配层 **15%**（239/1573） | ❌ 未通过 |
| ⑤ Lint | 无 Error | 0 Error / 14 Warning（全在既有未改文件） | ✅ 通过 |
| ⑥ 适配层就绪 | ShizukuAdapter 静态审查 + 桩验证 | 本轮未做（待补） | ⬜ 待做 |

## ① 全键位台

做法：写全键位方案 `ALLKEYS`（19 个可注入键各绑一个不同坐标）→ 开始监听（`GRABBED` / 独占 event5）
→ 打开 EchoPad → `sendevent /dev/input/event5` 逐键 down/up → 对照 `captured evCode=X → KEYCODE_*` 与 `route=MAPPED keyCode=*`。

| evdev | 期望 Android KeyCode | 捕获 | route |
|---|---|---|---|
| 0x130 BTN_GAMEPAD/SOUTH | 96 BUTTON_A | ✅ | ✅ 0/1 |
| 0x131 BTN_EAST | 97 BUTTON_B | ✅ | ✅ |
| 0x132 BTN_C | 98 BUTTON_C | ✅ | ✅ |
| 0x133 BTN_NORTH | 100 BUTTON_Y | ✅ | ✅ |
| 0x134 BTN_WEST | 99 BUTTON_X | ✅ | ✅ |
| 0x135 BTN_Z | 101 BUTTON_Z | ✅ | ✅ |
| 0x136 BTN_TL | 102 BUTTON_L1 | ✅ | ✅ |
| 0x137 BTN_TR | 103 BUTTON_R1 | ✅ | ✅ |
| 0x138 BTN_TL2 | 104 BUTTON_L2 | ✅ | ✅ |
| 0x139 BTN_TR2 | 105 BUTTON_R2 | ✅ | ✅ |
| 0x13a BTN_SELECT | 109 BUTTON_SELECT | ✅ | ✅ |
| 0x13b BTN_START | 108 BUTTON_START | ✅ | ✅ |
| 0x13c BTN_MODE | 110 BUTTON_MODE（M 键） | ✅ | ✅ |
| 0x13d BTN_THUMBL | 106 BUTTON_THUMBL（L3） | ✅ | ✅ |
| 0x13e BTN_THUMBR | 107 BUTTON_THUMBR（R3） | ✅ | ✅ |
| 0x220 BTN_DPAD_UP | 19 DPAD_UP | ✅ | ✅ |
| 0x221 BTN_DPAD_DOWN | 20 DPAD_DOWN | ✅ | ✅ |
| 0x222 BTN_DPAD_LEFT | 21 DPAD_LEFT | ✅ | ✅ |
| 0x223 BTN_DPAD_RIGHT | 22 DPAD_RIGHT | ✅ | ✅ |

- 捕获 39 条 = 19 键 × down/up + 1 条测试台自身；**无多余捕获、无缺失**。
- **Home 键无法在模拟器验证**：`KEY_HOMEPAGE(172)`、`KEY_HOME(102)` 不在 MuMu 虚拟手柄 `event5` 的 KEY 位图里，
  `sendevent` 写入被内核直接丢弃（实测注入 172 后无任何 `captured`）。Home 的映射正确性由单测覆盖，
  实际拦截效果需 K40 真机。
- **摇杆轴（EV_ABS）未实现**：当前只处理 `EV_KEY`；"摇杆"若指模拟轴移动，属功能缺口；摇杆下压（L3/R3）已覆盖。
- 原始日志：`round1/keymap.log`

## ③ 延迟（EchoPad 读数）

```
注入延迟  p50=1  p95=2  max=3  (n=29)
落地延迟  p50=2  p95=5  max=12 (n=29)
```
均 < 20ms。n=29 = 19 个全键位 + 10 次 A 键复按。

## ④ 覆盖率（JaCoCo，`./gradlew :app:jacocoTestReport`）

| 包 | 行覆盖 | 占比 |
|---|---|---|
| intercept | 256/268 | 96% |
| settings | 41/45 | 91% |
| mapping | 436/508 | 86% |
| crossfire（网络转发） | 157/228 | 69% |
| permission（权限适配层） | 239/1573 | **15%** |
| service | 15/250 | 6% |
| ui | 0/1130 | 0% |
| **合计** | **1175/4064** | **28.9%** |

低覆盖主因：`RootAdapter`(16/337)、`ShizukuAdapter`(0/124)、`InputInjectorService`(1/118)、
`EvdevIoctl`(10/117)、`RootInjectorMain`(0/94)、`MappingForegroundService`(0/121) —— 均为设备/系统 API 重度依赖类；
UI（Compose）无单元测试。

→ **门禁④未通过。** 需提升权限适配层覆盖率（>60%）并补 su 分支与 Shizuku 分支的用例标注。

## ⑤ Lint

`:app:lintDebug` → 0 Error / 14 Warning（全为既有未改文件）。
