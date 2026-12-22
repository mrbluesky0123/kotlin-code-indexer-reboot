# kotlin-code-indexer (reboot)

Kotlin + Spring Boot MSA 코드의 **호출 그래프**를 뽑아 `graph.json` 으로 내보내는 인덱서.
Neo4j 적재와 RAG 서빙은 기존 서버가 담당하고, 이 레포는 인덱서만 다룬다.

## 왜 다시 만들었나

| 이전 방식 | 문제 |
|---|---|
| tree-sitter | 타입을 몰라서 `OrderRepository.save` 와 `UserRepository.save` 를 구분 못 함 |
| SCIP (semanticdb-kotlinc) | 회사 Kotlin 컴파일러에 플러그인으로 끼어들어서, 버전이 조금만 달라도 인덱스 생성 실패 |

**이번 방식: 회사 CI 가 이미 컴파일한 `.class` 파일을 ASM 으로 읽는다.**
회사 컴파일러에 개입하지 않으니 Kotlin 버전과 무관하다. (Kotlin 1.9.25 / 2.2.0 / 2.5.0 으로 컴파일한 결과를 같은 jar 로 검증함)

## 사용법 (GitLab CI)

새 Docker 이미지 없이, 기존 빌드 이미지(JDK 17+)에서 jar 하나로 돈다. 회사 `build.gradle` 은 건드리지 않는다.

```yaml
index-callgraph:
  stage: index
  image: <기존 빌드 잡과 같은 JDK17 + Gradle 이미지>
  script:
    - ./gradlew bootJar                      # 이미 빌드 잡이 있으면 그 산출물(build/)을 artifacts 로 받아도 됨
    - curl -sSfL -o indexer.jar "$INDEXER_JAR_URL"   # GitLab Package Registry 등
    - java -jar indexer.jar --base-package com.company --out graph.json
    - curl -sSf -X POST "$INDEXER_API/ingest" -H "Authorization: Bearer $INGEST_TOKEN" -F file=@graph.json
  artifacts:
    paths: [graph.json, index-report.md]
  rules:
    - if: $CI_COMMIT_BRANCH == $CI_DEFAULT_BRANCH
```

```
java -jar indexer.jar --base-package com.company [--project-root .] [--service 이름] [--out graph.json] [--report index-report.md] [--no-source] [--extra-source ../common/src/main/kotlin]
```

- `--project-root` 아래의 **모든 서브모듈** `build/classes/kotlin/main` 을 찾는다.
- **레포 하나 = graph.json 하나.** 레포 안에서 `@SpringBootApplication` 이 있는 모듈마다 앱 하나로 따로 분석(자기 모듈 + 그 앱 bootJar 에 든 형제 모듈, 자기 `application*.yml` 만)한 뒤 한 파일로 합친다. 그래서 레포 루트에서 bootJar 까지 빌드하고 `--project-root` 를 레포 루트로 준다.
- 앱 이름은 그 앱 모듈의 `spring.application.name` 에서 읽는다 (Feign `name` 과 맞물리는 키). 없으면 모듈 디렉터리 이름.
- `build/libs` 의 bootJar 에서 `BOOT-INF/lib` 의 **사내 공통 jar**(base-package 로 시작하는 클래스를 가진 jar)도 분석한다.
- 사내 공통 jar 함수는 끝까지 분석하되, 출력에는 **앱 코드에서 불리고 그 아래로 오류코드·예외·외부 호출(HTTP/Kafka)·DB 접근에 닿는 것만** 남긴다 (`--lib-functions meaningful`, 기본). 유틸(`maskCard`, `getClientIp` 같은)이나 안 쓰는 함수는 빠진다. 불리는 건 전부 보려면 `used`, 예전처럼 전부는 `all`. 레포 안 모듈 함수는 항상 전부 남는다. 몇 개 뺐는지는 리포트에 나온다.
- 공통 모듈 소스가 서비스 밖에 있으면 `--extra-source` 로 넘기면 그 함수들에도 소스가 붙는다.

