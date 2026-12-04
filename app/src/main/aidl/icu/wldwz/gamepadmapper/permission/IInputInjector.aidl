// 运行在 Shizuku shell 进程内的注入服务接口。
// Shizuku 的 UserService 让我们把代码跑在 shell uid 下，
// 从而可以反射调用 InputManager.injectInputEvent（需求书 2.1 ShizukuAdapter）。
//
// T3 新增 grabDevice / ungrabDevice：EVIOCGRAB 的 fd 必须由**读事件的进程**持有，
// 所以独占只能在本进程内完成，App 侧通过 AIDL 转发指令、通过 IEventCallback 收回事件。
//
// ⚠️ 改动本文件后必须把 Shizuku.UserServiceArgs 的 version 递增（见 ShizukuAdapter），
//    否则 Shizuku 可能复用旧 UserService 进程，现象是 TransactionException（像「Shizuku 坏了」）。
package icu.wldwz.gamepadmapper.permission;

import android.view.KeyEvent;

interface IInputInjector {

    boolean injectKeyEvent(in KeyEvent event);

    boolean injectMotionEvent(int action, float x, float y);

    String execShell(String cmd);

    /** shell 进程内读取 /dev/input 事件流（shell 属于 input 组），供全局按键捕获使用。 */
    void startEventCapture(String devicePath, IEventCallback callback);

    void stopEventCapture();

    /**
     * 独占 devicePath（EVIOCGRAB）并开始把该设备的事件经 callback 推回 App。
     *
     * @return GrabResult.code（0=SUCCESS, 1=UNSUPPORTED, 2=DEVICE_NOT_FOUND,
     *         3=NO_PERMISSION, 4=BUSY, 5=FAILED）
     */
    int grabDevice(String devicePath, IEventCallback callback);

    /** 解除独占并关闭 fd。幂等。 */
    void ungrabDevice();

    oneway interface IEventCallback {
        void onRawEvent(int type, int code, int value);
    }
}
