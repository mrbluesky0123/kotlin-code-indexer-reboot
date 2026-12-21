package kci.analysis

import kci.scan.ClassRepo
import kci.scan.LoadedClass
import org.objectweb.asm.Handle
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.InvokeDynamicInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode

/** 사람이 작성한 "진짜 함수" 의 키. desc 는 원본 JVM 디스크립터. */
data class FnKey(val owner: String, val name: String, val desc: String) {
    /** 외부에 보이는 ID: com.company.order.app.OrderService#place(long,long,int) — suspend 의 Continuation 은 제거 */
    val id: String get() = "${owner.toFqn()}#$name(${displayParams().joinToString(",")})"
    fun displayParams(): List<String> = Type.getArgumentTypes(desc).map { it.className }
        .let { if (it.lastOrNull() == "kotlin.coroutines.Continuation") it.dropLast(1) else it }
    val isSuspend get() = Type.getArgumentTypes(desc).lastOrNull()?.className == "kotlin.coroutines.Continuation"
}

fun String.toFqn() = replace('/', '.').replace('$', '.')

/**
 * Kotlin 컴파일러가 만든 부산물을 "진짜 함수" 로 되돌린다. (PoC 에서 바이트코드로 확인한 규칙들)
 *  - 람다           : foo$lambda$0 (invokedynamic 대상) → 그 invokedynamic 을 가진 함수
 *  - 익명/코루틴 클래스 : EnclosingMethod 속성 → 감싸는 함수 (launch { } 의 SuspendLambda, object : X { } 등)
 *  - 기본 인자       : foo$default → foo
 *  - suspend 위임    : foo$suspendImpl → foo (Spring allopen 으로 open 된 클래스에서 생김)
 *  - 접근자          : access$xxx → 노이즈(호출 지점에서 실제 대상으로 치환)
 *  - bridge/synthetic: 제외
 */
class Normalizer(private val repo: ClassRepo) {
    /** 클래스별: 람다 합성 메서드 이름 -> 그것을 invokedynamic 으로 참조하는 메서드 */
    private val lambdaParents = HashMap<String, MutableMap<String, MethodNode>>()
    private val cache = HashMap<Triple<String, String, String>, FnKey?>()

    init {
        for (c in repo.classes.values) {
            val map = HashMap<String, MethodNode>()
            for (m in c.node.methods) for (insn in m.instructions) {
                if (insn is InvokeDynamicInsnNode) insn.bsmArgs.filterIsInstance<Handle>()
                    .filter { it.owner == c.name && it.name != m.name }
                    .forEach { map.putIfAbsent(it.name + it.desc, m) }
            }
            lambdaParents[c.name] = map
        }
    }

    /** (클래스, 메서드) 가 속한 진짜 함수. null 이면 노이즈. */
    fun realOf(owner: String, m: MethodNode): FnKey? = cache.getOrPut(Triple(owner, m.name, m.desc)) { compute(owner, m, 0) }

    fun realOf(owner: String, name: String, desc: String): FnKey? {
        val m = repo.classes[owner]?.method(name, desc) ?: return FnKey(owner, name, desc)
        return realOf(owner, m)
    }

    private fun compute(owner: String, m: MethodNode, depth: Int): FnKey? {
        if (depth > 8) return null
        val c = repo.classes[owner] ?: return FnKey(owner, m.name, m.desc)

        // 1) 익명 클래스 / 코루틴 람다 클래스: 감싸는 함수로
        if (c.node.outerClass != null) {
            val (eo, em) = enclosing(c) ?: return null
            return realOfDepth(eo, em, depth + 1)
        }

        // 2) 람다 합성 메서드
        if (isLambdaName(m.name)) {
            lambdaParents[owner]?.get(m.name + m.desc)?.let { parent -> return realOfDepth(owner, parent, depth + 1) }
            val base = m.name.substringBefore("\$lambda").removePrefix("lambda\$")
            c.node.methods.firstOrNull { it.name == base }?.let { return realOfDepth(owner, it, depth + 1) }
            return null
        }
        // 3) 기본 인자 / suspend 위임
        if (m.name.endsWith("\$default") || m.name.endsWith("\$suspendImpl")) {
            val base = m.name.removeSuffix("\$default").removeSuffix("\$suspendImpl")
            baseMethod(c, base, m)?.let { return realOfDepth(owner, it, depth + 1) }
            return null
        }
        if (m.name.startsWith("access\$")) return null
        if (m.access and (Opcodes.ACC_BRIDGE or Opcodes.ACC_SYNTHETIC) != 0 && !isReifiedInline(m)) return null
        if (m.name == "<clinit>") return null
        return FnKey(owner, m.name, m.desc)
    }

