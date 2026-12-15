package kci.output

import com.fasterxml.jackson.annotation.JsonInclude

/**
 * 인덱서 출력(graph.json). 한 서비스 단위.
 * 서비스 간 연결은 여기서 만들지 않는다: [ports] 만 내보내고 서버의 Linker 가 매칭한다.
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
data class Graph(
    val schemaVersion: Int = 1,
    val service: String,
    val gitSha: String?,
    val indexedAt: String,
    val indexerVersion: String,
    val classes: List<ClassOut>,
    val functions: List<FunctionOut>,
    val calls: List<CallOut>,
    val overrides: List<OverrideOut>,
    val errorCodes: List<ErrorCodeOut>,
    val throws: List<ThrowsOut>,
    val throwsException: List<ThrowsExceptionOut>,
    val exceptionHandlers: List<ExceptionHandlerOut>,
    val repositories: List<RepositoryOut>,
    val entityAccess: List<EntityAccessOut>,
    val ports: List<PortOut>,
    val unresolved: List<UnresolvedOut>,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ClassOut(
    val id: String,
    val kind: String,                 // CONTROLLER | SERVICE | REPOSITORY | FEIGN_CLIENT | KAFKA_LISTENER | ENTITY | ENUM | INTERFACE | CLASS ...
    val origin: String,               // "project" | "lib:<jar>"
    val annotations: List<String>,
    val file: String?,
    val lines: List<Int>?,
    val source: String?,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class FunctionOut(
    val id: String,
    val classId: String,
    val name: String,
    val signature: String,
    val declared: Boolean,            // false = 호출만 되고 이 클래스에 선언되지 않음 (예: OrderRepository#save 는 CrudRepository 에서 상속)
    val inheritedFrom: String?,
    val origin: String,
    val annotations: List<String>,
    val suspend: Boolean?,
    val file: String?,
    val lines: List<Int>?,
    val kdoc: String?,
    val source: String?,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class CallOut(
    val from: String,
    val to: String,
    val kind: String,                 // CALL | INLINE | SPRING_EVENT | INTERCEPTOR | FILTER | ASPECT
    val async: Boolean,
    val line: Int?,
    val detail: Map<String, Any?>? = null,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class OverrideOut(val iface: String, val impl: String, val primary: Boolean, val qualifier: String?)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ErrorCodeOut(
    val id: String,                   // <enum fqn>#<CONSTANT>
    val enumClass: String,
    val name: String,
    val code: String?,
    val message: String?,
    val fields: Map<String, Any?>,
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ThrowsOut(val from: String, val errorCode: String, val via: String, val exception: String?, val line: Int?, val viaFunction: String? = null)

data class ThrowsExceptionOut(val from: String, val exception: String, val line: Int?)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class ExceptionHandlerOut(
    val fn: String,
    val exceptions: List<String>,
    val mode: String,                 // PASS_THROUGH (예외에 담긴 코드를 응답) | FIXED (핸들러가 코드를 직접 지정) | UNKNOWN
    val errorCodes: List<String>,
)

data class RepositoryOut(val id: String, val entity: String?, val table: String?)

data class EntityAccessOut(val from: String, val repository: String, val entity: String?, val mode: String, val method: String)

/**
 * 서비스의 출입구. dir=OUT(나가는 호출) / IN(들어오는 호출).
 * kind = HTTP | KAFKA | SCHEDULED(IN 만: @Scheduled 메서드)
 */
@JsonInclude(JsonInclude.Include.NON_NULL)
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
)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class TopicOut(val value: String?, val raw: String, val pattern: Boolean = false)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class MessageTypeOut(val fqn: String, val simpleName: String, val fields: List<String>?)

@JsonInclude(JsonInclude.Include.NON_NULL)
data class UnresolvedOut(val fn: String?, val kind: String, val raw: String, val reason: String)
