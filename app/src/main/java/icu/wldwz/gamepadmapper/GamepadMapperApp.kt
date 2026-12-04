package icu.wldwz.gamepadmapper

import android.app.Application
import android.util.Log
import icu.wldwz.gamepadmapper.permission.PermissionManager

class GamepadMapperApp : Application() {

    lateinit var permissionManager: PermissionManager
        private set

    override fun onCreate() {
        super.onCreate()
        permissionManager = PermissionManager(this)
        // 探测涉及 fork su 进程并可能等待授权弹窗，必须走后台线程，不能阻塞主线程
        permissionManager.detectAsync()
        Log.i(TAG, "已发起档位探测（异步）")
    }

    companion object {
        private const val TAG = "GpmApp"
    }
}
