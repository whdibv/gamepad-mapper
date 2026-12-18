# T7 门禁④ —— 覆盖率补齐结果（commit 7409a33）

命令：`./gradlew :app:jacocoTestReport --no-daemon --no-configuration-cache`
报告：`app/build/reports/jacoco/jacocoTestReport/jacocoTestReport.xml`（本目录下 `jacoco-round1.xml` 为补测前版本）

## 门禁要求

> 单测覆盖率 > 60% 并同时覆盖 su 分支与 Shizuku 分支（覆盖率报告 + 用例分支标注）

## 结果（主理人独立复跑确认）

| 范围 | 补测前 | 补测后 | 判定 |
|---|---|---|---|
| **permission（权限适配层）** | 239/1573 = 15.2% | **1303/1691 = 77.1%** | ✅ >60% |
| crossfire（网络转发） | 69% | 68.9% | ✅ >60% |
| intercept | 96% | 95.5% | ✅ |
| mapping | 86% | 85.8% | ✅ |
| settings | 91% | 91.1% | ✅ |
| diag | — | 75.4% | ✅ |
| device | — | 54.0% | — |
| service | 6% | 6.0% | — |
| ui | 0% | 0% | —（Compose 无单测） |
| **整体** | 28.9% | **52.46%** | — |

> 注：补测后的分母比 Round 1 略大（1573→1691），因为期间新增了 T7 授权链路代码与纯等价抽取。

## 主要类（permission 包）

| 类 | 补测前 | 补测后 |
|---|---|---|
| RootAdapter | 5% | 70% |
| ShizukuAdapter | 0% | 89% |
| InputInjectorService | 1% | 72%（companion 62%） |
| EvdevIoctl 及其内部类 | 9% | 39%（InetAddress 策略 94%、IoctlCall 95%） |
| RootInjectorMain（+Grabber/Injector） | 0% | 56%（Injector 100%、Grabber 66%） |
| EvdevEventPump | 0% | 43%（decodeEvents 100%） |
| AccessibilityAdapter | 0% | 100% |
| GamepadAccessibilityService | 0% | 100% |
| PermissionManager | 91% | 83% |

## su / Shizuku 分支用例标注

- **su 分支**（前缀 `su 分支 - `）：`RootAdapterTest`、`RootInjectorMainTest`、`EvdevIoctlTest`
- **Shizuku 分支**（前缀 `Shizuku 分支 - `）：`ShizukuAdapterTest`、`IInputInjectorBinderTest`、`InputInjectorServiceTest`
- 索引：`AdapterBranchCoverageTest`（KDoc 列出两分支对应用例）

## 测试与静态检查

- app 483 + protocol 141 = **624 全绿**（新增 116 例）
- `:app:lintDebug` → 0 Error / 14 Warning / 3 Information

## 仍测不到的部分（均为依赖真实内核/系统调用的路径）

- `RootAdapter.connectHelperBlocking` 的 accept/握手/事件通道建立（Robolectric 无 LocalServerSocket）
- `RootInjectorMain$Grabber.pumpLoop`、`EvdevIoctl.openAndGrab` 成功/自验证路径（需真实 EVIOCGRAB）
- `InputInjectorService.pumpLoop` 与 getevent 输出解析 lambda（宿主无 getevent）
- `EvdevEventPump.run()` poll>0 后的批处理（需真实 evdev fd）
- `ShizukuAdapter.requestAndBind` 的 pre-v11 / 已授权 / bindUserService 成功回调（Robolectric 无 Shizuku binder）
