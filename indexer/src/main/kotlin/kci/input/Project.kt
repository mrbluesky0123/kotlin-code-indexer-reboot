package kci.input

import org.objectweb.asm.ClassReader
import org.objectweb.asm.tree.ClassNode
import java.io.File
import java.util.zip.ZipFile

/** 레포 안의 gradle 모듈 하나 (build/classes/kotlin/main 이 있는 디렉터리). */
data class Module(
    val name: String,                 // 레포 루트 기준 경로 (루트 자신이면 루트 디렉터리 이름)
    val dir: File,
    val classDirs: List<File>,
    val sourceRoots: List<File>,
    val resources: List<File>,
    val bootJars: List<File>,
    val generatedClassDirs: List<File> = emptyList(),   // build/classes/java/main (kapt 생성 Q클래스 등)
) {
    val simpleName: String get() = dir.name
}

/** @SpringBootApplication 하나와 거기 들어가는 모듈들. */
data class AppSpec(
    val mainClass: String?,           // internal name. null = 앱을 못 찾아 레포 전체를 한 앱으로 봄
    val module: Module?,
    val modules: List<Module>,        // 자기 모듈 먼저
    val bootJars: List<File>,
    val note: String? = null,         // 의존 모듈을 추정으로 정한 경우 등 리포트용
)

/**
 * 레포를 훑어 모듈과 애플리케이션을 찾는다. 빌드 스크립트는 읽지 않는다.
 *  - 모듈: build/classes/kotlin/main 이 있는 디렉터리
 *  - 앱: 클래스에 @SpringBootApplication 이 붙은 모듈
 *  - 앱이 쓰는 형제 모듈: 그 앱 bootJar 의 BOOT-INF/lib 에 들어 있는 모듈 jar (이름으로 매칭)
 */
object ProjectScanner {
    private const val SPRING_BOOT_APP = "Lorg/springframework/boot/autoconfigure/SpringBootApplication;"
    private val SKIP_DIRS = setOf(".git", ".gradle", "node_modules", ".idea", "out", "src")
    private val CONFIG_FILE = Regex("""(application|bootstrap)(-[\w.-]+)?\.(ya?ml|properties)""")

    fun modules(root: File): List<Module> {
        val classDirs = mutableListOf<File>()
        root.walkTopDown().onEnter { it == root || it.name !in SKIP_DIRS }.filter { it.isDirectory }.forEach { dir ->
            if (dir.invariantSeparatorsPath.endsWith("build/classes/kotlin/main")) classDirs += dir
        }
        return classDirs.groupBy { it.parentFile.parentFile.parentFile.parentFile }.map { (dir, cds) ->
            val rel = dir.relativeTo(root).invariantSeparatorsPath
            val src = File(dir, "src/main/kotlin").takeIf { it.isDirectory }
            val res = File(dir, "src/main/resources").listFiles()?.filter { it.isFile && CONFIG_FILE.matches(it.name) }.orEmpty().sortedBy { it.name }
            val jars = File(dir, "build/libs").listFiles()?.filter { it.extension == "jar" && !it.name.endsWith("-plain.jar") && isBootJar(it) }.orEmpty().sortedBy { it.name }
            val gen = listOfNotNull(File(dir, "build/classes/java/main").takeIf { it.isDirectory })
            Module(rel.ifEmpty { root.name }, dir, cds.sortedBy { it.path }, listOfNotNull(src), res, jars, gen)
        }.sortedBy { it.name }
    }

    fun apps(root: File, explicitBootJars: List<File>): List<AppSpec> {
        val mods = modules(root)
        val appMods = mods.mapNotNull { m -> mainClassOf(m)?.let { m to it } }
        if (appMods.isEmpty()) {
            // 라이브러리 레포 등: 레포 전체를 한 앱으로
            return listOf(AppSpec(null, null, mods, explicitBootJars.ifEmpty { mods.flatMap { it.bootJars } }))
        }
        val appSet = appMods.map { it.first }.toSet()
        val libMods = mods.filter { it !in appSet }
        return appMods.map { (m, main) ->
            val jars = if (appMods.size == 1 && explicitBootJars.isNotEmpty()) explicitBootJars else m.bootJars
            val libJarNames = jars.flatMap { libJarNames(it) }
            if (jars.isEmpty()) {
                AppSpec(main, m, listOf(m) + libMods, jars,
                    note = "bootJar 가 없어 레포 안 라이브러리 모듈(${libMods.joinToString { it.name }})을 모두 포함한 것으로 봄. 정확히 하려면 bootJar 까지 빌드")
            } else {
                // jar 하나에 이름이 맞는 모듈이 여럿이면(order / order-core) 가장 긴 이름
                val deps = libJarNames.mapNotNull { j -> libMods.filter { jarMatches(j, it.simpleName) }.maxByOrNull { it.simpleName.length } }.distinct()
                AppSpec(main, m, listOf(m) + deps, jars)
            }
        }
    }

    /** order-core-0.0.1-SNAPSHOT-plain.jar / order-core-1.0.jar / order-core.jar 가 모듈 order-core 의 jar 인가 */
    fun jarMatches(jar: String, module: String): Boolean {
        val base = jar.removeSuffix(".jar")
        if (base == module || base == "$module-plain") return true
        if (!base.startsWith("$module-")) return false
        val rest = base.removePrefix("$module-")
        return rest.firstOrNull()?.isDigit() == true || rest == "plain" || rest.startsWith("SNAPSHOT") || rest.startsWith("unspecified")
    }

    private fun libJarNames(bootJar: File): List<String> = runCatching {
        ZipFile(bootJar).use { z -> z.entries().asSequence().map { it.name }.filter { it.startsWith("BOOT-INF/lib/") && it.endsWith(".jar") }.map { it.substringAfterLast('/') }.toList() }
    }.getOrDefault(emptyList())

    private fun mainClassOf(m: Module): String? {
        for (cd in m.classDirs) {
            val hit = cd.walkTopDown().filter { it.isFile && it.extension == "class" }.firstOrNull { f ->
                runCatching {
                    val node = ClassNode()
                    f.inputStream().use { ClassReader(it).accept(node, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES) }
                    node.visibleAnnotations?.any { it.desc == SPRING_BOOT_APP } == true
                }.getOrDefault(false)
            }
            if (hit != null) return hit.relativeTo(cd).invariantSeparatorsPath.removeSuffix(".class")
        }
        return null
    }

    fun isBootJar(f: File): Boolean = runCatching {
        ZipFile(f).use { z -> z.entries().asSequence().any { it.name.startsWith("BOOT-INF/") } }
    }.getOrDefault(false)
}
