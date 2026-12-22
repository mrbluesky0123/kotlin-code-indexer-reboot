package kci.input

import kci.scan.ClassRepo
import kci.spring.Ann
import kci.spring.anns
import java.io.File
import java.util.jar.JarInputStream
import java.util.zip.ZipFile

/**
 * @PropertySource("classpath:x.yml") 로 따로 지정한 설정 파일을 찾는다 (Spring 표준 기능, 카프카 전용 아님).
 * Spring 처럼 application.yml 보다 우선순위가 낮다 (없는 키만 채움).
 *
 * 찾는 곳: 앱이 쓰는 모듈들의 src/main/resources, build/resources/main → bootJar 의 BOOT-INF/classes, BOOT-INF/lib 의 jar
 * 경로에 ${...} 가 있으면 설정으로 풀고, 못 풀면 그 자리를 와일드카드로 보고 맞는 파일을 이름순으로 쓴다 (노트에 남김).
 */
object PropertySources {
    private const val PROPERTY_SOURCE = "org/springframework/context/annotation/PropertySource"
    private const val PROPERTY_SOURCES = "org/springframework/context/annotation/PropertySources"
    private val PH = Regex("""\$\{[^}]*}""")

    data class Result(val files: List<File>, val notes: List<String>)

    fun find(repo: ClassRepo, modules: List<Module>, bootJars: List<File>, config: Config): Result {
        val files = mutableListOf<File>()
        val notes = mutableListOf<String>()
        val roots = modules.flatMap { listOf(File(it.dir, "src/main/resources"), File(it.dir, "build/resources/main")) }.filter { it.isDirectory }
        val locations = LinkedHashMap<String, String>()   // location → 선언한 클래스
        for (c in repo.classes.values) {
            val anns = c.node.anns()
            val ps = anns.filter { it.type == PROPERTY_SOURCE } +
                anns.filter { it.type == PROPERTY_SOURCES }.flatMap { (it.values["value"] as? List<*>).orEmpty().filterIsInstance<Ann>() }
            for (a in ps) for (loc in a.strings("value")) locations.putIfAbsent(loc, c.name.replace('/', '.'))
        }
        for ((loc, owner) in locations) {
            val path0 = loc.removePrefix("classpath*:").removePrefix("classpath:").removePrefix("file:").trimStart('/')
            val path = config.resolve(path0) ?: path0
            fun glob(p: String, why: String): File? {
                val rx = Regex(p.split(PH).joinToString("[^/]*") { Regex.escape(it) })
                val hits = roots.flatMap { r -> r.walkTopDown().filter { it.isFile && rx.matches(it.relativeTo(r).invariantSeparatorsPath) }.toList() }
                    .distinctBy { it.name }.sortedBy { it.name }
                if (hits.isNotEmpty()) notes += "@PropertySource '$loc' ($owner): $why ${hits.joinToString { it.name }} 중 ${hits.first().name} 를 씀 (--profile 로 환경을 고르세요)"
                return hits.firstOrNull()
            }
            val exact = if (PH.containsMatchIn(path)) null else roots.map { File(it, path) }.firstOrNull { it.isFile } ?: fromJars(bootJars, path)
            val found = exact
                ?: if (PH.containsMatchIn(path)) glob(path, "경로의 변수를 못 풀어서")
                else if (PH.containsMatchIn(path0)) glob(path0, "$path 가 없어서 (프로필 이름이 다른 듯)")
                else null
            if (found == null) notes += "@PropertySource '$loc' ($owner): 파일을 못 찾음"
            else { files += found; notes += "@PropertySource '$loc' ($owner) → ${found.name} 읽음" }
        }
        return Result(files.distinct(), notes)
    }

    /** bootJar 안에서 찾으면 임시 파일로 꺼낸다 (확장자 유지: yml/properties 판별용) */
    private fun fromJars(bootJars: List<File>, path: String): File? {
        for (jar in bootJars) runCatching {
            ZipFile(jar).use { zip ->
                zip.getEntry("BOOT-INF/classes/$path")?.let { e -> return temp(path, zip.getInputStream(e).readBytes()) }
                for (e in zip.entries().asSequence().filter { it.name.startsWith("BOOT-INF/lib/") && it.name.endsWith(".jar") }) {
                    JarInputStream(zip.getInputStream(e)).use { jis ->
                        generateSequence { jis.nextJarEntry }.firstOrNull { it.name == path }?.let { return temp(path, jis.readBytes()) }
                    }
                }
            }
        }
        return null
    }

    private fun temp(path: String, bytes: ByteArray): File =
        File.createTempFile("kci-ps-", "-" + path.substringAfterLast('/')).apply { deleteOnExit(); writeBytes(bytes) }
}