    /**
     * reified 타입 파라미터가 있는 inline 함수: Java 에서 못 부르게 ACC_SYNTHETIC 으로 컴파일되지만 사람이 작성한 함수다.
     * 자기 본문에 `$i$f$<자기 이름>` 표시 변수가 있다.
     */
    fun isReifiedInline(m: MethodNode): Boolean =
        m.access and Opcodes.ACC_BRIDGE == 0 && m.access and Opcodes.ACC_SYNTHETIC != 0 &&
            m.localVariables?.any { it.name == "\$i\$f\$${m.name}" } == true

    private fun realOfDepth(owner: String, m: MethodNode, depth: Int) = compute(owner, m, depth)

    /** EnclosingMethod 가 있는 익명 클래스면 (감싸는 클래스, 감싸는 메서드). 메서드를 못 찾으면 클래스 <init>. */
    private fun enclosing(c: LoadedClass): Pair<String, MethodNode>? {
        val n = c.node
        val outer = repo.classes[n.outerClass ?: return null] ?: return null
        val em = if (n.outerMethod != null) outer.method(n.outerMethod, n.outerMethodDesc)
        else outer.node.methods.firstOrNull { it.name == "<init>" }
        return em?.let { outer.name to it }
    }

    private fun baseMethod(c: LoadedClass, base: String, synthetic: MethodNode): MethodNode? {
        val candidates = c.node.methods.filter { it.name == base && it.access and Opcodes.ACC_SYNTHETIC == 0 }
        if (candidates.size <= 1) return candidates.firstOrNull()
        // 오버로드가 여럿이면 파라미터 접두가 일치하는 것
        val sArgs = Type.getArgumentTypes(synthetic.desc).toList()
        return candidates.firstOrNull { cand ->
            val cArgs = Type.getArgumentTypes(cand.desc).toList()
            sArgs.drop(1).take(cArgs.size) == cArgs || sArgs.take(cArgs.size) == cArgs
        } ?: candidates.first()
    }

    fun isLambdaName(name: String) = name.contains("\$lambda") || name.startsWith("lambda\$")

    /** 익명 클래스(람다/코루틴/object 식)인가 — 이 클래스 자체는 노드로 만들지 않는다. */
    fun isAnonymous(c: LoadedClass) = c.node.outerClass != null  // EnclosingMethod 속성은 로컬/익명 클래스에만 붙는다

    /** launch { } / async { } 로 실행되는 코루틴 람다 클래스인가 */
    fun isAsyncCoroutineClass(c: LoadedClass): Boolean {
        if (c.node.superName != "kotlin/coroutines/jvm/internal/SuspendLambda") return false
        val outer = repo.classes[c.node.outerClass ?: return false] ?: return false
        val em = c.node.outerMethod?.let { outer.method(it, c.node.outerMethodDesc) } ?: return false
        // 감싸는 메서드에서 이 클래스를 생성한 뒤 launch/async 로 넘기는지
        var created = false
        for (insn in em.instructions) {
            if (insn is MethodInsnNode && insn.owner == c.name && insn.name == "<init>") created = true
            if (created && insn is MethodInsnNode && insn.owner.startsWith("kotlinx/coroutines/") &&
                (insn.name.startsWith("launch") || insn.name.startsWith("async"))) return true
        }
        return false
    }

    /**
     * 호출 대상이 노이즈인가 (그래프에서 뺄 호출).
     *  - 단순 getter/setter (본문이 필드 읽기/쓰기뿐)
     *  - data class 생성 메서드 (componentN, copy, equals, hashCode, toString)
     */
    fun isNoiseCallee(owner: String, name: String, desc: String): Boolean {
        if (name.matches(Regex("component\\d+")) || name == "copy" || name == "copy\$default") return true
        if (name in setOf("equals", "hashCode", "toString")) return true
        // when(enum) 은 $WhenMappings + ordinal() 로 컴파일된다: 분기 구현 세부라 호출로 보지 않는다
        if ((name == "ordinal" && desc == "()I") || owner.endsWith("\$WhenMappings")) return true
        // 부모 클래스에 선언된 프로퍼티 getter 도 있으니 (예: Pet#getName 은 NamedEntity 에 선언) 상속 계층을 따라 찾는다
        val m = repo.supertypes(owner).firstNotNullOfOrNull { repo.classes[it]?.method(name, desc) } ?: return false
        return isTrivialAccessor(m)
    }

