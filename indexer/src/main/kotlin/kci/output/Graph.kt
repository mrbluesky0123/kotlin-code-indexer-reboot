package kci.output

/**
 * 인덱서 출력(graph.json) v2. **레포(프로젝트) 하나 = 파일 하나.**
 *
 *  - [applications] : 레포 안의 @SpringBootApplication 마다 하나. 그래프의 루트.
 *  - 노드([classes], [functions], [errorCodes], [repositories]) 는 id 로 하나씩만 있다. 여러 앱이 같은 공통 모듈 함수를 쓰면 노드는 하나.
 *  - [calls] 는 코드에 적힌 실제 호출만. 인터셉터·필터·AOP 처럼 Spring 이 끼워 넣는 것은 호출이 아니므로 [wiring] 에 따로 둔다.
 *  - 관계([calls], [wiring], [throws], [ports] ...) 에는 `applications` 가 붙는다: 이 관계가 어느 앱(들)에서 성립하는가.
 *    구현체 선택, 인터셉터·필터·AOP, 설정값(@Value) 해석은 앱마다 다를 수 있어서다.
 *  - 모든 필드는 항상 출력된다. 값이 없으면 null (필드를 빼지 않는다). 규칙은 schema/graph.schema.json.
 *
 * 레포 간(서비스 간) 연결은 여기서 만들지 않는다: [ports] 만 내보내고 서버의 Linker 가 매칭한다.
 */
data class Graph(
    val schemaVersion: Int = SCHEMA_VERSION,
    val project: String,
    val gitSha: String?,
    val indexedAt: String,
    val indexerVersion: String,
    val applications: List<ApplicationOut>,
    val classes: List<ClassOut>,
    val functions: List<FunctionOut>,
    val calls: List<CallOut>,
    val wiring: List<WiringOut>,
    val overrides: List<OverrideOut>,
    val errorCodes: List<ErrorCodeOut>,
    val throws: List<ThrowsOut>,
    val throwsException: List<ThrowsExceptionOut>,
    val exceptionHandlers: List<ExceptionHandlerOut>,
    val repositories: List<RepositoryOut>,
    val entityAccess: List<EntityAccessOut>,
    val ports: List<PortOut>,
    val unresolved: List<UnresolvedOut>,
) {
    companion object { const val SCHEMA_VERSION = 2 }
}

/** @SpringBootApplication 하나. */
data class ApplicationOut(
    val name: String,                 // 레포 안에서 유일. 보통 spring.application.name, 다른 앱과 겹치면 모듈 디렉터리 이름
    val serviceName: String?,         // 그 앱 모듈 설정의 spring.application.name (없으면 null). Linker 는 targetService 를 name 또는 이것과 맞춘다
    val mainClass: String?,           // @SpringBootApplication 클래스 FQN. 앱을 못 찾아 레포 전체를 한 앱으로 본 경우 null
    val module: String?,              // 앱 모듈 (레포 루트 기준 경로)
    val modules: List<String>,        // 이 앱에 들어가는 레포 안 모듈 (자기 자신 포함)
)

data class ClassOut(
    val id: String,
    val kind: String,                 // CONTROLLER | SERVICE | REPOSITORY | FEIGN_CLIENT | KAFKA_LISTENER | ENTITY | ENUM | INTERFACE | CLASS ...
    val origin: String,               // "project" | "lib:<jar>"
    val module: String?,              // origin=project 일 때 정의된 모듈
    val annotations: List<String>,
    val file: String?,
    val lines: List<Int>?,
    val source: String?,
)

data class FunctionOut(
    val id: String,
    val classId: String,
    val name: String,
    val signature: String,
    val declared: Boolean,            // false = 호출만 되고 이 클래스에 선언되지 않음 (예: OrderRepository#save 는 CrudRepository 에서 상속)
    val inheritedFrom: String?,
    val origin: String,               // "project" | "lib:<jar>" | "external"
    val module: String?,
    val annotations: List<String>,
    val suspend: Boolean?,
    val file: String?,
    val lines: List<Int>?,
    val kdoc: String?,
    val source: String?,
)

data class CallOut(
    val from: String,
    val to: String,
    val kind: String,                 // CALL | INLINE | SPRING_EVENT
    val async: Boolean,
    val line: Int?,
    val detail: Map<String, Any?>? = null,
    val applications: List<String> = emptyList(),
)

