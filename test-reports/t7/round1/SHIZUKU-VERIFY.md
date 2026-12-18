# T7 门禁⑥ —— ShizukuAdapter 模拟器桩验证（2026-12-19 00:20–00:35）

环境：MuMu 实例 1，Android 12，SELinux Permissive，`moe.shizuku.privileged.api` 13.6.0 已装，
`shizuku_server` 以 root 运行；被测 APK = 由 `964cc1c` + `67db0a8`（修复 processNameSuffix）构建。

## 验证前先抓到的两个断点（均已修）

1. **Shizuku 授权链路是断的**：`ShizukuAdapter.requestAndBind()` 全项目无调用；`PermissionManager`
   只在 `checkSelfPermission()==GRANTED` 时才判 Shizuku 可用 → 永远不弹申请。
   修（`964cc1c`）：三态探测 `ShizukuState{NOT_RUNNING,NEED_PERMISSION,READY}` + `requestShizukuPermission()`
   + 授权回调后重探测 + 状态页「申请 Shizuku 权限」按钮。
2. **绑定 UserService 抛 NPE**：`ShizukuAdapter.userServiceArgs()` 缺 `processNameSuffix`，
   Shizuku 13.x `forAdd()` 直接 `NullPointerException: process name suffix must not be null`
   → 授权通过但 UserService 绑不上、`tier=SHIZUKU` 是空壳。
   修（`67db0a8`）：`.processNameSuffix("gpm")`，bind/unbind 共用同一 `userServiceArgs()`。

## 修复后设备验证（逐步）

| 步骤 | 证据（logcat / UI） |
|---|---|
| 冷启动三态探测 | `PermissionManager: tier=ROOT (shizuku=NEED_PERMISSION su=true a11y=false)` |
| 状态页按钮出现 | UI 文本：`申请 Shizuku 权限` + `授权后将以 Shizuku 档位运行（优于 Root）` |
| 点申请 → Shizuku 弹窗 | `topResumedActivity=moe.shizuku.privileged.api/.authorization.RequestPermissionActivity`，文案「要允许手柄映射使用 Shizuku 吗？」[始终允许 / 拒绝] |
| 点始终允许 | `Service: dispatchPermissionConfirmationResult: uid=10042 ... allowed=true, onetime=false` → `ShizukuAdapter: Shizuku permission granted` |
| **UserService 绑定成功** | `UserServiceManager: New service record icu.wldwz.gamepadmapper:gpm-injector ... version=2, daemon=true` → `ShizukuAdapter: UserService connected: ComponentInfo{...InputInjectorService}` |
| 档位切 SHIZUKU | `PermissionManager: tier=SHIZUKU (shizuku=READY su=true a11y=false)`；状态页徽标显示 `Shizuku` |
| 开始监听（Shizuku 档位） | `MappingSession: 监听已启动，档位=SHIZUKU needGrab=true` |
| **Shizuku 路径独占** | `GrabController: 已挂载按键回调（档位 SHIZUKU）`；`InputInjector: grabDevice 成功 path=/dev/input/event5 shape=ioctlInetAddress(FileDescriptor,int,String)+ioctlInt(FileDescriptor,int)`；`ShizukuAdapter: 已独占 /dev/input/event5（事件经 AIDL 回调）` |
| 按键经 Shizuku 捕获 | `ShizukuAdapter: captured evCode=304 → KEYCODE_BUTTON_A value=1/0`（经 AIDL IEventCallback 回调） |
| 映射与注入 | `MappingSession: route=MAPPED keyCode=96 action=0/1 exclusive=true` |
| 注入落地（EchoPad） | 落点 `108.0, 144.0`（=绑定的 0.15,0.15 → 屏幕 108,192 减状态栏 48）；`注入延迟 p50=1 p95=3 max=3 (n=4)`、`落地延迟 p50=3 p95=4 max=4 (n=3)` |

原始日志：`round1/shizuku-verify.log`

## 结论

- 门禁⑥「ShizukuAdapter 通过静态审查并在模拟器桩上验证」→ **模拟器侧通过**（授权→绑定→捕获→独占→注入 全通）。
- 注意环境差异：MuMu 的 SELinux 是 **Permissive**；真机（K40，Enforcing）上 Shizuku shell 域能否对
  `/dev/input/event*` 做 `EVIOCGRAB`（R3）仍待真机确认。
- 修复前后各有一个断点只会在「真的走通」那一刻暴露——说明模拟器桩验证确有必要。
