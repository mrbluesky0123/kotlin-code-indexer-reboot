// 공통 모듈: 일반 jar(shop-core-0.0.1-SNAPSHOT.jar) 로 각 앱 bootJar 의 BOOT-INF/lib 에 들어간다
version = "0.0.1-SNAPSHOT"
dependencies { compileOnly("org.springframework:spring-context:6.2.2") }
