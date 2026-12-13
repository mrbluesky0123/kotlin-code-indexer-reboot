pluginManagement {
    val kotlinVersion = providers.gradleProperty("kotlinVersion").getOrElse("2.2.0")
    plugins {
        id("org.jetbrains.kotlin.jvm") version kotlinVersion
        id("org.jetbrains.kotlin.plugin.spring") version kotlinVersion
        id("org.jetbrains.kotlin.plugin.jpa") version kotlinVersion
    }
    repositories { gradlePluginPortal(); mavenCentral() }
}
rootProject.name = "fixtures"
include("common-lib", "order-service", "payment-service", "point-service")
