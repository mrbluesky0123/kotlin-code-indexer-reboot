// 사내 공통 라이브러리 (서비스 build/classes 에는 없고, bootJar 의 BOOT-INF/lib/common-lib.jar 로만 존재)
tasks.named<Jar>("jar") { archiveFileName.set("common-lib.jar") }
