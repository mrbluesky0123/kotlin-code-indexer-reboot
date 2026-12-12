package kci.input

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.dataformat.yaml.YAMLFactory
import java.io.File

/**
 * 서비스 레포에서 인덱싱 입력을 모은다. 회사 build.gradle 은 건드리지 않고, 이미 빌드된 산출물만 읽는다.
 *  - 모든 서브모듈의 build/classes/kotlin/main
 *  - bootJar (BOOT-INF/lib 안의 사내 공통 jar, 라이브러리 클래스 계층 조회용)
 *  - src/main/resources/application*.yml|properties
 *  - src/main/kotlin 소스 (함수 소스 매핑용)
 */
class Inputs(
    val projectRoot: File,
    val classDirs: List<File>,
    val bootJars: List<File>,
    val sourceRoots: List<File>,
    val config: Config,
) {
    companion object {
        private val SKIP_DIRS = setOf(".git", ".gradle", "node_modules", ".idea", "out")

        fun discover(root: File, explicitBootJars: List<File>): Inputs {
            val classDirs = mutableListOf<File>()
            val sourceRoots = mutableListOf<File>()
            val resourceFiles = mutableListOf<File>()
            val bootJars = explicitBootJars.toMutableList()

            root.walkTopDown()
                .onEnter { it.name !in SKIP_DIRS }
                .filter { it.isDirectory }
                .forEach { dir ->
                    val p = dir.invariantSeparatorsPath
                    when {
                        p.endsWith("build/classes/kotlin/main") -> classDirs += dir
                        p.endsWith("src/main/kotlin") -> sourceRoots += dir
                        p.endsWith("src/main/resources") ->
                            dir.listFiles()?.filter { f -> f.name.matches(Regex("""(application|bootstrap)(-[\w.-]+)?\.(ya?ml|properties)""")) }
                                ?.let { resourceFiles += it }
                        explicitBootJars.isEmpty() && p.endsWith("build/libs") ->
                            dir.listFiles()?.filter { f -> f.extension == "jar" && !f.name.endsWith("-plain.jar") && isBootJar(f) }
                                ?.let { bootJars += it }
                    }
                }
            return Inputs(root, classDirs.sortedBy { it.path }, bootJars, sourceRoots, Config.load(resourceFiles))
        }

        private fun isBootJar(f: File): Boolean = runCatching {
            java.util.zip.ZipFile(f).use { z -> z.getEntry("BOOT-INF/lib/") != null || z.entries().asSequence().any { it.name.startsWith("BOOT-INF/lib/") } }
        }.getOrDefault(false)
    }
}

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