    private fun isTrivialAccessor(m: MethodNode): Boolean {
        if (!(m.name.startsWith("get") || m.name.startsWith("set") || m.name.startsWith("is"))) return false
        val real = m.instructions.toArray().filter { it.opcode >= 0 }
        val hasField = real.any { it is FieldInsnNode }
        // null 체크(Intrinsics.checkNotNull*, lateinit 미초기화 예외)는 무시, areEqual 같은 비교는 로직으로 본다
        val hasCall = real.any { it is MethodInsnNode && !(it.owner == "kotlin/jvm/internal/Intrinsics" && (it.name.startsWith("check") || it.name.startsWith("throw"))) }
        // 분기가 있으면 계산 로직이 있는 getter (예: val isNew get() = id == null) → 남긴다
        // lateinit getter 는 "null 이면 미초기화 예외" 분기 하나를 갖는다 → 그건 로직으로 보지 않는다
        val lateinit = real.any { it is MethodInsnNode && it.owner == "kotlin/jvm/internal/Intrinsics" && it.name == "throwUninitializedPropertyAccessException" }
        val hasBranch = real.any { it is org.objectweb.asm.tree.JumpInsnNode && !(lateinit && (it.opcode == Opcodes.IFNULL || it.opcode == Opcodes.IFNONNULL)) }
        return hasField && !hasCall && !hasBranch && real.size <= (if (lateinit) 12 else 8)
    }

    /** access$foo 접근자의 실제 대상. 필드 접근자면 null. */
    fun accessorTarget(owner: String, name: String, desc: String): MethodInsnNode? {
        val m = repo.classes[owner]?.method(name, desc) ?: return null
        val calls = m.instructions.toArray().filterIsInstance<MethodInsnNode>().filter { !it.owner.startsWith("kotlin/jvm/internal/") }
        return calls.singleOrNull()
    }
}

/**
 * SMAP(SourceDebugExtension) 으로 "자기 파일 줄" 범위를 구한다.
 * inline 함수 본문이 펼쳐진 부분은 가짜 줄번호(파일 길이 너머)를 갖는다 → 그 부분의 호출은 호출자에 귀속하지 않는다.
 */
class OwnLines(smap: String?) {
    private val ranges: List<IntRange>? = smap?.let { parse(it) }
    fun contains(line: Int?): Boolean = line == null || ranges == null || ranges.any { line in it }

    companion object {
        /** SMAP *S Kotlin 의 *F 에 적힌 클래스들 (1번 = 자기 파일 제외): 이 클래스에 인라인된 코드가 온 곳 */
        fun inlinedClasses(smap: String?): Set<String> {
            if (smap == null) return emptySet()
            val lines = smap.lines()
            val s = lines.indexOf("*S Kotlin").takeIf { it >= 0 } ?: return emptySet()
            val out = mutableSetOf<String>()
            var i = s + 2
            while (i < lines.size && !lines[i].startsWith("*")) {
                val l = lines[i]
                if (l.startsWith("+ ") && !l.startsWith("+ 1 ")) lines.getOrNull(i + 1)?.let { out += it.trim(); i++ }
                i++
            }
            return out
        }

        private fun parse(smap: String): List<IntRange>? {
            val lines = smap.lines()
            val s = lines.indexOf("*S Kotlin").takeIf { it >= 0 } ?: return null
            val l = lines.subList(s, lines.size).indexOf("*L").takeIf { it >= 0 }?.plus(s) ?: return null
            val out = mutableListOf<IntRange>()
            // 형식: inStart#fileId,count:outStart,increment  (일부 생략 가능)
            val re = Regex("""(\d+)(?:#(\d+))?(?:,(\d+))?:(\d+)(?:,(\d+))?""")
            var lastFile = 1
            for (line in lines.drop(l + 1)) {
                if (line.startsWith("*")) break
                val m = re.matchEntire(line.trim()) ?: continue
                val fileId = m.groupValues[2].takeIf { it.isNotEmpty() }?.toInt() ?: lastFile
                lastFile = fileId
                val count = m.groupValues[3].takeIf { it.isNotEmpty() }?.toInt() ?: 1
                val outStart = m.groupValues[4].toInt()
                val inc = m.groupValues[5].takeIf { it.isNotEmpty() }?.toInt() ?: 1
                if (fileId == 1) out += outStart until outStart + count * inc
            }
            return out.ifEmpty { null }
        }
    }
}
