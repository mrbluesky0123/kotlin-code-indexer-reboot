package kci.input

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File

/**
 * application*.yml 을 평탄화한 설정. 기본 파일 값이 우선이고, 기본에 없는 키만 프로파일 파일 값으로 채운다.
 * ${key:default} 플레이스홀더를 치환한다.
 */
class Config(
    private val values: Map<String, String>,
    /** --props 로 넣은 값 (배포 환경변수·ConfigMap 등). 가장 우선. 키는 property 이름이나 환경변수 이름. */
    private val overrides: Map<String, String> = emptyMap(),
) {
    operator fun get(key: String): String? = lookup(key)

    /** Spring 과 같은 이름 규칙: app.topic.order-created → APP_TOPIC_ORDERCREATED / APP_TOPIC_ORDER_CREATED */
    private fun envNames(key: String): List<String> {
        val up = key.uppercase().replace("[", "_").replace("]", "")
        return listOf(key, up.replace('.', '_').replace("-", ""), up.replace('.', '_').replace('-', '_')).distinct()
    }

    /** Spring relaxed binding: order-created / orderCreated / order_created / ORDERCREATED 를 같은 키로 본다 */
    private val canon: Map<String, String> by lazy { values.keys.associateBy { canonical(it) } }
    private fun canonical(k: String) = k.lowercase().replace("-", "").replace("_", "")

    private fun lookup(key: String): String? =
        envNames(key).firstNotNullOfOrNull { overrides[it] } ?: values[key] ?: values[relaxed(key)] ?: canon[canonical(key)]?.let { values[it] }
    // 인덱서를 돌리는 CI 의 환경변수는 일부러 안 본다: 배포 환경과 달라서 틀린 토픽으로 조용히 이어질 수 있음

    /** 치환에 필요한데 어디에도 값이 없는 키들 (미해결 사유 표시용) */
    fun missingKeys(raw: String): List<String> = PLACEHOLDER_ANY.findAll(raw).map { it.groupValues[1] }
        .filter { k -> lookup(k) == null }.distinct().toList()

    /** "${a.b:dflt}-suffix" 같은 문자열을 치환. 치환 못한 플레이스홀더가 남으면 null. */
    fun resolve(raw: String): String? {
        var s = raw
        repeat(10) {
            // 가장 안쪽부터: ${A:${B:x}} 는 ${B:x} 를 먼저 푼다
            val m = PLACEHOLDER.find(s) ?: return s
            val key = m.groupValues[1]
            val dflt = m.groupValues.getOrNull(3)?.takeIf { m.groups[2] != null }
            val v = lookup(key) ?: dflt ?: return null
            s = s.replaceRange(m.range, v)
        }
        return if (PLACEHOLDER.containsMatchIn(s)) null else s
    }

    /** @PropertySource 파일 등 application.yml 보다 우선순위가 낮은 설정을 더한다 (없는 키만). */
    fun withLowerPriority(files: List<File>): Config {
        if (files.isEmpty()) return this
        val merged = LinkedHashMap(values)
        loadProps(files).forEach { (k, v) -> merged.putIfAbsent(k, v) }
        return Config(merged, overrides)
    }

    fun hasPlaceholder(raw: String) = PLACEHOLDER.containsMatchIn(raw)

    private fun relaxed(key: String) = key.replace('_', '-').lowercase()

    companion object {
        private val PLACEHOLDER = Regex("""\$\{([^:{}$]+)(:([^{}$]*))?}""")
        private val PLACEHOLDER_ANY = Regex("""\$\{([^:{}$]+)""")

        /** --props 파일들: .properties / .yml / .env(KEY=VALUE 줄) */
        fun loadProps(files: List<File>): Map<String, String> {
            val out = LinkedHashMap<String, String>()
            for (f in files) when (f.extension) {
                "yml", "yaml" -> yaml.readerFor(JsonNode::class.java).readValues<JsonNode>(f).readAll().forEach { flatten("", it, out) }
                "properties" -> java.util.Properties().apply { f.inputStream().use { load(it) } }.forEach { (k, v) -> out.putIfAbsent(k.toString(), v.toString()) }
                else -> f.readLines().map { it.trim().removePrefix("export ") }.filter { it.isNotEmpty() && !it.startsWith("#") && '=' in it }
                    .forEach { l -> out.putIfAbsent(l.substringBefore('=').trim(), l.substringAfter('=').trim().removeSurrounding("\"").removeSurrounding("'")) }
            }
            return out
        }
        private val yaml = ObjectMapper(YAMLFactory())

        fun load(files: List<File>, overrides: Map<String, String> = emptyMap()): Config {
            val base = mutableMapOf<String, String>()
            val profiles = mutableMapOf<String, String>()
            // 기본 파일(application.yml) 먼저, 그다음 프로파일 파일
            files.sortedBy { if (it.nameWithoutExtension.contains('-')) 1 else 0 }.forEach { f ->
                val target = if (f.nameWithoutExtension.contains('-')) profiles else base
                runCatching {
                    if (f.extension == "properties") {
                        java.util.Properties().apply { f.inputStream().use { load(it) } }
                            .forEach { (k, v) -> target.putIfAbsent(k.toString(), v.toString()) }
                    } else {
                        // 멀티 도큐먼트(---) 지원
                        yaml.readerFor(JsonNode::class.java).readValues<JsonNode>(f).readAll()
                            .forEach { flatten("", it, target) }
                    }
                }
            }
            profiles.forEach { (k, v) -> base.putIfAbsent(k, v) }
            return Config(base, overrides)
        }

        private fun flatten(prefix: String, node: JsonNode?, out: MutableMap<String, String>) {
            when {
                node == null || node.isNull -> {}
                node.isObject -> node.fields().forEach { (k, v) -> flatten(if (prefix.isEmpty()) k else "$prefix.$k", v, out) }
                node.isArray -> {
                    node.forEachIndexed { i, v -> flatten("$prefix[$i]", v, out) }
                    if (node.all { it.isValueNode }) out.putIfAbsent(prefix, node.joinToString(",") { it.asText() })
                }
                else -> out.putIfAbsent(prefix, node.asText())
            }
        }
    }
}
