package icu.wldwz.gamepadmapper

import android.app.Application
import android.util.Log
import icu.wldwz.gamepadmapper.mapping.MappingSession
import icu.wldwz.gamepadmapper.mapping.ProfileStore
import icu.wldwz.gamepadmapper.permission.PermissionManager

class GamepadMapperApp : Application() {

    lateinit var permissionManager: PermissionManager
        private set

    lateinit var profileStore: ProfileStore
        private set

    lateinit var mappingSession: MappingSession
        private set

    override fun onCreate() {
        super.onCreate()
        permissionManager = PermissionManager(this)
        profileStore = ProfileStore(this)
        mappingSession = MappingSession(
            profileStore = profileStore,
            permissionManager = permissionManager,
            screenSize = ::readScreenSize,
        )

        // 探测涉及 fork su 进程并可能等待授权弹窗，必须走后台线程，不能阻塞主线程
        permissionManager.detectAsync()
        Log.i(TAG, "已发起档位探测（异步）")
    }

    /** 注入坐标系用真实屏幕像素尺寸；用 displayMetrics 而非 Window 尺寸，避免状态栏裁切偏差。 */
    private fun readScreenSize(): Pair<Int, Int> {
        val dm = resources.displayMetrics
        return dm.widthPixels to dm.heightPixels
    }

    companion object {
        private const val TAG = "GpmApp"
    }
}