/**
 * Spring 이 [target] 함수 실행에 [component] 함수를 끼워 넣는다 (호출 아님). Neo4j: (target)-[:APPLIES {kind}]->(component).
 *  - INTERCEPTOR : [target] = URL 이 매핑된 컨트롤러 함수, [component] = preHandle/postHandle/afterCompletion, [pattern] = 걸린 경로 패턴
 *  - FILTER      : [target] = 컨트롤러 함수, [component] = doFilter/doFilterInternal, [pattern] = url-pattern
 *  - ASPECT      : [target] = 포인트컷에 걸린 함수, [component] = 어드바이스 함수, [advice] = Before/Around/..., [pointcut] = 식
 * "이 API 수행 시 나는 오류" 를 찾을 때는 calls 와 함께 이것도 따라가야 인터셉터·필터·AOP 에서 던지는 오류가 잡힌다.
 */
data class WiringOut(
    val target: String,
    val component: String,
    val kind: String,                 // INTERCEPTOR | FILTER | ASPECT
    val componentClass: String,
    val phase: String?,               // INTERCEPTOR·FILTER: 메서드 이름 / ASPECT: null
    val pattern: String?,             // INTERCEPTOR·FILTER: 걸린 경로 패턴 / ASPECT: null
    val advice: String?,              // ASPECT: Before | After | AfterReturning | AfterThrowing | Around / 그 외 null
    val pointcut: String?,            // ASPECT: 포인트컷 식 / 그 외 null
    val applications: List<String> = emptyList(),
)

data class OverrideOut(val iface: String, val impl: String, val primary: Boolean, val qualifier: String?, val applications: List<String> = emptyList())

data class ErrorCodeOut(
    val id: String,                   // <enum fqn>#<CONSTANT>
    val enumClass: String,
    val name: String,
    val code: String?,
    val message: String?,
    val fields: Map<String, Any?>,
)

data class ThrowsOut(
    val from: String, val errorCode: String, val via: String, val exception: String?, val line: Int?,
    val viaFunction: String? = null, val applications: List<String> = emptyList(),
)

data class ThrowsExceptionOut(val from: String, val exception: String, val line: Int?, val applications: List<String> = emptyList())

data class ExceptionHandlerOut(
    val fn: String,
    val exceptions: List<String>,
    val mode: String,                 // PASS_THROUGH (예외에 담긴 코드를 응답) | FIXED (핸들러가 코드를 직접 지정) | UNKNOWN
    val errorCodes: List<String>,
    val applications: List<String> = emptyList(),
)

data class RepositoryOut(val id: String, val entity: String?, val table: String?)

data class EntityAccessOut(
    val from: String,
    val via: String,                  // SPRING_DATA | QUERYDSL
    val repository: String?,          // via=SPRING_DATA 일 때 리포지토리 인터페이스
    val entity: String?,
    val mode: String,                 // READ | WRITE
    val method: String?,              // 리포지토리 메서드 이름 / QueryDSL 은 쓰기 판정에 쓴 메서드(update/delete/insert) 또는 null
    val applications: List<String> = emptyList(),
)

/**
 * 서비스의 출입구. dir=OUT(나가는 호출) / IN(들어오는 호출).
 * kind = HTTP | KAFKA | SCHEDULED(IN 만: @Scheduled 메서드). kind 에 해당하지 않는 필드는 null.
 */
data class PortOut(
    val dir: String,
    val kind: String,
    val fn: String,
    // HTTP
    val method: String? = null,
    val path: String? = null,
    val rawPath: String? = null,
    val targetService: String? = null,
    val targetUrl: String? = null,
    val client: String? = null,       // FEIGN | WEBCLIENT
    // KAFKA
    val topic: TopicOut? = null,
    val messageType: MessageTypeOut? = null,
    val group: String? = null,
    // SCHEDULED
    val schedule: String? = null,     // cron:0 0 * * * * | fixedDelay:5000 | fixedRate:1000
    val viaFunction: String? = null,  // 래퍼(예: EventPublisher.publish)를 거친 경우 그 함수
    val line: Int? = null,
    val confidence: String,           // EXACT | PARTIAL | UNRESOLVED
    val applications: List<String> = emptyList(),
)

data class TopicOut(val value: String?, val raw: String, val pattern: Boolean = false)

data class MessageTypeOut(val fqn: String, val simpleName: String, val fields: List<String>?)

data class UnresolvedOut(val fn: String?, val kind: String, val raw: String, val reason: String, val applications: List<String> = emptyList())
