package kci.spring

import org.objectweb.asm.Type
import org.objectweb.asm.tree.AnnotationNode
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode

data class EnumVal(val type: String, val value: String)

/** ASM AnnotationNode 를 다루기 쉬운 형태로. */
class Ann(val desc: String, val values: Map<String, Any?>) {
    val type: String get() = Type.getType(desc).internalName
    val simpleName: String get() = type.substringAfterLast('/')

    fun strings(vararg keys: String): List<String> = keys.flatMap { k ->
        when (val v = values[k]) {
            is String -> listOf(v)
            is List<*> -> v.filterIsInstance<String>()
            else -> emptyList()
        }
    }
    fun string(vararg keys: String): String? = strings(*keys).firstOrNull { it.isNotEmpty() }
    fun enums(key: String): List<EnumVal> = when (val v = values[key]) {
        is EnumVal -> listOf(v)
        is List<*> -> v.filterIsInstance<EnumVal>()
        else -> emptyList()
    }
    fun classes(key: String): List<String> = when (val v = values[key]) {
        is Type -> listOf(v.internalName)
        is List<*> -> v.filterIsInstance<Type>().map { it.internalName }
        else -> emptyList()
    }
    fun bool(key: String): Boolean? = values[key] as? Boolean

    companion object {
        fun of(node: AnnotationNode): Ann {
            val map = LinkedHashMap<String, Any?>()
            node.values?.chunked(2)?.forEach { (k, v) -> map[k as String] = convert(v) }
            return Ann(node.desc, map)
        }

        private fun convert(v: Any?): Any? = when (v) {
            is Array<*> -> if (v.size == 2 && v.all { it is String }) EnumVal(Type.getType(v[0] as String).internalName, v[1] as String) else v.toList()
            is AnnotationNode -> of(v)
            is List<*> -> v.map { convert(it) }
            else -> v
        }
    }
}

fun ClassNode.anns(): List<Ann> = ((visibleAnnotations ?: emptyList()) + (invisibleAnnotations ?: emptyList())).map { Ann.of(it) }
fun MethodNode.anns(): List<Ann> = ((visibleAnnotations ?: emptyList()) + (invisibleAnnotations ?: emptyList())).map { Ann.of(it) }
fun MethodNode.paramAnns(i: Int): List<Ann> =
    ((visibleParameterAnnotations?.getOrNull(i) ?: emptyList()) + (invisibleParameterAnnotations?.getOrNull(i) ?: emptyList())).map { Ann.of(it) }

fun List<Ann>.find(type: String): Ann? = firstOrNull { it.type == type }
fun List<Ann>.has(type: String): Boolean = any { it.type == type }

object SpringTypes {
    const val REST_CONTROLLER = "org/springframework/web/bind/annotation/RestController"
    const val CONTROLLER = "org/springframework/stereotype/Controller"
    const val SERVICE = "org/springframework/stereotype/Service"
    const val COMPONENT = "org/springframework/stereotype/Component"
    const val REPOSITORY_ANN = "org/springframework/stereotype/Repository"
    const val REQUEST_MAPPING = "org/springframework/web/bind/annotation/RequestMapping"
    val METHOD_MAPPINGS = mapOf(
        "org/springframework/web/bind/annotation/GetMapping" to "GET",
        "org/springframework/web/bind/annotation/PostMapping" to "POST",
        "org/springframework/web/bind/annotation/PutMapping" to "PUT",
        "org/springframework/web/bind/annotation/DeleteMapping" to "DELETE",
        "org/springframework/web/bind/annotation/PatchMapping" to "PATCH",
    )
    const val FEIGN_CLIENT = "org/springframework/cloud/openfeign/FeignClient"
    const val CONTROLLER_ADVICE = "org/springframework/web/bind/annotation/ControllerAdvice"
    const val REST_CONTROLLER_ADVICE = "org/springframework/web/bind/annotation/RestControllerAdvice"
    const val EXCEPTION_HANDLER = "org/springframework/web/bind/annotation/ExceptionHandler"
    const val KAFKA_LISTENER = "org/springframework/kafka/annotation/KafkaListener"
    const val KAFKA_HANDLER = "org/springframework/kafka/annotation/KafkaHandler"
    const val PAYLOAD = "org/springframework/messaging/handler/annotation/Payload"
    const val VALUE = "org/springframework/beans/factory/annotation/Value"
    const val QUALIFIER = "org/springframework/beans/factory/annotation/Qualifier"
    const val BEAN = "org/springframework/context/annotation/Bean"
    const val WEB_CLIENT = "org/springframework/web/reactive/function/client/WebClient"
    const val PRIMARY = "org/springframework/context/annotation/Primary"
    const val ASYNC = "org/springframework/scheduling/annotation/Async"
    const val EVENT_LISTENER = "org/springframework/context/event/EventListener"
    const val TX_EVENT_LISTENER = "org/springframework/transaction/event/TransactionalEventListener"
    const val ENTITY = "jakarta/persistence/Entity"
    const val ENTITY_JAVAX = "javax/persistence/Entity"
    const val TABLE = "jakarta/persistence/Table"
    const val TABLE_JAVAX = "javax/persistence/Table"
    const val SPRING_DATA_REPOSITORY = "org/springframework/data/repository/Repository"
    val KAFKA_TEMPLATES = setOf("org/springframework/kafka/core/KafkaTemplate", "org/springframework/kafka/core/KafkaOperations")
    val EVENT_PUBLISHERS = setOf("org/springframework/context/ApplicationEventPublisher", "org/springframework/context/ApplicationContext")
    /** 리스너 파라미터 중 메시지 본문이 아닌 것 */
    val NON_PAYLOAD_PARAMS = setOf(
        "org/springframework/kafka/support/Acknowledgment",
        "org/apache/kafka/clients/consumer/Consumer",
        "org/springframework/messaging/MessageHeaders",
        "kotlin/coroutines/Continuation",
    )
}

/** /api/v1/orders/{orderId} → /api/v1/orders/{*} */
fun normalizePath(vararg parts: String?): String {
    val joined = parts.filterNotNull().filter { it.isNotBlank() }.joinToString("/") { it.trim('/') }
    val p = "/" + joined.replace(Regex("/+"), "/").trim('/')
    // {orderId} 와 Spring 와일드카드 세그먼트 * 는 모두 "세그먼트 하나" → {*}
    return p.replace(Regex("""\{[^}]*}"""), "{*}").split('/').joinToString("/") { if (it == "*") "{*}" else it }
}
