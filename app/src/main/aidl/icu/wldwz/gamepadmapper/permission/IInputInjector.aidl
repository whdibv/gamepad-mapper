// 运行在 Shizuku shell 进程内的注入服务接口。
// Shizuku 的 UserService 让我们把代码跑在 shell uid 下，
// 从而可以反射调用 InputManager.injectInputEvent（需求书 2.1 ShizukuAdapter）。
package icu.wldwz.gamepadmapper.permission;

import android.view.KeyEvent;

interface IInputInjector {

    boolean injectKeyEvent(in KeyEvent event);

    boolean injectMotionEvent(int action, float x, float y);

    String execShell(String cmd);

    /** shell 进程内读取 /dev/input 事件流（shell 属于 input 组），供全局按键捕获使用。 */
    void startEventCapture(String devicePath, IEventCallback callback);

    void stopEventCapture();

    oneway interface IEventCallback {
        void onRawEvent(int type, int code, int value);
    }
}
