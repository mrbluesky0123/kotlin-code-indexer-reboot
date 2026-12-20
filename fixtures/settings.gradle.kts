pluginManagement {
    val kotlinVersion = providers.gradleProperty("kotlinVersion").getOrElse("2.2.0")
    plugins {
        id("org.jetbrains.kotlin.jvm") version kotlinVersion
        id("org.jetbrains.kotlin.plugin.spring") version kotlinVersion
        id("org.jetbrains.kotlin.plugin.jpa") version kotlinVersion
        id("org.jetbrains.kotlin.kapt") version kotlinVersion
    }
    repositories { gradlePluginPortal(); mavenCentral() }
}
rootProject.name = "fixtures"
include("common-lib", "order-service", "payment-service", "point-service")
// 멀티모듈 레포 흉내: 앱 2개(api, batch) 가 공통 모듈(core) 을 같이 쓴다
include("shop:shop-core", "shop:shop-api", "shop:shop-batch", "shop:shop-admin")
