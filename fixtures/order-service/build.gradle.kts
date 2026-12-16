apply(plugin = "org.jetbrains.kotlin.plugin.jpa")
apply(plugin = "org.jetbrains.kotlin.kapt")   // QueryDSL Q클래스 생성 (회사와 같은 kapt 방식)
dependencies {
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.cloud:spring-cloud-starter-openfeign")
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    implementation("org.springframework.boot:spring-boot-starter-aop")
    implementation("com.querydsl:querydsl-jpa:5.1.0:jakarta")
    "kapt"("com.querydsl:querydsl-apt:5.1.0:jakarta")
    runtimeOnly("com.h2database:h2")
}
