package kci.scan

import org.objectweb.asm.ClassReader
import org.objectweb.asm.Opcodes
import org.objectweb.asm.tree.ClassNode
import org.objectweb.asm.tree.MethodNode
import java.io.File
import java.io.InputStream
import java.util.jar.JarInputStream
import java.util.zip.ZipFile

/** 분석 대상 클래스 (프로젝트 또는 사내 공통 jar). 코드까지 전부 읽는다. */
class LoadedClass(val node: ClassNode, val origin: String, val module: String? = null, val file: java.io.File? = null) {
    val name: String get() = node.name
    val isInterface get() = node.access and Opcodes.ACC_INTERFACE != 0
    val isEnum get() = node.access and Opcodes.ACC_ENUM != 0
    val isAbstract get() = node.access and Opcodes.ACC_ABSTRACT != 0
    val isSynthetic get() = node.access and Opcodes.ACC_SYNTHETIC != 0
    fun method(name: String, desc: String): MethodNode? = node.methods.firstOrNull { it.name == name && it.desc == desc }
}

/** 라이브러리 클래스는 계층 조회용 헤더만 보관한다. */
class ClassHeader(val name: String, val superName: String?, val interfaces: List<String>, val access: Int, val methods: Set<String>, val signature: String? = null)

/**
 * 클래스 저장소.
 *  - project : build/classes 의 클래스
 *  - internal lib : bootJar 의 BOOT-INF/lib 중 basePackage 로 시작하는 클래스를 가진 jar (사내 공통 라이브러리)
 *  - 나머지 라이브러리 / JDK : 헤더만 (상속 계층, Throwable 여부, 상속받은 메서드 위치 판정용)
 */
class ClassRepo(private val basePackages: List<String>) {
    val classes = LinkedHashMap<String, LoadedClass>()
    private val headers = HashMap<String, ClassHeader>()
    private val missing = HashSet<String>()

    fun isBase(internalName: String) = basePackages.any { internalName.startsWith(it) }

    fun loadProjectDir(dir: File, module: String? = null) {
        dir.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { f ->
            f.inputStream().use { addFull(it, "project", module, f) }
        }
    }

    /** 생성 코드(kapt 가 만든 QueryDSL Q클래스 등: build/classes/java/main) — 함수로 보지 않고 계층/시그니처 조회용 헤더만. */
    fun loadHeaderDir(dir: File) {
        dir.walkTopDown().filter { it.isFile && it.extension == "class" }.forEach { f ->
            val h = f.inputStream().use { header(ClassReader(it)) }
            if (h.name !in classes) headers[h.name] = h
        }
    }

    /** bootJar 의 BOOT-INF/lib/\*.jar 를 훑어서 사내 jar 는 전부, 외부 jar 는 헤더만 적재. */
    fun loadBootJar(jar: File) {
        ZipFile(jar).use { zip ->
            for (e in zip.entries().asSequence().filter { it.name.startsWith("BOOT-INF/lib/") && it.name.endsWith(".jar") }) {
                val libName = e.name.substringAfterLast('/')
                val bytesByClass = LinkedHashMap<String, ByteArray>()
                JarInputStream(zip.getInputStream(e)).use { jis ->
                    generateSequence { jis.nextJarEntry }.filter { it.name.endsWith(".class") && !it.name.startsWith("META-INF/") }
                        .forEach { bytesByClass[it.name.removeSuffix(".class")] = jis.readBytes() }
                }
                val internal = bytesByClass.keys.any { isBase(it) }
                bytesByClass.forEach { (name, bytes) ->
                    if (internal && isBase(name)) addFull(bytes.inputStream(), "lib:$libName")
                    else if (name !in headers) headers[name] = header(ClassReader(bytes))
                }
            }
        }
    }

    /** 같은 클래스가 여러 곳에 있을 때 (먼저 읽은 것을 쓰고) 나머지 위치. --explain 에서 알려준다. */
    val duplicates = HashMap<String, MutableList<String>>()
    private fun desc(f: java.io.File) = "${f.path} (컴파일 ${java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(java.time.ZoneId.systemDefault()).format(java.time.Instant.ofEpochMilli(f.lastModified()))})"

    private fun addFull(input: InputStream, origin: String, module: String? = null, file: java.io.File? = null) {
        val node = ClassNode()
        ClassReader(input).accept(node, ClassReader.SKIP_FRAMES)
        if (node.name.endsWith("module-info") || node.name.endsWith("package-info")) return
        val prev = classes[node.name]
        if (prev?.origin == "project") {
            // 같은 클래스가 프로젝트 안 여러 곳에 있으면 (남아 있는 옛 build 폴더 등) 가장 최근에 컴파일된 것을 쓴다
            if (origin == "project" && file != null && prev.file != null && file.lastModified() > prev.file.lastModified()) {
                duplicates.getOrPut(node.name) { mutableListOf() } += desc(prev.file)
                classes[node.name] = LoadedClass(node, origin, module, file)
            } else duplicates.getOrPut(node.name) { mutableListOf() } += (file?.let(::desc) ?: origin)
            return
        }
        classes[node.name] = LoadedClass(node, origin, module, file)
    }

    private fun header(cr: ClassReader): ClassHeader {
        val node = ClassNode()
        cr.accept(node, ClassReader.SKIP_CODE or ClassReader.SKIP_DEBUG or ClassReader.SKIP_FRAMES)
        return ClassHeader(node.name, node.superName, node.interfaces, node.access, node.methods.map { it.name + it.desc }.toSet(), node.signature)
    }

    /** 프로젝트/사내 클래스 또는 라이브러리 헤더. JDK 클래스는 실행 중인 JVM 에서 읽는다. */
    fun header(name: String): ClassHeader? {
        classes[name]?.let { c -> return ClassHeader(c.name, c.node.superName, c.node.interfaces, c.node.access, c.node.methods.map { it.name + it.desc }.toSet(), c.node.signature) }
        headers[name]?.let { return it }
        if (name in missing) return null
        val res = ClassLoader.getSystemResourceAsStream("$name.class")
            ?: ClassRepo::class.java.classLoader.getResourceAsStream("$name.class")
        if (res == null) { missing += name; return null }
        return res.use { header(ClassReader(it)) }.also { headers[name] = it }
    }

    /** 자기 자신 포함 모든 상위 타입 (BFS). */
    fun supertypes(name: String): List<String> {
        val out = LinkedHashSet<String>()
        val queue = ArrayDeque(listOf(name))
        while (queue.isNotEmpty()) {
            val n = queue.removeFirst()
            if (!out.add(n)) continue
            val h = header(n) ?: continue
            h.superName?.let { queue += it }
            queue += h.interfaces
        }
        return out.toList()
    }

    fun isSubtypeOf(name: String, parent: String) = parent in supertypes(name)

    fun isThrowable(name: String): Boolean =
        isSubtypeOf(name, "java/lang/Throwable") ||
            // 헤더를 못 찾는 라이브러리 예외는 이름으로 추정
            (header(name) == null && (name.endsWith("Exception") || name.endsWith("Error")))

    fun isEnum(name: String): Boolean = (header(name)?.access ?: 0) and Opcodes.ACC_ENUM != 0

    /** 메서드가 실제로 선언된 상위 타입 (상속받은 메서드의 원래 위치). */
    fun declaringType(owner: String, name: String, desc: String): String? =
        supertypes(owner).firstOrNull { header(it)?.methods?.contains(name + desc) == true }
            ?: supertypes(owner).firstOrNull { t -> header(t)?.methods?.any { it.startsWith("$name(") } == true }
}
