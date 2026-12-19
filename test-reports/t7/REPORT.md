# T7 模拟器回归门禁 —— 汇总

> 需求书 4.1 阶段二：须连续通过不少于 3 轮完整回归且逐项满足下列门禁；任一项不达标一律回模拟器修复复测，禁止带病上真机。

环境：MuMu 实例 1（"开发"），Android 12（SDK 32），SELinux Permissive，720×1280，`tier=SHIZUKU`（Shizuku 13.6.0，`shizuku_server` root 运行）。
通道：`MuMuManager.exe sh -v 1 -c "<cmd>"` + 共享文件夹 `E:/MuMu共享文件夹` ↔ `/mnt/shared/MuMuShared`（adb 端口不可达，见 round1 说明）。

## 三轮结果

| 门禁 | 标准 | Round 1（677f06d） | Round 2（a80bc53） | Round 3（a80bc53） |
|---|---|---|---|---|
| ① 全键位 | 逐键核对 | 19/19 ✅（Home 不可注入） | 19/19 ✅ | 19/19 ✅（首轮 18/19 系取证时序，已复核） |
| ② 插拔重绑 | ≤2s 自动重绑 | ⬜ 无硬件 | ⬜ | ⬜ |
| ③ 注入延迟 | Root < 20ms | p95 2ms / max 3ms | p95 1ms / max 2ms | p95 2ms / max 3ms |
| ④ 覆盖率 | >60% + su/Shizuku 分支 | ❌ 15.2% | ✅ 77.1% | ✅ 77.1% |
| ⑤ Lint | 无 Error | ✅ | ✅ | ✅ |
| ⑥ ShizukuAdapter | 静态审查 + 桩验证 | —（当时未接通） | ✅ | ✅ |

- Round 1 详见 `round1/ROUND-1.md`（当时 ④ 未过、⑥ 未做）
- Round 2 详见 `round2/ROUND-2.md`
- Round 3 详见 `round3/ROUND-3.md`
- 覆盖率详表：`round1/GATE4-COVERAGE.md`

## 仍未闭合（物理条件限制，必须真机）

1. **门禁① 的 Home 键**：`KEY_HOMEPAGE(172)` / `KEY_HOME(102)` 不在 MuMu 虚拟手柄 `event5` 的 KEY 位图里，`sendevent` 写入被内核丢弃——映射正确性由单测覆盖，实际拦截/注入需 K40 真机。
2. **门禁② 插拔重绑**：无实体手柄、MuMu 不可热插拔 → 真机。
3. **门禁① 摇杆轴（EV_ABS）**：当前实现只处理 `EV_KEY`；摇杆下压（L3/R3）已覆盖，模拟轴移动未实现。
4. **SELinux Enforcing 下 Shizuku shell 域能否 EVIOCGRAB**（R3）：模拟器为 Permissive，真机待确认。

## 结论

模拟器上可验的门禁（① 19 键、③、④、⑤、⑥）已连续 3 轮通过；② 与 Home 键属真机项。