## 내 PC 에서 바로 보기

JDK 17 이상만 있으면 된다. 결과물은 전부 로컬 파일이고 어디에도 올리지 않는다.

```bash
# 1) 대상 서비스 빌드 (클래스 파일이 있어야 한다. bootJar 까지 하면 사내 공통 jar 도 분석)
./gradlew bootJar -x test

# 2) 레포마다 인덱싱 (레포 루트에서. 안의 api/admin/batch 앱이 한 파일에 들어간다) + 그 레포만 그린 HTML
java -jar indexer.jar --project-root . --base-package com.company --out order.json --html order.html

# 3) 여러 레포를 합쳐서 레포 간 HTTP/Kafka 연결까지 보기
java -jar indexer.jar view --out all.html order.json payment.json point.json
```

`all.html` 을 브라우저로 열면 된다 (함수 클릭 → 소스, 도달 가능한 오류코드, 진입점).

graph.json 을 열면(또는 `--html`/`view` 로 만든 파일) 처음엔 **대표 시작점 하나 주변(위로 60 · 아래로 300개)만** 그린다.
- **시작점 고르기**: HTTP 진입점 · Kafka 리스너 · @Scheduled 목록에서 체크박스로 여러 개 골라 한 번에 그린다. 거르기(경로·클래스·앱) 가능.
- **앞에서 N개 고르기**: 거른 목록 앞에서 N개(기본 100)를 한 번에 체크한다.
- 여러 개를 그리면 시작점마다 아래 범위를 나눠 그리고, 합쳐서 1,500개를 넘으면 자른다(화면 위에 표시).
- 노드 패널의 "이 함수만 다시 그리기" / "지금 그림에 시작점으로 추가". 검색으로 고른 함수가 그림에 없으면 그 함수 기준으로 다시 그린다.
- 오류코드 · 진입점 계산은 항상 전체 그래프 기준.
HTML 이 너무 크면 `view --no-source` 로 함수 소스를 빼고 만든다 (약 절반 크기).

## 출력 형식 (graph.json v2)

정식 규칙은 [`schema/graph.schema.json`](schema/graph.schema.json) (JSON Schema 2020-12). 골든 테스트가 모든 출력을 이 스키마로 검증한다.

- **모든 필드는 항상 나온다.** 값이 없으면 `null` 이다 (필드를 빼지 않는다). 목록이 비면 `[]`.
- **노드는 id 로 하나.** `classes` · `functions` · `errorCodes` · `repositories`. 여러 앱이 같은 공통 모듈 함수를 쓰면 노드는 하나고, Neo4j 에서도 `id` 로 MERGE 한다.
- **관계에는 `applications`** (이 관계가 성립하는 앱 이름 목록). 구현체·인터셉터·AOP·설정값이 앱마다 다를 수 있어서다.
  특정 앱 기준 경로를 볼 때는 경로의 모든 관계가 그 앱을 포함하는지로 거른다.
- 함수 id: `com.company.order.app.OrderService#place(long,long,int)` (suspend 의 Continuation 은 뺀다).

