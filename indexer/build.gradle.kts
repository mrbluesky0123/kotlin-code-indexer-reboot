import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    kotlin("jvm") version "2.2.0"
    application
    id("com.gradleup.shadow") version "8.3.6"
}

group = "kci"
version = "0.1.0"

repositories { mavenCentral() }

val asmVersion = "9.8"
val jacksonVersion = "2.18.2"

dependencies {
    implementation("org.ow2.asm:asm:$asmVersion")
    implementation("org.ow2.asm:asm-tree:$asmVersion")
    implementation("org.ow2.asm:asm-analysis:$asmVersion")
    implementation("com.fasterxml.jackson.core:jackson-databind:$jacksonVersion")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin:$jacksonVersion")
    implementation("com.fasterxml.jackson.dataformat:jackson-dataformat-yaml:$jacksonVersion")

    testImplementation(kotlin("test"))
    testImplementation("org.junit.jupiter:junit-jupiter:5.11.4")
    testImplementation("com.networknt:json-schema-validator:1.5.6")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// 회사 CI 이미지가 JDK 17 이므로 바이트코드/API 모두 17 기준으로 빌드한다.
kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}
tasks.withType<JavaCompile>().configureEach { options.release.set(17) }

application { mainClass.set("kci.MainKt") }

// 그래프 뷰어(단일 HTML)를 jar 에 넣는다: --html / view 명령이 데이터를 박아 넣어 graph.html 을 만든다
tasks.processResources {
    from(rootProject.file("viewer/index.html")) { into("kci"); rename { "viewer.html" } }
}

tasks.shadowJar {
    archiveFileName.set("indexer.jar")
    manifest { attributes["Implementation-Version"] = project.version }
}

// 테스트 전에 샘플 MSA(fixtures)를 지정한 Kotlin 버전으로 빌드한다.
val fixtureKotlinVersion = providers.gradleProperty("fixtureKotlinVersion").getOrElse("2.2.0")
val buildFixtures by tasks.registering(Exec::class) {
    workingDir = rootProject.file("fixtures")
    commandLine("./gradlew", "-q", "clean", "bootJar", "-PkotlinVersion=$fixtureKotlinVersion")
}

tasks.test {
    useJUnitPlatform()
    if (!providers.gradleProperty("skipFixtureBuild").isPresent) dependsOn(buildFixtures)
    systemProperty("fixtures.dir", rootProject.file("fixtures").absolutePath)
    systemProperty("fixture.kotlin.version", fixtureKotlinVersion)
    testLogging { events("passed", "failed"); showStandardStreams = false; exceptionFormat = org.gradle.api.tasks.testing.logging.TestExceptionFormat.FULL }
}
