# gamepad-mapper R8/ProGuard 规则（release 正式版）

# --- kotlinx.serialization：@Serializable 数据类与生成的 serializer ---
-keepattributes *Annotation*, InnerClasses, EnclosingMethod, Signature, Exceptions
-keepclassmembers class **$$serializer { *; }
-keepclasseswithmembers class ** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class ** { *; }
-dontnote kotlinx.serialization.**

# --- AIDL：Shizuku UserService 跨进程接口（IInputInjector / 嵌套 IEventCallback）---
-keep class icu.wldwz.gamepadmapper.permission.IInputInjector { *; }
-keep class icu.wldwz.gamepadmapper.permission.IInputInjector$* { *; }

# --- Root 常驻注入进程入口：app_process 以类名反射加载并调用 main ---
-keep class icu.wldwz.gamepadmapper.permission.RootInjectorMain {
    public static void main(java.lang.String[]);
    *;
}
-keep class icu.wldwz.gamepadmapper.permission.InputInjectorService { *; }

# --- 组件（Manifest 引用）靠名称由系统拉起 ---
-keep class icu.wldwz.gamepadmapper.ui.** { *; }
-keep class icu.wldwz.gamepadmapper.service.** { *; }
-keep class icu.wldwz.gamepadmapper.permission.GamepadAccessibilityService { *; }

# --- 权限 / 事件装配点：保留成员名 ---
# R8 默认会把 onAdapterReplaced / detectAsync / DpadHatTranslator 等重命名或内联；线上排障与
# 发布校验需要按名字确认新代码是否进包。这些类很小，keep 成本可忽略。
-keep class icu.wldwz.gamepadmapper.permission.PermissionManager { *; }
-keep class icu.wldwz.gamepadmapper.permission.DpadHatTranslator { *; }