| 목록 | 한 줄 | `kind` 별로 값이 있는 필드 (나머지는 `null`) |
|---|---|---|
| `applications` | `@SpringBootApplication` 하나 | `mainClass`·`module` 은 레포에 앱이 없어 전체를 한 앱으로 봤을 때만 `null` |
| `classes` / `functions` | 노드 | `module` 은 `origin=project` 일 때만. `file`·`lines`·`source`·`kdoc` 은 소스를 찾았을 때만 (`declared=false` 면 항상 `null`). `suspend` 는 suspend 일 때만 `true` |
| `calls` | 함수 → 함수 (코드에 적힌 실제 호출만) | `CALL`·`INLINE`: `detail=null` / `SPRING_EVENT`: `detail{eventType,phase}` |
| `wiring` | 대상 함수 → 끼워 넣어지는 함수 (**호출 아님**) | `INTERCEPTOR`·`FILTER`: `target`=컨트롤러 함수, `component`=preHandle·doFilter…, `phase`·`pattern` 있음, `advice`·`pointcut=null` / `ASPECT`: `target`=포인트컷에 걸린 함수, `component`=어드바이스, `advice`·`pointcut` 있음, `phase`·`pattern=null` |
| `overrides` | 인터페이스 함수 → 구현 함수 | `qualifier` 는 `@Qualifier` 가 있을 때만 |
| `throws` | 함수 → 오류코드 | `via=direct`: `exception` 있음, `viaFunction=null` / `via=helper`: `viaFunction` 있음, `exception=null` |
| `throwsException` | 함수 → 예외 타입 | `line` 은 줄 정보가 있을 때만 |
| `exceptionHandlers` | `@ExceptionHandler` 함수 | |
| `entityAccess` | 함수 → 엔티티 | `via=SPRING_DATA`: `repository`·`method` 있음 / `via=QUERYDSL`: `repository=null`, `method` 는 WRITE 판정 메서드(update/delete/insert) |
| `ports` | 출입구 | `HTTP`: `method`·`path`·`rawPath` (OUT 이면 `targetService`·`targetUrl`·`client`) / `KAFKA`: `topic`·`messageType`·`group` / `SCHEDULED`(IN 만): `schedule`. `viaFunction` 은 래퍼를 거친 OUT 만, `line` 은 OUT 만 |
| `unresolved` | 인덱서가 못 푼 것 | `fn` 은 위치를 알 때만 |

v1(서비스 하나 = 파일 하나, `service` 필드) 파일도 뷰어는 계속 읽는다.

## 무엇을 뽑나

| 항목 | 예시 |
|---|---|
| 호출 (`calls`) | `OrderService#place → OrderRepository#save` (리시버 타입별로 구분), 코루틴 `launch` 안의 호출은 `async=true`. 생성자(`init` 블록·프로퍼티 초기화)에서 나가는 호출·throw 는 넣지 않는다 (출발점은 항상 `functions` 에 있는 함수) |
| 구현체 (`overrides`) | `PaymentGateway#authorize → TossGateway#authorize (primary)` |
| 오류코드 (`throws`) | `throw BusinessException(ErrorCode.X)`, `orElseThrow { ... }`, 헬퍼 `fail(ErrorCode.X)` 경유 |
| 오류코드 내용 (`errorCodes`) | `ORDER_LIMIT_EXCEEDED = O-1001 "주문 한도를 초과했습니다"` |
| 예외 핸들러 | `@ExceptionHandler` 를 전달형(`e.errorCode` 그대로 응답) / 고정형(핸들러가 코드 지정)으로 분류 |
| HTTP 포트 | Controller = IN, Feign = OUT (`POST /api/v1/payments/{*}` → `payment-service`) |
| WebClient 포트 | `.get()/.method(X)` + `.uri("/x/{id}")`·`"/x/$id"`·`uri { it.path(..) }` 를 경로로, 주입된 `@Bean` 의 `baseUrl(@Value)` 호스트를 대상 서비스로. 경로를 파라미터로 받는 공통 래퍼는 호출자 쪽에서 채운다 (`client=WEBCLIENT`, `viaFunction`) |
| Kafka 포트 | `KafkaTemplate.send` = OUT (래퍼 함수를 거쳐도 실제 호출자로 기록), `@KafkaListener`/`@KafkaHandler` = IN |
| Spring 이벤트 | `publishEvent(X)` → `@EventListener`/`@TransactionalEventListener(X)` (phase 기록) |
| 엔티티 접근 | Spring Data 리포지토리 호출을 READ/WRITE 로 |
| 인터셉터 (`wiring.kind=INTERCEPTOR`) | `WebMvcConfigurer.addInterceptors` 의 `addPathPatterns`/`excludePathPatterns` 를 읽어 해당 경로의 컨트롤러 메서드 → `preHandle`/`postHandle`/`afterCompletion` |
| 필터 (`wiring.kind=FILTER`) | `@Component` 필터는 모든 API, `FilterRegistrationBean.addUrlPatterns`·`@WebFilter(urlPatterns)` 는 그 경로만 → `doFilter`/`doFilterInternal`/`filter` |
| AOP (`wiring.kind=ASPECT`) | 포인트컷에 걸리는 함수 → 어드바이스. `@annotation`(바인딩 포함)·`@within`·`within`·`execution`·이름 있는 `@Pointcut`·`&& \|\| !` |
| 스케줄러 | `@Scheduled` 메서드 = IN 포트 `kind=SCHEDULED` (`schedule=cron:...`) |
| 소스 | 함수마다 어노테이션·KDoc·본문 전체 원문 (`source`), 클래스 선언부 |

