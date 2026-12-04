plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

dependencies {
    // 映射配置格式与 PC 端共用，故用 api 导出
    api(libs.kotlinx.serialization.json)
    // 传输层的状态机对外暴露 StateFlow（T4），PC 端复用同一份代码也需要它
    api(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
}
