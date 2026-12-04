// 镜像说明：本机 dl.google.com / repo.maven.apache.org 直连与代理均极慢或不可达，
// 因此仓库优先走阿里云镜像。镜像只影响下载来源，不影响产物；
// 如在可直连的环境构建，删掉 maven(...) 两行即可回到官方源。
pluginManagement {
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/gradle-plugin")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven.aliyun.com/repository/google")
        maven("https://maven.aliyun.com/repository/public")
        google()
        mavenCentral()
        maven("https://maven.rikkat.dev/releases") // Shizuku API
    }
}

rootProject.name = "gamepad-mapper"

include(":app")
include(":protocol") // 互射协议层：Android 与 PC 端共用