인터셉터·필터·AOP 는 코드에서 부르는 게 아니라 Spring 이 실행 앞뒤에 끼워 넣는 것이라 `calls` 가 아닌 `wiring` 에 둔다. Neo4j 에서는 `(target)-[:APPLIES {kind}]->(component)` 처럼 `CALLS` 와 다른 관계로 넣고, "이 API 수행 시 나는 오류코드" 를 찾을 때는 `[:CALLS|APPLIES*]` 로 함께 따라가야 인터셉터·필터·AOP 에서 던지는 오류가 잡힌다.

### 토픽을 프로퍼티 클래스에서 가져올 때 (`@ConfigurationProperties` + `@PropertySource`)

```kotlin
@ConfigurationProperties(prefix = "kafka.topic") class KafkaTopicProperties { lateinit var orderPaid: String; var retry = Retry() }
@PropertySource(value = ["classpath:kafka/kafka-topic.yml"], factory = YamlPropertySourceFactory::class) @Configuration class KafkaProducerConfig
kafkaTemplate.send(topics.orderPaid, key, value)        // → ${kafka.topic.order-paid}
kafkaTemplate.send(topics.retry.orderRetry, key, value) // → ${kafka.topic.retry.order-retry}
```

- `@PropertySource` 에 적힌 파일(yml/properties)을 모듈 resources·bootJar 에서 찾아 읽는다. application.yml 보다 우선순위가 낮다(Spring 과 같음).
  실행 로그에 `@PropertySource '...' → 파일 읽음 / 파일을 못 찾음` 이 찍힌다.
- 프로퍼티 클래스의 getter 를 설정 키로 바꾼다: 클래스의 `@ConfigurationProperties`, 그 타입을 돌려주는 `@Bean @ConfigurationProperties` 메서드,
  중첩 클래스는 바깥 클래스 필드 이름을 이어붙임. 키 이름은 relaxed binding (order-paid / orderPaid / order_paid 같은 키).
- `--explain 발행함수` 로 `Kafka 발행 → OUT 포트: 토픽 X (원문 ${...})` 를 볼 수 있다.

### 환경별 설정: `--profile` (기본 `prod`)

설정값은 이 프로필 기준으로 푼다. 팀마다 이름이 다르면(`real`, `prd` …) 맞춰서 준다.

```bash
java -jar indexer.jar \
  --project-root . \
  --base-package com.company \
  --profile real
```

- 우선순위: `--props` > 활성 프로필(`application-real.yml`, yml 안의 `on-profile: real` 문서) > `application.yml` > 다른 프로필 파일(빈 키만 채움)
- `spring.profiles.active` 도 이 값이 되므로 `@PropertySource("classpath:kafka-${spring.profiles.active}.yml")` 가 `kafka-real.yml` 로 풀린다.
  그 파일이 없으면 비슷한 파일(`kafka-*.yml`) 중 이름순 첫 번째를 쓰고 로그에 남긴다.
- 실행 로그 첫 줄에 `설정 프로필: real` 이 찍힌다.

### 토픽·URL 이 배포 환경변수에만 있을 때: `--props`

