package kci.input

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File

/**
 * application*.yml 을 평탄화한 설정. 기본 파일 값이 우선이고, 기본에 없는 키만 프로파일 파일 값으로 채운다.
 * ${key:default} 플레이스홀더를 치환한다.
 */
class Config(private val values: Map<String, String>) {
    operator fun get(key: String): String? = values[key]

    /** "${a.b:dflt}-suffix" 같은 문자열을 치환. 치환 못한 플레이스홀더가 남으면 null. */
    fun resolve(raw: String): String? {
        var s = raw
        repeat(5) {
            val m = PLACEHOLDER.find(s) ?: return s
            val key = m.groupValues[1]
            val dflt = m.groupValues.getOrNull(3)?.takeIf { m.groups[2] != null }
            val v = values[key] ?: values[relaxed(key)] ?: dflt ?: return null
            s = s.replaceRange(m.range, v)
        }
        return if (PLACEHOLDER.containsMatchIn(s)) null else s
    }

    fun hasPlaceholder(raw: String) = PLACEHOLDER.containsMatchIn(raw)

    private fun relaxed(key: String) = key.replace('_', '-').lowercase()

    companion object {
        private val PLACEHOLDER = Regex("""\$\{([^:}]+)(:([^}]*))?}""")
        private val yaml = ObjectMapper(YAMLFactory())

        fun load(files: List<File>): Config {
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
            return Config(base)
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