`@KafkaListener(topics = ["${app.kafka.topic.x}"])` 처럼 값을 설정에서 가져오면 인덱서는 그 모듈의 `application*.yml` 에서 찾는다
(`${A:${B:기본값}}` 중첩, `:기본값` 지원. 어노테이션을 여러 줄로 쓴 건 상관없음 — 바이트코드에는 줄바꿈이 없다).
값이 배포 때 환경변수·ConfigMap 으로만 들어가면 리포트 미해결 항목에 `설정값 없음: 키` 로 나온다. 그 값을 파일로 알려준다:

```bash
java -jar indexer.jar \
  --project-root . \
  --base-package com.company \
  --props deploy/prod.env,deploy/kafka.properties
```

- 형식: `.env`(`KEY=VALUE` 줄, `export` 허용) / `.properties` / `.yml`. 여러 개는 콤마로.
- 키는 property 이름(`app.kafka.topic.x`)이나 환경변수 이름(`APP_KAFKA_TOPIC_X`) 둘 다 된다 (Spring 규칙).
- yml 값보다 우선한다. 인덱서를 돌리는 CI 의 환경변수는 일부러 보지 않는다 (배포 환경과 달라 틀린 값으로 이어질 수 있어서).

### 함수가 안 이어질 때: `--explain`

```bash
java -jar indexer.jar --project-root . --base-package com.company --explain 'OrderService#cancel'
```

그 이름이 들어간 함수(콤마로 여러 개 가능) 안의 사내 패키지 호출을 줄마다 `최종 연결됨` / `빠짐: 이유` 로 화면과 `index-report-explain.txt` 에 적는다.
이유: 생성자 호출, 단순 getter, 어느 함수 소속인지 못 찾음, 다른 파일에서 인라인된 줄, 부르는 쪽이 함수 노드가 아님, `--lib-functions` 필터 등.

서비스 간 연결은 인덱서가 하지 않는다. 각 서비스는 자기 `ports` 만 내보내고, **서버의 Linker 가 같은 키끼리 잇는다** (아래 참고).

## 서버 Linker 매칭 규칙 (기존 서버에 구현할 부분)

```
HTTP : OUT(targetService, method, path)  ==  IN(method, path), IN 의 앱 name 또는 serviceName == targetService  → EXACT
       targetService 가 앱 이름이 아니면(게이트웨이 등) OUT.path 가 IN.path 로 끝나는 것   → SUFFIX
KAFKA: 토픽 일치 + messageType.simpleName 일치                              → TYPE_NAME
       토픽 일치 + messageType.fields 일치                                   → TYPE_SHAPE
       토픽 일치 (그 토픽의 메시지 타입이 하나뿐)                              → TOPIC_ONLY
```

공통 DTO 가 없어도(서비스마다 같은 이름의 클래스를 복사) `simpleName` 과 `fields` 로 맞출 수 있게 둘 다 내보낸다.
`confidence=UNRESOLVED` 포트와 `unresolved` 목록은 `index-report.md` 에도 나온다.

## 개발

```
./gradlew :indexer:shadowJar                                  # indexer/build/libs/indexer.jar
./gradlew :indexer:test                                       # fixtures 를 Kotlin 2.2.0 으로 빌드 후 골든 테스트
./gradlew :indexer:test -PfixtureKotlinVersion=1.9.25 --rerun-tasks   # 다른 Kotlin 버전으로 검증
```

- `fixtures/` : 검증용 샘플 MSA (order → payment Feign, order → point WebClient(게이트웨이·래퍼 포함)/Kafka, 오류코드, 예외 핸들러, 코루틴, Spring 이벤트)
- `indexer/src/test/kotlin/kci/FixtureGoldenTest.kt` : "반드시 나와야 하는 엣지" 목록

## 아직 안 된 것

- 서버 `/ingest` + Linker (기존 서버 코드에 붙일 예정)
- `@RetryableTopic` 재시도/DLT 토픽, `StreamBridge`, `RestTemplate`/`RestClient` 호출
- 직접 만든 `KafkaProducer`/`KafkaConsumer`, `java.net.http` 래퍼 (msa-kotlinpay 같은 구조)
- 미해결 토픽/URL 수동 보완 파일(`links-override.yml`)
