package kci.analysis

import kci.input.Config
import kci.output.*
import kci.scan.ClassRepo
import kci.scan.LoadedClass
import kci.source.SourceMapper
import kci.spring.*
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.LineNumberNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import java.time.Instant

/** 호출 지점 하나. 인자 출처는 필요할 때 계산한다. */
class CallSite(
    val from: FnKey,
    val inClass: LoadedClass,
    val inMethod: MethodNode,
    val insn: MethodInsnNode,
    val line: Int?,
    val flow: MethodFlow,
) {
    val owner: String get() = insn.owner
    val name: String get() = insn.name
    val desc: String get() = insn.desc
    val args: List<Set<V>> by lazy { flow.args(insn) }
    fun newInsnOf() = flow.newInsnOf(insn)

    /** $default / $suspendImpl 같은 static 합성 메서드는 0번 파라미터가 리시버라서 한 칸 당긴다. */
    fun normalizeParam(p: V.Param): V.Param {
        val static = inMethod.access and Opcodes.ACC_STATIC != 0
        val shifted = static && (inMethod.name.endsWith("\$default") || inMethod.name.endsWith("\$suspendImpl"))
        return if (shifted) V.Param(p.index - 1, p.type) else p
    }
}

/** Kafka 발행 1건. topic/payload 에 Param 이 남아 있으면 아직 호출자 쪽에서 채워야 하는 "요약". */
data class KafkaUse(val from: FnKey, val topic: Set<V>, val payload: Set<V>, val line: Int?, val viaFunction: FnKey?)

private const val SCHEDULED = "org/springframework/scheduling/annotation/Scheduled"
private const val SCHEDULES = "org/springframework/scheduling/annotation/Schedules"
private const val QUERYDSL_ENTITY_PATH = "com/querydsl/core/types/dsl/EntityPathBase"
private val QUERYDSL_FACTORIES = listOf("com/querydsl/jpa/JPQLQueryFactory", "com/querydsl/jpa/impl/JPAQueryFactory", "com/querydsl/sql/SQLQueryFactory")

private const val CONFIG_PROPS = "org/springframework/boot/context/properties/ConfigurationProperties"

class Indexer(
    private val repo: ClassRepo,
    private val config: Config,
    private val sources: SourceMapper?,
    private val service: String,
    private val gitSha: String?,
    private val indexerVersion: String,
) {
    private val norm = Normalizer(repo)
    private val callSites = mutableListOf<CallSite>()
    private val fnLines = HashMap<FnKey, MutableList<Int>>()
    private val enumRefs = HashMap<FnKey, MutableSet<V.EnumConst>>()
    private val typeRefs = HashMap<FnKey, MutableSet<String>>()       // 함수 안에서 필드/생성으로 참조한 타입 (QueryDSL Q클래스 판정용)
    private val inlineCalls = mutableListOf<Triple<FnKey, String, Int?>>()   // (from, inline 함수 이름, line)
    private val inlinedFrom = HashMap<FnKey, MutableSet<String>>()            // from → SMAP 에 적힌, 인라인된 코드의 클래스들
    private val declared = LinkedHashMap<FnKey, Pair<LoadedClass, MethodNode>>()
    private val referenced = LinkedHashMap<FnKey, String?>()                   // 선언 안 됐지만 호출되는 함수 -> 실제 선언 타입
    private val unresolved = mutableListOf<UnresolvedOut>()
    /** 출발점이 함수 노드가 아니라서(생성자 등) 버린 호출/throw 수. 리포트용. */
    var droppedNonFunction = 0; private set

    fun run(): Graph {
        collect()
        val calls = buildCalls()
        val overrides = buildOverrides()
        val (throws, throwsEx) = buildThrows()
        val ports = mutableListOf<PortOut>()
        ports += httpPorts()
        ports += webClientPorts()
        ports += kafkaOutPorts()
        ports += kafkaInPorts()
        ports += scheduledPorts()
        val eventEdges = springEventEdges()
        val wiring = SpringWiring(repo, norm, callSites, { it in declared }, { declared.keys.toList() }, unresolved,
            config["server.servlet.context-path"]).edges(ports)
        val handlers = exceptionHandlers()
        val errorEnums = (throws.map { it.errorCode.substringBefore('#') } + handlers.flatMap { h -> h.errorCodes.map { it.substringBefore('#') } }).toSet()
        val errorCodes = errorCodes(errorEnums)
        val (repos, access) = repositories(calls)

        // 출발점이 함수 노드가 아닌 기록(생성자 <init> / static 초기화 등에서 나가는 호출·throw)은 버린다.
        // 생성자는 노드로 만들지 않기로 했으므로, 남겨두면 Neo4j 에서 출발 노드 없는 엣지가 된다.
        val functions = functionsOut()
        val fnIds = functions.mapTo(HashSet()) { it.id }
        val allCalls = (calls + eventEdges).filter { it.from in fnIds && it.to in fnIds }
        for (c in calls + eventEdges) if (Explain.on(c.from) && (c.from !in fnIds || c.to !in fnIds))
            Explain.log(c.from, c.line, Explain.short(c.to), "빠짐: " + if (c.from !in fnIds) "부르는 쪽이 함수 노드가 아님 (생성자·init 블록·프로퍼티 초기화 등)" else "받는 쪽이 함수 노드가 아님")
        val applies = wiring.filter { it.from in fnIds && it.to in fnIds }.map { w ->
            val d = w.detail.orEmpty()
            WiringOut(target = w.from, component = w.to, kind = w.kind, componentClass = d["component"] as String,
                phase = d["phase"] as String?, pattern = d["pattern"] as String?, advice = d["advice"] as String?, pointcut = d["pointcut"] as String?)
        }
        droppedNonFunction = (calls + eventEdges + wiring).size - allCalls.size - applies.size +
            throws.count { it.from !in fnIds } + throwsEx.count { it.from !in fnIds }

        // 이 앱에서 성립하는 관계: applications = [service]. 여러 앱 결과는 GraphMerger 가 합친다.
        val app = listOf(service)
        return Graph(
            project = service,
            gitSha = gitSha,
            indexedAt = Instant.now().toString(),
            indexerVersion = indexerVersion,
            applications = emptyList(),
            classes = classesOut(),
            functions = functions,
            calls = allCalls.distinct().sortedWith(compareBy({ it.from }, { it.line ?: 0 }, { it.to })).map { it.copy(applications = app) },
            wiring = applies.distinct().sortedWith(compareBy({ it.target }, { it.kind }, { it.component })).map { it.copy(applications = app) },
            overrides = overrides.distinct().sortedBy { it.iface + it.impl }.map { it.copy(applications = app) },
            errorCodes = errorCodes.sortedBy { it.id },
            throws = throws.filter { it.from in fnIds }.distinct().sortedWith(compareBy({ it.from }, { it.line ?: 0 })).map { it.copy(applications = app) },
            throwsException = throwsEx.filter { it.from in fnIds }.distinct().sortedBy { it.from }.map { it.copy(applications = app) },
            exceptionHandlers = handlers.sortedBy { it.fn }.map { it.copy(applications = app) },
            repositories = repos.sortedBy { it.id },
            entityAccess = access.filter { it.from in fnIds }.distinct().sortedWith(compareBy({ it.from }, { it.repository }, { it.method })).map { it.copy(applications = app) },
            ports = ports.filter { it.fn in fnIds }.distinct().sortedWith(compareBy({ it.kind }, { it.dir }, { it.fn })).map { it.copy(applications = app) },
            unresolved = unresolved.distinct().sortedBy { it.toString() }.map { it.copy(applications = app) },
        )
    }

    // ------------------------------------------------------------------ 1. 수집

    private fun collect() {
        for (c in repo.classes.values) {
            val own = OwnLines(c.node.sourceDebug)
            for (m in c.node.methods) {
                val real = norm.realOf(c.name, m)
                if (real == null) {
                    val calls = m.instructions.toArray().filterIsInstance<MethodInsnNode>().filter { repo.isBase(it.owner) }
                    if (calls.isNotEmpty() && Explain.on(c.name.toFqn() + "#" + m.name))
                        for (ci in calls) Explain.log(c.name.toFqn() + "#" + m.name + "()", null, "${ci.owner.substringAfterLast('/')}.${ci.name}",
                            "빠짐: 이 코드(${c.name.substringAfterLast('/')}.${m.name})가 어느 함수에 속하는지 못 찾음")
                    continue
                }
                if (!norm.isAnonymous(c) && real == FnKey(c.name, m.name, m.desc) && isUserFunction(c, m)) declared[real] = c to m
                if (Explain.on(real.id)) explainMethod(c, m, real, own)
                val flow = MethodFlow(c.name, m, repo)
                var line: Int? = null
                for (insn in m.instructions) {
                    when (insn) {
                        is LineNumberNode -> { line = insn.line; if (own.contains(insn.line)) fnLines.getOrPut(real) { mutableListOf() } += insn.line }
                        is MethodInsnNode -> if (own.contains(line)) callSites += CallSite(real, c, m, insn, line, flow)
                            else if (Explain.on(real.id) && repo.isBase(insn.owner))
                                Explain.log(real.id, line, "${insn.owner.substringAfterLast('/')}.${insn.name}", "빠짐: 다른 파일에서 인라인된 줄로 판단 (SMAP)")
                        is FieldInsnNode -> {
                            if (insn.opcode == Opcodes.GETSTATIC && insn.desc == "L${insn.owner};" && repo.isEnum(insn.owner))
                                enumRefs.getOrPut(real) { mutableSetOf() } += V.EnumConst(insn.owner, insn.name)
                            if (own.contains(line)) typeRefs.getOrPut(real) { mutableSetOf() }.let { r -> r += insn.owner; Type.getType(insn.desc).takeIf { it.sort == Type.OBJECT }?.let { r += it.internalName } }
                        }
                        is org.objectweb.asm.tree.TypeInsnNode -> if (insn.opcode == Opcodes.NEW && own.contains(line)) typeRefs.getOrPut(real) { mutableSetOf() } += insn.desc
                    }
                }
                // inline 함수 호출 흔적: $i$f$<함수명> 지역변수
                m.localVariables?.filter { it.name.startsWith("\$i\$f\$") }?.forEach { lv ->
                    if (lv.name == "\$i\$f\$${m.name}") return@forEach   // inline 함수 자기 자신의 표시 변수
                    val ln = lineAt(m, lv.start)
                    inlineCalls += Triple(real, lv.name.removePrefix("\$i\$f\$"), ln)
                    inlinedFrom.getOrPut(real) { mutableSetOf() } += OwnLines.inlinedClasses(c.node.sourceDebug)
                }
            }
        }
    }

    private val explainedClasses = HashSet<String>()

    /** --explain: 읽은 class 파일이 어디 것인지, 오래되지 않았는지, 바이트코드에 실제로 어떤 호출이 있는지. */
    private fun explainMethod(c: LoadedClass, m: MethodNode, real: FnKey, own: OwnLines) {
        val outer = real.owner
        if (explainedClasses.add(outer)) {
            val oc = repo.classes[outer] ?: c
            val f = oc.file
            val fmt = java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss").withZone(java.time.ZoneId.systemDefault())
            Explain.note("${Explain.short(outer.toFqn())}: 읽은 class = ${f?.path ?: oc.origin}" + (f?.let { " (컴파일 ${fmt.format(java.time.Instant.ofEpochMilli(it.lastModified()))})" } ?: ""))
            repo.duplicates[outer]?.let { Explain.note("${Explain.short(outer.toFqn())}: 같은 클래스가 다른 곳에도 있음 (가장 최근 것을 읽고 이것들은 안 읽음): ${it.joinToString()}") }
            val src = sources?.fileFor(outer, oc.node.sourceFile)
            if (src != null && f != null && src.lastModified() > f.lastModified())
                Explain.note("${Explain.short(outer.toFqn())}: ⚠ 소스(${src.name})가 class 보다 나중에 수정됨 → 다시 빌드하고 인덱싱하세요")
        }
        val calls = m.instructions.toArray().filterIsInstance<MethodInsnNode>()
            .filter { !it.owner.startsWith("kotlin/jvm/internal/") && !it.owner.startsWith("java/lang/StringBuilder") }
            .map { "${it.owner.substringAfterLast('/')}.${it.name}" }
        val where = if (c.name == real.owner && m.name == real.name) "" else " (${c.name.substringAfterLast('/')}.${m.name} 안)"
        Explain.note("${Explain.short(real.id)}$where: 바이트코드 안의 호출 ${calls.size}개 = ${calls.joinToString()}")
        // 발행처럼 보이는 호출(send*, publish*, 또는 kafka 가 들어간 클래스)을 왜 발행으로 봤는지/안 봤는지
        var line: Int? = null
        for (insn in m.instructions) {
            if (insn is LineNumberNode) line = insn.line
            if (insn !is MethodInsnNode) continue
            val looks = insn.name.startsWith("send") || insn.name.startsWith("publish") ||
                (insn.owner.contains("kafka", ignoreCase = true) && !insn.name.startsWith("get") && !insn.name.startsWith("is") && insn.name != "<init>")
            if (!looks || insn.owner.startsWith("kotlin/")) continue
            val sig = "${insn.owner.toFqn()}.${insn.name}(${Type.getArgumentTypes(insn.desc).joinToString { it.className.substringAfterLast('.') }})"
            val supers = repo.supertypes(insn.owner).drop(1).filter { it != "java/lang/Object" }
            val verdict = when {
                !own.contains(line) -> "버림: 다른 파일에서 인라인된 줄로 판단 (SMAP)"
                insn.name == "send" && (insn.owner in SpringTypes.KAFKA_TEMPLATES || supers.any { it in SpringTypes.KAFKA_TEMPLATES }) ->
                    if (insn.owner in SpringTypes.KAFKA_TEMPLATES) "발행으로 봄 (KafkaTemplate). 이 함수에 'Kafka 발행' 줄이 없으면 토픽이 파라미터라 이 함수를 부른 쪽에 포트가 생김" else "KafkaTemplate 을 상속한 클래스지만 지금은 발행으로 안 봄"
                repo.isBase(insn.owner) -> "사내 클래스 호출: 그 안에서 KafkaTemplate.send 를 부르면 래퍼로 처리됨 (그 함수도 --explain 에 넣어 확인)"
                else -> "발행으로 안 봄: KafkaTemplate 계열이 아님" + if (supers.isEmpty()) " (상위 타입 정보 없음: 라이브러리 jar 미로딩)" else " (상위: ${supers.take(6).joinToString { it.substringAfterLast('/') }})"
            }
            Explain.log(real.id, line, "send 판정 $sig", verdict)
        }
    }

    /**
     * kotlin FunctionN.invoke 호출의 실제 대상: 받는 값이 필드(주입된 빈)이고 그 필드의 제네릭 타입(예: Function1<String, Integer>)을
     * 구현한 사내 클래스가 있으면 그 클래스의 invoke. 람다를 넘겨받은 파라미터 등은 알 수 없으므로 빈 목록.
     */
    private fun functionTypeTargets(cs: CallSite): List<FnKey> {
        val fi = cs.flow.origin(cs.flow.receiverValue(cs.insn)) as? FieldInsnNode ?: return emptyList()
        val field = repo.classes[fi.owner]?.node?.fields?.firstOrNull { it.name == fi.name } ?: return emptyList()
        val iface = cs.owner
        val want = field.signature?.replace(Regex("[+-]"), "")?.takeIf { it.startsWith("L$iface<") }
        return repo.classes.values.filter { c ->
            !norm.isAnonymous(c) && iface in c.node.interfaces &&
                (want == null || c.node.signature?.replace(Regex("[+-]"), "")?.contains(want.removeSuffix(";")) == true)
        }.mapNotNull { c ->
            c.node.methods.firstOrNull { it.name == "invoke" && it.access and (Opcodes.ACC_BRIDGE or Opcodes.ACC_SYNTHETIC) == 0 }
                ?.let { FnKey(c.name, it.name, it.desc) }
        }
    }

    private fun lineAt(m: MethodNode, label: org.objectweb.asm.tree.LabelNode): Int? {
        var n: org.objectweb.asm.tree.AbstractInsnNode? = label
        while (n != null) { if (n is LineNumberNode) return n.line; n = n.next }
        return null
    }

    /** 사람이 작성한 함수인가 (생성자, data class 생성 메서드, 단순 접근자 제외) */
    private fun isUserFunction(c: LoadedClass, m: MethodNode): Boolean {
        if (m.name == "<init>" || m.name == "<clinit>") return false
        if (m.access and (Opcodes.ACC_SYNTHETIC or Opcodes.ACC_BRIDGE) != 0 && !norm.isReifiedInline(m)) return false
        if (c.node.access and Opcodes.ACC_ANNOTATION != 0) return false // 어노테이션 속성(value() 등)은 함수가 아님
        if (c.isEnum && m.name in setOf("values", "valueOf", "getEntries")) return false
        if (norm.isNoiseCallee(c.name, m.name, m.desc)) return false
        if (c.name.endsWith("\$DefaultImpls")) return false
        return true
    }

    // ------------------------------------------------------------------ 2. 호출 엣지

    private fun buildCalls(): List<CallOut> {
        val out = mutableListOf<CallOut>()
        val asyncClasses = repo.classes.values.filter { norm.isAsyncCoroutineClass(it) }.map { it.name }.toSet()
        for (cs in callSites) {
            val ex = Explain.on(cs.from.id)
            val what = "${cs.owner.substringAfterLast('/')}.${cs.name}"
            fun skip(why: String) { if (ex && repo.isBase(cs.owner)) Explain.log(cs.from.id, cs.line, what, "빠짐: $why") }
            if (cs.name == "<init>") { skip("생성자 호출 (노드로 만들지 않음)"); continue }
            var owner = cs.owner; var name = cs.name; var desc = cs.desc
            if (name.startsWith("access\$") && repo.classes.containsKey(owner)) {
                val t = norm.accessorTarget(owner, name, desc) ?: run { skip("필드 접근자 access$") ; null } ?: continue
                owner = t.owner; name = t.name; desc = t.desc
            }
            if (owner.startsWith("kotlin/jvm/functions/Function") && name == "invoke") {
                // 함수 타입으로 주입받은 빈 호출: private val mapper: (String) -> Int ... mapper(x)
                val targets = functionTypeTargets(cs)
                if (ex) Explain.log(cs.from.id, cs.line, "${owner.substringAfterLast('/')}.invoke",
                    if (targets.isEmpty()) "빠짐: 함수 타입 호출인데 구현 클래스를 못 찾음 (람다 등)" else "함수 타입 → 구현 ${targets.joinToString { Explain.short(it.id) }}")
                for (t in targets) { register(t); out += CallOut(cs.from.id, t.id, "CALL", async = cs.inClass.name in asyncClasses, line = cs.line) }
                continue
            }
            if (!repo.isBase(owner)) continue
            if (norm.isLambdaName(name)) { skip("람다 합성 메서드"); continue }
            if (norm.isNoiseCallee(owner, name, desc)) { skip("단순 getter/setter·equals·copy 등으로 봄"); continue }
            val ownerClass = repo.classes[owner]
            if (ownerClass != null && norm.isAnonymous(ownerClass)) { skip("익명 클래스의 메서드"); continue }
            val callee = norm.realOf(owner, name, desc) ?: run { skip("부르는 대상이 어느 함수인지 못 찾음 (합성/브리지 메서드)"); null } ?: continue
            if (callee == cs.from) { skip("자기 자신 호출"); continue }
            if (callee.name == "<init>") { skip("생성자"); continue }
            if (ex) Explain.log(cs.from.id, cs.line, what, "호출 기록 → ${Explain.short(callee.id)}")
            register(callee)
            val calleeAsync = repo.classes[callee.owner]?.method(callee.name, callee.desc)?.anns()?.has(SpringTypes.ASYNC) == true
            out += CallOut(cs.from.id, callee.id, "CALL", async = cs.inClass.name in asyncClasses || calleeAsync, line = cs.line)
        }
        // inline 함수 호출 복원: 같은 이름 후보 중 SMAP 에 적힌 (인라인된 코드가 온) 클래스의 것. 그래도 여럿이면 버린다.
        val byName = declared.keys.groupBy { it.name }
        for ((from, fnName, line) in inlineCalls) {
            val cands = byName[fnName].orEmpty()
            val classes = inlinedFrom[from].orEmpty()
            val target = cands.filter { it.owner in classes }.singleOrNull() ?: cands.singleOrNull()?.takeIf { classes.isEmpty() }
            if (target == null) {
                if (Explain.on(from.id)) Explain.log(from.id, line, "inline $fnName", "빠짐: inline 함수 위치를 못 정함 (후보 ${cands.size}개)")
                continue
            }
            if (target != from) {
                out += CallOut(from.id, target.id, "INLINE", async = false, line = line)
                if (Explain.on(from.id)) Explain.log(from.id, line, "inline $fnName", "호출 기록(INLINE) → ${Explain.short(target.id)}")
            }
        }
        return out
    }

    /** 선언되지 않은 호출 대상(상속받은 메서드 등)도 함수 노드로 등록 */
    private fun register(k: FnKey) {
        if (k in declared || k in referenced) return
        val decl = repo.declaringType(k.owner, k.name, k.desc)
        referenced[k] = decl?.takeIf { it != k.owner }
    }

    // ------------------------------------------------------------------ 3. 상속/구현

    private fun buildOverrides(): List<OverrideOut> {
        val out = mutableListOf<OverrideOut>()
        for (c in repo.classes.values) {
            if (c.isInterface || norm.isAnonymous(c)) continue
            val anns = c.node.anns()
            val primary = anns.has(SpringTypes.PRIMARY)
            val qualifier = anns.find(SpringTypes.QUALIFIER)?.string("value")
            val supers = repo.supertypes(c.name).drop(1).mapNotNull { repo.classes[it] }.filter { it.isInterface || it.isAbstract }
            for (m in c.node.methods) {
                if (m.access and (Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC or Opcodes.ACC_BRIDGE) != 0 || m.name.startsWith("<")) continue
                val argc = Type.getArgumentTypes(m.desc).size
                for (s in supers) for (sm in s.node.methods) {
                    if (sm.name != m.name || Type.getArgumentTypes(sm.desc).size != argc) continue
                    if (sm.access and (Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC) != 0) continue
                    val iface = FnKey(s.name, sm.name, sm.desc)
                    if (iface !in declared) declared[iface] = s to sm
                    out += OverrideOut(iface.id, FnKey(c.name, m.name, m.desc).id, primary, qualifier)
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------------ 4. 오류코드 (예외 생성 + 헬퍼 요약)

    private fun buildThrows(): Pair<List<ThrowsOut>, List<ThrowsExceptionOut>> {
        val throws = LinkedHashSet<ThrowsOut>()
        val throwsEx = LinkedHashSet<ThrowsExceptionOut>()
        val throwsParams = HashMap<FnKey, MutableSet<Int>>()   // "이 함수는 파라미터 i 를 오류코드로 예외를 만든다"

        // (a) 직접: new XxxException(ErrorCode.X) — throw 든, orElseThrow { } 로 반환이든 "오류코드를 담은 예외 생성" 을 기준으로 본다
        for (cs in callSites) {
            if (cs.name != "<init>" || !repo.isThrowable(cs.owner)) continue
            if (repo.isBase(cs.owner)) throwsEx += ThrowsExceptionOut(cs.from.id, cs.owner.toFqn(), cs.line)
            for (v in cs.args.flatten()) when (v) {
                is V.EnumConst -> throws += ThrowsOut(cs.from.id, "${v.owner.toFqn()}#${v.name}", "direct", cs.owner.toFqn(), cs.line)
                is V.Param -> if (v.type.sort == Type.OBJECT && repo.isEnum(v.type.internalName)) throwsParams.getOrPut(cs.from) { mutableSetOf() } += cs.normalizeParam(v).index
                else -> {}
            }
        }
        // (b) 헬퍼 경유: fail(ErrorCode.X) — 요약을 호출자 쪽으로 전파 (고정점 반복)
        var changed = true
        var rounds = 0
        while (changed && rounds++ < 10) {
            changed = false
            for (cs in callSites) {
                val callee = norm.realOf(cs.owner, cs.name, cs.desc) ?: continue
                val params = throwsParams[callee] ?: continue
                for (i in params) for (v in cs.args.getOrNull(i) ?: emptySet()) when (v) {
                    is V.EnumConst -> if (throws.add(ThrowsOut(cs.from.id, "${v.owner.toFqn()}#${v.name}", "helper", null, cs.line, callee.id))) changed = true
                    is V.Param -> if (throwsParams.getOrPut(cs.from) { mutableSetOf() }.add(cs.normalizeParam(v).index)) changed = true
                    else -> {}
                }
            }
        }
        return throws.toList() to throwsEx.toList()
    }

    // ------------------------------------------------------------------ 5. HTTP 포트 (Controller = IN, Feign = OUT)

    private fun httpPorts(): List<PortOut> {
        val out = mutableListOf<PortOut>()
        val contextPath = config["server.servlet.context-path"]
        for (c in repo.classes.values) {
            val anns = c.node.anns()
            val isController = anns.has(SpringTypes.REST_CONTROLLER) || anns.has(SpringTypes.CONTROLLER)
            val feign = anns.find(SpringTypes.FEIGN_CLIENT)
            if (!isController && feign == null) continue
            val classPrefix = anns.find(SpringTypes.REQUEST_MAPPING)?.string("value", "path")?.let { resolveOrRaw(it) }

            val feignName = feign?.string("name", "value", "serviceId")
            val feignNameResolved = feignName?.let { config.resolve(it) }
            val feignUrl = feign?.string("url")?.let { config.resolve(it) ?: it }
            val feignPath = feign?.string("path")?.let { resolveOrRaw(it) }
            if (feign != null && feignNameResolved == null) unresolved += UnresolvedOut(c.name.toFqn(), "FEIGN_NAME", feignName ?: "", "FeignClient name 을 해석하지 못함" + missingNote(feignName))

            for (m in c.node.methods) {
                val manns = m.anns()
                val mappings = manns.mapNotNull { a ->
                    SpringTypes.METHOD_MAPPINGS[a.type]?.let { listOf(it) to a }
                        ?: if (a.type == SpringTypes.REQUEST_MAPPING) (a.enums("method").map { it.value }.ifEmpty { listOf("ANY") }) to a else null
                }
                val fn = norm.realOf(c.name, m) ?: continue
                for ((methods, a) in mappings) {
                    val paths = a.strings("value", "path").ifEmpty { listOf("") }.map { resolveOrRaw(it) }
                    for (httpMethod in methods) for (p in paths) {
                        if (isController) {
                            out += PortOut("IN", "HTTP", fn.id, method = httpMethod, path = normalizePath(contextPath, classPrefix, p),
                                rawPath = listOfNotNull(contextPath, classPrefix, p).joinToString("/") { it.trim('/') }.let { "/$it" }, confidence = "EXACT")
                        } else {
                            register(fn)
                            out += PortOut("OUT", "HTTP", fn.id, method = httpMethod, path = normalizePath(feignPath, classPrefix, p),
                                rawPath = listOfNotNull(feignPath, classPrefix, p).joinToString("/") { it.trim('/') }.let { "/$it" },
                                targetService = feignNameResolved ?: feignName, targetUrl = feignUrl, client = "FEIGN",
                                confidence = if (feignNameResolved != null) "EXACT" else "UNRESOLVED")
                        }
                    }
                }
            }
        }
        return out
    }

    // ------------------------------------------------------------------ 5b. WebClient (HTTP OUT)
    //
    // 호출 지점: webClient.get().uri("/x/{id}", id)  /  .method(HttpMethod.POST).uri(path)  /  .uri { it.path("/x").build() }
    // 대상 주소: 그 webClient 필드가 주입된 @Bean 의 baseUrl(...) (@Value 설정) 또는 같은 자리의 WebClient.create(url)
    // 래퍼:      경로/메서드가 파라미터면 호출자 쪽 인자로 채운다 (Kafka 래퍼와 같은 방식)

    private data class HttpUse(val from: FnKey, val method: List<Part>, val base: List<Part>?, val path: List<Part>, val line: Int?, val via: FnKey?)

    private val webClientBeans: Map<String, List<Part>?> by lazy { findWebClientBeans() }

    /**
     * 래퍼 판정: 경로를 스스로 모르는(경로 전체가 파라미터에서 오거나 메서드가 파라미터인) 함수만 래퍼다.
     * "/points/$userId/use" 처럼 리터럴 경로가 있으면 그 안의 파라미터는 그냥 값({*}) 이다.
     */
    private fun settle(u: HttpUse): HttpUse {
        val hasLit = u.path.any { it is Part.Lit && it.s.trim('/').isNotEmpty() }
        if (!hasLit || u.method.any { it is Part.P }) return u
        return u.copy(path = u.path.map { if (it is Part.P) Part.Var else it })
    }

    private fun isLambdaBody(c: LoadedClass, m: MethodNode) = m.name.contains("\$lambda") || norm.isAnonymous(c)

    private fun webClientPorts(): List<PortOut> {
        val wc = SpringTypes.WEB_CLIENT
        val uses = mutableListOf<HttpUse>()
        for (cs in callSites) {
            if (cs.name != "uri" || !cs.owner.startsWith("$wc\$")) continue
            val flow = cs.flow
            val argTypes = Type.getArgumentTypes(cs.desc)
            val n = argTypes.size
            val path = when (argTypes.firstOrNull()?.internalName) {
                "java/lang/String" -> flow.template(flow.argValue(cs.insn, 0, n))
                "java/net/URI" -> (flow.origin(flow.argValue(cs.insn, 0, n)) as? MethodInsnNode)
                    ?.takeIf { it.owner == "java/net/URI" && it.name == "create" }?.let { flow.template(flow.argValue(it, 0, 1)) } ?: listOf(Part.Var)
                "java/util/function/Function" -> lambdaPath(flow.origin(flow.argValue(cs.insn, 0, n)))
                else -> listOf(Part.Var)
            }
            val spec = flow.origin(flow.receiverValue(cs.insn)) as? MethodInsnNode
            val method: List<Part>
            val client: org.objectweb.asm.tree.analysis.SourceValue?
            when {
                spec == null || spec.owner != wc -> { method = listOf(Part.Var); client = null }
                spec.name == "method" -> {
                    val a = flow.origin(flow.argValue(spec, 0, 1))
                    method = listOf(flow.paramIndexOf(a)?.let { Part.P(it) }
                        ?: (a as? FieldInsnNode)?.let { Part.Field(it.owner, it.name) } ?: Part.Var)
                    client = flow.receiverValue(spec)
                }
                else -> { method = listOf(Part.Lit(spec.name.uppercase())); client = flow.receiverValue(spec) }
            }
            val base = client?.let { baseUrlOf(cs.inClass, cs.inMethod, flow, it, 0) }
            val inLambda = isLambdaBody(cs.inClass, cs.inMethod)
            fun fix(ps: List<Part>) = ps.map { p -> if (p !is Part.P) p else if (inLambda) Part.Var else Part.P(cs.normalizeParam(V.Param(p.index, Type.VOID_TYPE)).index) }
            uses += settle(HttpUse(cs.from, fix(method), base, fix(path), cs.line, null))
        }

        // 래퍼 전파
        val final = mutableListOf<HttpUse>()
        var pending = uses.toList()
        repeat(6) {
            val summaries = pending.filter { u -> (u.method + u.path).any { it is Part.P } }
            final += pending.filter { it !in summaries }
            if (summaries.isEmpty()) return@repeat
            val byFn = summaries.groupBy { it.from }
            val consumed = HashSet<HttpUse>()
            val next = mutableListOf<HttpUse>()
            for (cs in callSites) {
                val callee = norm.realOf(cs.owner, cs.name, cs.desc) ?: continue
                val sums = byFn[callee] ?: continue
                val n = Type.getArgumentTypes(cs.desc).size
                val shift = if (cs.name.endsWith("\$default") && cs.insn.opcode == Opcodes.INVOKESTATIC) 1 else 0
                val inLambda = isLambdaBody(cs.inClass, cs.inMethod)
                fun argParts(i: Int): List<Part> = cs.flow.template(cs.flow.argValue(cs.insn, i + shift, n)).map { p ->
                    if (p !is Part.P) p else if (inLambda) Part.Var else Part.P(cs.normalizeParam(V.Param(p.index, Type.VOID_TYPE)).index)
                }
                for (s in sums) {
                    consumed += s
                    fun subst(ps: List<Part>) = ps.flatMap { if (it is Part.P) argParts(it.index) else listOf(it) }
                    next += settle(HttpUse(cs.from, subst(s.method), s.base, subst(s.path), cs.line, s.via ?: callee))
                }
            }
            final += summaries.filter { it !in consumed }
            pending = next
        }
        final += pending
        return final.map { httpUsePort(it) }
    }

    /** uri { it.path("/x").queryParam(..).build() } 람다 본문에서 path(...) 들을 이어 붙인다. */
    private fun lambdaPath(o: org.objectweb.asm.tree.AbstractInsnNode?): List<Part> {
        val target: Pair<LoadedClass, MethodNode>? = when (o) {
            is org.objectweb.asm.tree.InvokeDynamicInsnNode -> (o.bsmArgs.getOrNull(1) as? org.objectweb.asm.Handle)?.let { h ->
                repo.classes[h.owner]?.let { c -> c.node.methods.firstOrNull { it.name == h.name && it.desc == h.desc }?.let { c to it } }
            }
            is org.objectweb.asm.tree.TypeInsnNode -> repo.classes[o.desc]?.let { c -> c.node.methods.firstOrNull { it.name == "apply" && it.access and Opcodes.ACC_BRIDGE == 0 }?.let { c to it } }
            is FieldInsnNode -> repo.classes[o.owner]?.let { c -> c.node.methods.firstOrNull { it.name == "apply" && it.access and Opcodes.ACC_BRIDGE == 0 }?.let { c to it } }
            else -> null
        }
        val (c, m) = target ?: return listOf(Part.Var)
        val flow = MethodFlow(c.name, m, repo)
        val parts = mutableListOf<Part>()
        for (insn in m.instructions) if (insn is MethodInsnNode && insn.name == "path" && insn.owner == "org/springframework/web/util/UriBuilder")
            parts += flow.template(flow.argValue(insn, 0, 1)).map { if (it is Part.P) Part.Var else it }
        return parts.ifEmpty { listOf(Part.Var) }
    }

    /** WebClient 값이 어디서 왔는지 따라가 baseUrl 을 찾는다. 못 찾으면 null. */
    private fun baseUrlOf(c: LoadedClass, m: MethodNode, flow: MethodFlow, sv: org.objectweb.asm.tree.analysis.SourceValue?, depth: Int): List<Part>? {
        if (depth > 4) return null
        val wc = SpringTypes.WEB_CLIENT
        val o = flow.origin(sv) ?: return null
        return when {
            o is FieldInsnNode && o.opcode == Opcodes.GETFIELD -> baseUrlOfField(o.owner, o.name, depth + 1)
            o is MethodInsnNode && o.owner == "$wc\$Builder" -> {
                var cur: MethodInsnNode? = o
                while (cur != null && cur.owner == "$wc\$Builder") {
                    if (cur.name == "baseUrl") return resolveBase(flow.template(flow.argValue(cur, 0, 1)), m)
                    if (cur.opcode == Opcodes.INVOKESTATIC) return null
                    val r = flow.origin(flow.receiverValue(cur))
                    cur = r as? MethodInsnNode
                    if (cur != null && cur.owner == wc && cur.name == "mutate") return baseUrlOf(c, m, flow, flow.receiverValue(cur), depth + 1)
                }
                null
            }
            o is MethodInsnNode && o.owner == wc && o.name == "create" && Type.getArgumentTypes(o.desc).size == 1 ->
                resolveBase(flow.template(flow.argValue(o, 0, 1)), m)
            // 코틀린 프로퍼티 getter 를 거친 경우 (getWebClient() → 필드)
            o is MethodInsnNode && o.name.startsWith("get") && Type.getArgumentTypes(o.desc).isEmpty() -> repo.classes[o.owner]?.method(o.name, o.desc)
                ?.instructions?.toArray()?.filterIsInstance<FieldInsnNode>()?.singleOrNull { it.opcode == Opcodes.GETFIELD }
                ?.let { baseUrlOfField(it.owner, it.name, depth + 1) }
            else -> null
        }
    }

    /** 필드에 들어간 WebClient: 생성자에서 대입된 값 → 생성자 파라미터면 주입된 @Bean (Qualifier / 파라미터 이름 / 유일한 빈). */
    private fun baseUrlOfField(owner: String, field: String, depth: Int): List<Part>? {
        val c = repo.classes[owner] ?: return null
        val f = c.node.fields.firstOrNull { it.name == field }
        val fieldQualifier = f?.let { ((it.visibleAnnotations ?: emptyList()) + (it.invisibleAnnotations ?: emptyList())).map { a -> Ann.of(a) } }
            ?.find(SpringTypes.QUALIFIER)?.string("value")
        for (ctor in c.node.methods.filter { it.name == "<init>" }) {
            val flow = MethodFlow(owner, ctor, repo)
            for (insn in ctor.instructions) {
                if (insn !is FieldInsnNode || insn.opcode != Opcodes.PUTFIELD || insn.owner != owner || insn.name != field) continue
                val sv = flow.frame(insn)?.let { it.getStack(it.stackSize - 1) } ?: continue
                val pi = flow.paramIndexOf(flow.origin(sv))
                if (pi == null) return baseUrlOf(c, ctor, flow, sv, depth)
                val qualifier = ctor.paramAnns(pi).find(SpringTypes.QUALIFIER)?.string("value") ?: fieldQualifier
                val slot = 1 + Type.getArgumentTypes(ctor.desc).take(pi).sumOf { it.size }
                val pname = ctor.localVariables?.firstOrNull { it.index == slot }?.name
                val beans = webClientBeans
                return listOfNotNull(qualifier, pname, field).firstNotNullOfOrNull { k -> beans[k] } ?: beans.values.singleOrNull()
            }
        }
        return fieldQualifier?.let { webClientBeans[it] } ?: webClientBeans[field]
    }

    private fun findWebClientBeans(): Map<String, List<Part>?> {
        val out = LinkedHashMap<String, List<Part>?>()
        for (c in repo.classes.values) for (m in c.node.methods) {
            val bean = m.anns().find(SpringTypes.BEAN) ?: continue
            if (Type.getReturnType(m.desc).internalName != SpringTypes.WEB_CLIENT) continue
            val flow = MethodFlow(c.name, m, repo)
            val ret = m.instructions.toArray().firstOrNull { it.opcode == Opcodes.ARETURN } ?: continue
            val base = baseUrlOf(c, m, flow, flow.frame(ret)?.let { it.getStack(it.stackSize - 1) }, 1)
            for (name in bean.strings("value", "name").ifEmpty { listOf(m.name) }) out[name] = base
        }
        return out
    }

    /** baseUrl 조각의 @Value 필드/파라미터를 설정값으로 바꾼다. */
    private fun resolveBase(parts: List<Part>, m: MethodNode): List<Part> = parts.map { p ->
        when (p) {
            is Part.P -> m.paramAnns(p.index).find(SpringTypes.VALUE)?.string("value")?.let { config.resolve(it) }?.let { Part.Lit(it) } ?: Part.Var
            is Part.Field -> valueAnnotation(p.owner, p.name)?.let { config.resolve(it) }?.let { Part.Lit(it) } ?: Part.Var
            else -> p
        }
    }

    private fun httpUsePort(u: HttpUse): PortOut {
        fun render(ps: List<Part>) = ps.joinToString("") { p ->
            when (p) {
                is Part.Lit -> p.s
                is Part.Field -> valueAnnotation(p.owner, p.name)?.let { config.resolve(it) } ?: "{*}"
                else -> "{*}"
            }
        }
        val method = when (val p = u.method.singleOrNull()) {
            is Part.Lit -> p.s
            is Part.Field -> p.name.takeIf { p.owner == "org/springframework/http/HttpMethod" }
            else -> null
        }
        val pathStr = render(u.path)
        val full = (if (pathStr.contains("://")) pathStr else render(u.base.orEmpty()) + pathStr).substringBefore('?')
        val m = Regex("^[a-zA-Z][a-zA-Z0-9+.-]*://([^/:?#]+)(?::\\d+)?(.*)$").find(full)
        val host = m?.groupValues?.get(1)?.takeIf { it != "{*}" && it != "localhost" && !it.matches(Regex("[0-9.]+")) }
        val rest = m?.groupValues?.get(2) ?: full
        val known = u.path.any { it is Part.Lit && it.s.trim('/').isNotEmpty() }
        if (!known) unresolved += UnresolvedOut(u.from.id, "HTTP_PATH", rest, "WebClient 호출 경로를 해석하지 못함")
        return PortOut("OUT", "HTTP", u.from.id, method = method ?: "ANY", path = normalizePath(rest), rawPath = rest.ifEmpty { "/" },
            targetService = host, targetUrl = m?.let { full.removeSuffix(it.groupValues[2]) }, client = "WEBCLIENT",
            viaFunction = u.via?.id, line = u.line,
            confidence = when { !known -> "UNRESOLVED"; method == null || host == null || u.path.any { it is Part.P } -> "PARTIAL"; else -> "EXACT" })
    }

    private fun resolveOrRaw(s: String) = config.resolve(s) ?: s

    // ------------------------------------------------------------------ 6. Kafka 발행 (OUT)

    private fun kafkaOutPorts(): List<PortOut> {
        // (a) KafkaTemplate.send 직접 호출
        val uses = mutableListOf<KafkaUse>()
        for (cs in callSites) {
            if (cs.owner !in SpringTypes.KAFKA_TEMPLATES || cs.name != "send") continue
            val argTypes = Type.getArgumentTypes(cs.desc)
            val args = cs.args.map { set -> set.map { if (it is V.Param) cs.normalizeParam(it) else it }.toSet() }
            when (argTypes.firstOrNull()?.internalName) {
                "java/lang/String" -> uses += KafkaUse(cs.from, args[0], args.last(), cs.line, null)
                "org/apache/kafka/clients/producer/ProducerRecord" -> {
                    // send(ProducerRecord(topic, ..., value)) → 생성자 인자에서 추출
                    val rec = args[0].filterIsInstance<V.NewObj>().firstOrNull()
                    val ctor = rec?.let { r -> callSites.firstOrNull { it.name == "<init>" && it.owner == r.type && it.newInsnOf() == r.insn } }
                    if (ctor != null) {
                        val cargs = ctor.args.map { set -> set.map { if (it is V.Param) ctor.normalizeParam(it) else it }.toSet() }
                        uses += KafkaUse(cs.from, cargs[0], cargs.last(), cs.line, null)
                    } else uses += KafkaUse(cs.from, setOf(V.Unknown), setOf(V.Unknown), cs.line, null)
                }
                else -> uses += KafkaUse(cs.from, setOf(V.Unknown), setOf(V.Unknown), cs.line, null) // Message<?> 등: 헤더 기반이라 미해결로 남김
            }
        }
        // (b) 래퍼 전파: 토픽/메시지가 파라미터에서 오는 발행은 호출자 쪽에서 값을 채운다
        val final = mutableListOf<KafkaUse>()
        var pending = uses.toList()
        val consumed = HashSet<KafkaUse>()
        repeat(6) {
            val summaries = pending.filter { u -> (u.topic + u.payload).any { it is V.Param } }
            final += pending.filter { it !in summaries }
            if (summaries.isEmpty()) return@repeat
            val next = mutableListOf<KafkaUse>()
            val byFn = summaries.groupBy { it.from }
            for (cs in callSites) {
                val callee = norm.realOf(cs.owner, cs.name, cs.desc) ?: continue
                val sums = byFn[callee] ?: continue
                val args = cs.args.map { set -> set.map { if (it is V.Param) cs.normalizeParam(it) else it }.toSet() }
                for (s in sums) {
                    consumed += s
                    fun subst(vs: Set<V>) = vs.flatMap { v -> if (v is V.Param) args.getOrNull(v.index) ?: setOf(V.Unknown) else setOf(v) }.toSet()
                    next += KafkaUse(cs.from, subst(s.topic), subst(s.payload), cs.line, s.viaFunction ?: callee)
                }
            }
            // 호출자가 없어서 끝까지 파라미터로 남은 발행은 그대로 확정 (미해결로 표시됨)
            final += summaries.filter { it !in consumed }
            pending = next
        }
        final += pending

        return final.flatMap { u -> kafkaPorts(u) }
    }

    private fun kafkaPorts(u: KafkaUse): List<PortOut> {
        val msg = u.payload.firstNotNullOfOrNull { it.typeName() }?.let { messageType(it) }
        val topics = u.topic.map { topicOf(it, u.from) }
        return topics.map { (t, conf) ->
            if (conf == "UNRESOLVED") unresolved += UnresolvedOut(u.from.id, "KAFKA_TOPIC", t.raw, "발행 토픽을 해석하지 못함" + missingNote(t.raw))
            if (Explain.on(u.from.id)) Explain.log(u.from.id, u.line, "Kafka 발행", "OUT 포트: 토픽 ${t.value ?: "미해결"} (원문 ${t.raw})" + (u.viaFunction?.let { " · 래퍼 ${Explain.short(it.id)}" } ?: ""))
            PortOut("OUT", "KAFKA", u.from.id, topic = t, messageType = msg, viaFunction = u.viaFunction?.id, line = u.line,
                confidence = if (conf == "EXACT" && msg == null) "PARTIAL" else conf)
        }
    }

    /** 토픽 값 해석: 리터럴/const → @Value 설정 → yml. 실패해도 원문은 보존한다. */
    private fun topicOf(v: V, fn: FnKey): Pair<TopicOut, String> = when (v) {
        is V.Const -> {
            val raw = v.value.toString()
            val r = config.resolve(raw)
            TopicOut(r, raw) to if (r != null) "EXACT" else "UNRESOLVED"
        }
        is V.FieldRef -> {
            val placeholder = valueAnnotation(v.owner, v.name)
            if (placeholder != null) {
                val r = config.resolve(placeholder)
                TopicOut(r, placeholder) to if (r != null) "EXACT" else "UNRESOLVED"
            } else TopicOut(null, "field:${v.owner.toFqn()}.${v.name}") to "UNRESOLVED"
        }
        is V.Param -> TopicOut(null, "param#${v.index} of ${fn.id}") to "UNRESOLVED"
        is V.Ret -> configPropertyKey(v.owner, v.name)?.let { key ->
            val raw = "\${$key}"
            val r = config.resolve(raw)
            TopicOut(r, raw) to if (r != null) "EXACT" else "UNRESOLVED"
        } ?: (TopicOut(null, "call:${v.owner.toFqn()}.${v.name}()") to "UNRESOLVED")
        else -> TopicOut(null, "unknown") to "UNRESOLVED"
    }

    /**
     * @ConfigurationProperties 클래스의 getter 호출 → 설정 키. props.orderPaid → kafka.topic.order-paid
     * prefix 는 ① 클래스의 @ConfigurationProperties ② 그 타입을 돌려주는 @Bean @ConfigurationProperties 메서드
     * ③ 중첩 클래스면 바깥 프로퍼티 클래스의 필드 이름을 이어붙인다 (props.retry.orderRetry → kafka.topic.retry.order-retry)
     */
    private fun configPropertyKey(owner: String, getter: String): String? {
        val prop = when {
            getter.startsWith("get") && getter.length > 3 -> getter.substring(3).replaceFirstChar { it.lowercase() }
            getter.startsWith("is") && getter.length > 2 -> getter
            else -> return null
        }
        val c = repo.classes[owner] ?: return null
        if (c.node.fields.none { it.name == prop }) return null
        val prefix = propsPrefix(owner, 0) ?: return null
        return listOf(prefix, kebab(prop)).filter { it.isNotEmpty() }.joinToString(".")
    }

    private val prefixCache = HashMap<String, String?>()
    private fun propsPrefix(owner: String, depth: Int): String? = prefixCache.getOrPut(owner) {
        if (depth > 4) return@getOrPut null
        val c = repo.classes[owner] ?: return@getOrPut null
        c.node.anns().find(CONFIG_PROPS)?.let { return@getOrPut it.string("prefix", "value") ?: "" }
        for (k in repo.classes.values) for (m in k.node.methods) {
            if (Type.getReturnType(m.desc).let { it.sort == Type.OBJECT && it.internalName == owner })
                m.anns().find(CONFIG_PROPS)?.let { return@getOrPut it.string("prefix", "value") ?: "" }
        }
        for (k in repo.classes.values) if (k.name != owner) for (f in k.node.fields) {
            if (f.desc == "L$owner;" && f.access and Opcodes.ACC_STATIC == 0) {
                val p = propsPrefix(k.name, depth + 1) ?: continue
                return@getOrPut listOf(p, kebab(f.name)).filter { it.isNotEmpty() }.joinToString(".")
            }
        }
        null
    }

    private fun kebab(s: String) = s.replace(Regex("([a-z0-9])([A-Z])"), "$1-$2").lowercase()

    /** 필드에 연결된 @Value("${...}") — 필드 자체 또는 생성자 파라미터(코틀린 기본 위치)에 붙은 것. */
    private fun valueAnnotation(owner: String, field: String): String? {
        val c = repo.classes[owner] ?: return null
        c.node.fields.firstOrNull { it.name == field }?.let { f ->
            ((f.visibleAnnotations ?: emptyList()) + (f.invisibleAnnotations ?: emptyList())).map { Ann.of(it) }
                .find(SpringTypes.VALUE)?.string("value")?.let { return it }
        }
        for (ctor in c.node.methods.filter { it.name == "<init>" }) {
            val flow = MethodFlow(owner, ctor, repo)
            for (insn in ctor.instructions) {
                if (insn is FieldInsnNode && insn.opcode == Opcodes.PUTFIELD && insn.owner == owner && insn.name == field) {
                    val f = flow.frame(insn) ?: continue
                    val p = flow.resolve(f.getStack(f.stackSize - 1)).filterIsInstance<V.Param>().firstOrNull() ?: continue
                    ctor.paramAnns(p.index).find(SpringTypes.VALUE)?.string("value")?.let { return it }
                }
            }
        }
        return null
    }

    private fun messageType(internalName: String): MessageTypeOut {
        val c = repo.classes[internalName]
        val fields = c?.node?.fields?.filter { it.access and (Opcodes.ACC_STATIC or Opcodes.ACC_SYNTHETIC) == 0 }?.map { it.name }
        return MessageTypeOut(internalName.toFqn(), internalName.substringAfterLast('/').substringAfterLast('$'), fields)
    }

    // ------------------------------------------------------------------ 6b. @Scheduled (IN 진입점)

    private fun scheduledPorts(): List<PortOut> {
        val out = mutableListOf<PortOut>()
        for (c in repo.classes.values) for (m in c.node.methods) {
            val anns = m.anns()
            val list = anns.filter { it.type == SCHEDULED } + anns.filter { it.type == SCHEDULES }.flatMap { a ->
                (a.values["value"] as? List<*>)?.filterIsInstance<Ann>().orEmpty()
            }
            if (list.isEmpty()) continue
            val fn = norm.realOf(c.name, m) ?: continue
            for (a in list) {
                val (k, raw) = listOf("cron", "fixedDelayString", "fixedRateString", "fixedDelay", "fixedRate")
                    .firstNotNullOfOrNull { k -> a.values[k]?.toString()?.takeIf { it.isNotEmpty() && it != "-1" }?.let { k.removeSuffix("String") to it } }
                    ?: ("unknown" to "")
                val resolved = config.resolve(raw)
                out += PortOut("IN", "SCHEDULED", fn.id, schedule = "$k:${resolved ?: raw}", confidence = if (resolved != null) "EXACT" else "PARTIAL")
            }
        }
        return out
    }

    // ------------------------------------------------------------------ 7. Kafka 수신 (IN)

    private fun kafkaInPorts(): List<PortOut> {
        val out = mutableListOf<PortOut>()
        for (c in repo.classes.values) {
            val classListeners = kafkaListeners(c.node.anns())
            for (m in c.node.methods) {
                val manns = m.anns()
                val listeners = kafkaListeners(manns).ifEmpty { classListeners.takeIf { manns.has(SpringTypes.KAFKA_HANDLER) }.orEmpty() }
                if (listeners.isEmpty()) continue
                val fn = norm.realOf(c.name, m) ?: continue
                for (listener in listeners) {
                val group = listener.string("groupId", "id")?.let { resolveOrRaw(it) }
                val msg = listenerPayloadType(m)?.let { messageType(it) }
                val topics = listener.strings("topics").map { raw0 ->
                    val raw = unSpel(raw0)
                    val r = config.resolve(raw)
                    if (r == null) unresolved += UnresolvedOut(fn.id, "KAFKA_TOPIC", raw, "수신 토픽을 해석하지 못함" + missingNote(raw))
                    TopicOut(r, raw)
                } + listener.strings("topicPattern").map { TopicOut(config.resolve(unSpel(it)), it, pattern = true) }
                if (topics.isEmpty()) unresolved += UnresolvedOut(fn.id, "KAFKA_TOPIC", listener.values.toString(), "리스너에 topics/topicPattern 이 없음 (topicPartitions 등)")
                for (t in topics) {
                    out += PortOut("IN", "KAFKA", fn.id, topic = t, messageType = msg, group = group,
                        confidence = when { t.value == null -> "UNRESOLVED"; msg == null -> "PARTIAL"; else -> "EXACT" })
                }
                if (Explain.on(fn.id)) Explain.log(fn.id, null, "@KafkaListener", "IN 포트: 토픽 ${topics.map { it.value ?: "미해결(${it.raw})" }} · 메시지 ${msg?.simpleName ?: "타입 미상"} · group ${group ?: "-"}")
                }
            }
        }
        return out
    }

    /** 리스너 메서드의 메시지 본문 타입: @Payload > 일반 파라미터, ConsumerRecord<K,V>/Message<T> 는 제네릭에서 */
    /**
     * 메서드/클래스에 붙은 @KafkaListener 들: 직접 / @KafkaListeners(반복) / 사내 합성 어노테이션(@KafkaListener 가 붙은 어노테이션).
     * 합성 어노테이션은 자기 속성(topics, value, groupId, id, topicPattern)이 메타 @KafkaListener 값을 덮어쓴다.
     */
    private fun kafkaListeners(anns: List<Ann>, depth: Int = 0): List<Ann> = anns.flatMap { a ->
        when {
            a.type == SpringTypes.KAFKA_LISTENER -> listOf(a)
            a.type == "org/springframework/kafka/annotation/KafkaListeners" -> (a.values["value"] as? List<*>).orEmpty().filterIsInstance<Ann>()
            depth < 2 && a.type.startsWith("org/springframework/").not() && a.type.startsWith("kotlin/").not() && a.type.startsWith("java/").not() -> {
                val metas = repo.classes[a.type]?.node?.anns()?.let { kafkaListeners(it, depth + 1) }.orEmpty()
                metas.map { meta ->
                    val own = a.values.filterKeys { it in setOf("topics", "value", "groupId", "id", "topicPattern") }.toMutableMap()
                    own.remove("value")?.let { v -> own.putIfAbsent("topics", v) }
                    Ann(meta.desc, meta.values + own)
                }
            }
            else -> emptyList()
        }
    }

    /** SpEL 로 감싼 placeholder: #{'${x}'} / #{"${x}"} → ${x}. 그 밖의 SpEL(#{@bean.prop}) 은 그대로 (미해결) */
    /** 미해결 사유에 붙일 "설정값 없음: X" (yml·환경변수·--props 어디에도 없는 키) */
    private fun missingNote(raw: String?): String = raw?.let { config.missingKeys(it) }?.takeIf { it.isNotEmpty() }
        ?.let { " — 설정값 없음: ${it.joinToString()} (배포 환경변수라면 --props 로 넣을 수 있음)" } ?: ""

    private fun unSpel(raw: String): String {
        val m = Regex("""^#\{\s*['"](.*)['"]\s*}$""").matchEntire(raw.trim()) ?: return raw
        return m.groupValues[1]
    }

    private fun listenerPayloadType(m: MethodNode): String? {
        val types = Type.getArgumentTypes(m.desc)
        val generic = m.signature?.let { genericParams(it) }
        val candidates = types.indices.filter { i ->
            val t = types[i]
            t.sort == Type.OBJECT && t.internalName !in SpringTypes.NON_PAYLOAD_PARAMS &&
                m.paramAnns(i).none { it.simpleName in setOf("Header", "Headers") }
        }
        val idx = candidates.firstOrNull { m.paramAnns(it).has(SpringTypes.PAYLOAD) } ?: candidates.firstOrNull() ?: return null
        val t = types[idx].internalName
        val g = generic?.getOrNull(idx)
        return when (t) {
            "org/apache/kafka/clients/consumer/ConsumerRecord" -> g?.let { typeArgs(it).getOrNull(1) }
            "org/springframework/messaging/Message", "java/util/List" -> g?.let { typeArgs(it).getOrNull(0) }
            "java/lang/Object", "java/lang/String" -> null
            else -> t
        }
    }

    /** 메서드 제네릭 시그니처 "(Lx/Y<Lk;Lv;>;)V" 의 파라미터별 문자열 */
    private fun genericParams(sig: String): List<String> {
        val body = sig.substringAfter('(').substringBeforeLast(')')
        val out = mutableListOf<String>()
        var i = 0
        while (i < body.length) {
            val start = i
            while (body[i] == '[') i++
            if (body[i] == 'L' || body[i] == 'T') {
                var depth = 0
                while (true) {
                    val ch = body[i++]
                    if (ch == '<') depth++
                    if (ch == '>') depth--
                    if (ch == ';' && depth == 0) break
                }
            } else i++
            out += body.substring(start, i)
        }
        return out
    }

    /** "Lx/Y<Lk;Lv;>;" → [k, v] (바깥 한 단계만) */
    private fun typeArgs(sig: String): List<String> {
        val inner = sig.substringAfter('<', "").substringBeforeLast('>', "")
        if (inner.isEmpty()) return emptyList()
        val out = mutableListOf<String>()
        var depth = 0
        var cur = StringBuilder()
        for (ch in inner) {
            if (ch == '<') depth++
            if (ch == '>') depth--
            cur.append(ch)
            if (ch == ';' && depth == 0) { out += cur.toString(); cur = StringBuilder() }
        }
        return out.map { it.removePrefix("+").removePrefix("-").removePrefix("L").substringBefore('<').removeSuffix(";") }
    }

    // ------------------------------------------------------------------ 8. Spring 내부 이벤트

    private fun springEventEdges(): List<CallOut> {
        data class Listener(val fn: FnKey, val eventType: String, val phase: String?, val async: Boolean)
        val listeners = mutableListOf<Listener>()
        for (c in repo.classes.values) for (m in c.node.methods) {
            val anns = m.anns()
            val el = anns.find(SpringTypes.EVENT_LISTENER)
            val tl = anns.find(SpringTypes.TX_EVENT_LISTENER)
            val a = el ?: tl ?: continue
            val fn = norm.realOf(c.name, m) ?: continue
            val types = a.classes("classes").ifEmpty { a.classes("value") }.ifEmpty {
                Type.getArgumentTypes(m.desc).firstOrNull()?.takeIf { it.sort == Type.OBJECT }?.let { listOf(it.internalName) } ?: emptyList()
            }
            val phase = tl?.let { it.enums("phase").firstOrNull()?.value ?: "AFTER_COMMIT" }
            types.forEach { listeners += Listener(fn, it, phase, anns.has(SpringTypes.ASYNC)) }
        }
        val out = mutableListOf<CallOut>()
        for (cs in callSites) {
            if (cs.owner !in SpringTypes.EVENT_PUBLISHERS || cs.name != "publishEvent") continue
            val eventType = cs.args.firstOrNull()?.firstNotNullOfOrNull { it.typeName() } ?: continue
            val supers = repo.supertypes(eventType)
            for (l in listeners.filter { it.eventType in supers }) {
                register(l.fn)
                out += CallOut(cs.from.id, l.fn.id, "SPRING_EVENT", async = l.async, line = cs.line,
                    detail = mapOf("eventType" to eventType.toFqn(), "phase" to l.phase))
            }
        }
        return out
    }

    // ------------------------------------------------------------------ 9. 예외 핸들러

    private fun exceptionHandlers(): List<ExceptionHandlerOut> {
        val out = mutableListOf<ExceptionHandlerOut>()
        val errorEnumTypes = HashSet<String>()
        // 예외 생성자에 넘겨진 enum 타입 = 오류코드 enum
        for (cs in callSites) if (cs.name == "<init>" && repo.isThrowable(cs.owner))
            Type.getArgumentTypes(cs.desc).filter { it.sort == Type.OBJECT && repo.isEnum(it.internalName) }.forEach { errorEnumTypes += it.internalName }
        // 이 서비스가 직접 던지지 않아도, 예외 클래스 생성자가 받는 enum 이면 오류코드 enum (공통 jar 의 CustomException(errorType) 등)
        for (c in repo.classes.values) if (repo.isThrowable(c.name))
            for (m in c.node.methods) if (m.name == "<init>")
                Type.getArgumentTypes(m.desc).filter { it.sort == Type.OBJECT && repo.isEnum(it.internalName) }.forEach { errorEnumTypes += it.internalName }

        for (c in repo.classes.values) {
            val ca = c.node.anns()
            if (!ca.has(SpringTypes.CONTROLLER_ADVICE) && !ca.has(SpringTypes.REST_CONTROLLER_ADVICE)) continue
            for (m in c.node.methods) {
                val eh = m.anns().find(SpringTypes.EXCEPTION_HANDLER) ?: continue
                val fn = norm.realOf(c.name, m) ?: continue
                val exceptions = eh.classes("value").ifEmpty {
                    Type.getArgumentTypes(m.desc).filter { it.sort == Type.OBJECT && repo.isThrowable(it.internalName) }.map { it.internalName }
                }
                val fixed = enumRefs[fn].orEmpty().filter { it.owner in errorEnumTypes }
                val passThrough = callSites.any { cs ->
                    cs.from == fn && exceptions.any { ex -> repo.isSubtypeOf(ex, cs.owner) } &&
                        Type.getReturnType(cs.desc).let { it.sort == Type.OBJECT && it.internalName in errorEnumTypes }
                }
                val mode = when { fixed.isNotEmpty() -> "FIXED"; passThrough -> "PASS_THROUGH"; else -> "UNKNOWN" }
                out += ExceptionHandlerOut(fn.id, exceptions.map { it.toFqn() }, mode, fixed.map { "${it.owner.toFqn()}#${it.name}" }.sorted())
            }
        }
        return out.sortedBy { it.fn }
    }

    // ------------------------------------------------------------------ 10. 오류코드 enum 내용

    private fun errorCodes(enumFqns: Set<String>): List<ErrorCodeOut> {
        val out = mutableListOf<ErrorCodeOut>()
        for (c in repo.classes.values.filter { it.isEnum && it.name.toFqn() in enumFqns }) {
            val ctorParamNames = HashMap<String, List<String>>()
            c.node.methods.filter { it.name == "<init>" }.forEach { ctor ->
                val static = ctor.access and Opcodes.ACC_STATIC != 0
                val n = Type.getArgumentTypes(ctor.desc).size
                val byIndex = ctor.localVariables?.sortedBy { it.index }?.filter { it.name != "this" }?.map { it.name }?.take(n)
                ctorParamNames[ctor.desc] = byIndex ?: (0 until n).map { "p$it" }.also { if (static) Unit }
            }
            val entries = LinkedHashMap<String, Map<String, Any?>>()
            c.node.fields.filter { it.access and Opcodes.ACC_ENUM != 0 }.forEach { entries[it.name] = emptyMap() }
            val clinit = c.node.methods.firstOrNull { it.name == "<clinit>" }
            if (clinit != null) {
                val flow = MethodFlow(c.name, clinit, repo)
                for (insn in clinit.instructions) {
                    if (insn !is MethodInsnNode || insn.name != "<init>" || insn.owner != c.name) continue
                    val args = flow.args(insn)
                    // 기본값 인자를 쓴 항목은 합성 생성자 (..., int mask, DefaultConstructorMarker) 로 호출된다.
                    // 이름은 실제 생성자에서 가져오고, mask 비트가 선 인자(기본값 사용)는 값 미상(null)으로 둔다.
                    val defaultCtor = insn.desc.endsWith("ILkotlin/jvm/internal/DefaultConstructorMarker;)V")
                    val realDesc = if (!defaultCtor) insn.desc else Type.getArgumentTypes(insn.desc).dropLast(2)
                        .let { Type.getMethodDescriptor(Type.VOID_TYPE, *it.toTypedArray()) }
                    val names = ctorParamNames[realDesc] ?: continue
                    val mask = if (!defaultCtor) 0 else
                        (args.getOrNull(names.size)?.firstNotNullOfOrNull { (it as? V.Const)?.value as? Int } ?: -1)
                    val values = names.mapIndexed { i, nm ->
                        val src = i - 2 // enum 생성자 앞 두 칸은 $enum$name, $enum$ordinal (mask 는 소스 파라미터 기준)
                        nm to if (src >= 0 && (mask shr src) and 1 == 1) null else args.getOrNull(i)?.firstNotNullOfOrNull { v ->
                            when (v) { is V.Const -> v.value; is V.EnumConst -> "${v.owner.substringAfterLast('/')}.${v.name}"; else -> null }
                        }
                    }.toMap()
                    val entryName = values.entries.firstOrNull { it.key.contains("name") }?.value as? String ?: continue
                    entries[entryName] = values.filterKeys { !it.startsWith("\$enum\$") }
                }
            }
            for ((name, fields) in entries) {
                val strings = fields.values.filterIsInstance<String>()
                out += ErrorCodeOut(
                    id = "${c.name.toFqn()}#$name", enumClass = c.name.toFqn(), name = name,
                    code = (fields["code"] ?: strings.firstOrNull())?.toString(),
                    message = (fields["message"] ?: fields["msg"] ?: strings.getOrNull(1))?.toString(),
                    fields = fields,
                )
            }
        }
        return out.sortedBy { it.id }
    }

    // ------------------------------------------------------------------ 11. Spring Data 리포지토리 / 엔티티 접근

    private fun repositories(calls: List<CallOut>): Pair<List<RepositoryOut>, List<EntityAccessOut>> {
        val repos = LinkedHashMap<String, RepositoryOut>()
        for (c in repo.classes.values) {
            if (!c.isInterface || !repo.isSubtypeOf(c.name, SpringTypes.SPRING_DATA_REPOSITORY)) continue
            val entity = c.node.signature?.let { Regex("""<L([^;<]+);""").find(it)?.groupValues?.get(1) }
            val table = entity?.let { e ->
                repo.classes[e]?.node?.anns()?.let { a -> (a.find(SpringTypes.TABLE) ?: a.find(SpringTypes.TABLE_JAVAX))?.string("name") }
                    ?: e.substringAfterLast('/')
            }
            repos[c.name.toFqn()] = RepositoryOut(c.name.toFqn(), entity?.toFqn(), table)
        }
        val writes = Regex("^(save|delete|insert|update|remove|persist|merge|flush).*")
        val access = calls.mapNotNull { call ->
            val owner = call.to.substringBefore('#')
            val r = repos[owner] ?: return@mapNotNull null
            val method = call.to.substringAfter('#').substringBefore('(')
            EntityAccessOut(call.from, "SPRING_DATA", owner, r.entity, if (writes.matches(method)) "WRITE" else "READ", method)
        }.distinct()
        return repos.values.toList() to (access + querydslAccess())
    }

    // ------------------------------------------------------------------ 11b. QueryDSL (Q클래스 → 엔티티)
    //
    // 함수 안에서 QOrder.order / QOrder("o") / qOrder.amount 처럼 Q클래스를 쓰면 그 엔티티를 READ.
    // 같은 함수에서 queryFactory.update(q) / delete(q) / insert(q) 의 대상이면 그 엔티티는 WRITE (READ 는 따로 내지 않는다).
    // Q클래스 = EntityPathBase<엔티티> 의 하위 타입. 엔티티는 제네릭 시그니처에서 읽는다 (이름 규칙 추측 아님).

    private val qEntity = HashMap<String, String?>()
    private fun entityOfQ(type: String): String? = qEntity.getOrPut(type) {
        if (!repo.isSubtypeOf(type, QUERYDSL_ENTITY_PATH)) return@getOrPut null
        var t: String? = type
        var guard = 0
        while (t != null && guard++ < 6) {
            val h = repo.header(t) ?: return@getOrPut null
            h.signature?.let { sig -> Regex("""Lcom/querydsl/core/types/dsl/EntityPathBase<L([^;<]+);>""").find(sig)?.let { return@getOrPut it.groupValues[1] } }
            t = h.superName
        }
        null
    }

    private fun querydslAccess(): List<EntityAccessOut> {
        val out = mutableListOf<EntityAccessOut>()
        val writes = HashMap<FnKey, MutableMap<String, String>>()   // fn -> entity -> method
        for (cs in callSites) {
            if (cs.name !in setOf("update", "delete", "insert") || Type.getArgumentTypes(cs.desc).size != 1) continue
            if (!QUERYDSL_FACTORIES.any { repo.isSubtypeOf(cs.owner, it) }) continue
            val o = cs.flow.origin(cs.flow.argValue(cs.insn, 0, 1))
            val t = when (o) {
                is FieldInsnNode -> Type.getType(o.desc).takeIf { it.sort == Type.OBJECT }?.internalName
                is org.objectweb.asm.tree.TypeInsnNode -> o.desc
                is MethodInsnNode -> Type.getReturnType(o.desc).takeIf { it.sort == Type.OBJECT }?.internalName
                else -> null
            }
            val e = t?.let { entityOfQ(it) }
            if (e != null) writes.getOrPut(cs.from) { mutableMapOf() }[e] = cs.name
            else unresolved += UnresolvedOut(cs.from.id, "QUERYDSL_WRITE", cs.name, "${cs.name}() 대상 Q클래스를 알아내지 못함 (이 함수의 엔티티는 READ 로만 나감)")
        }
        for ((fn, types) in typeRefs) {
            val entities = types.mapNotNull { entityOfQ(it) }.toSortedSet()
            val w = writes[fn].orEmpty()
            for (e in entities + w.keys) {
                val m = w[e]
                out += EntityAccessOut(fn.id, "QUERYDSL", null, e.toFqn(), if (m != null) "WRITE" else "READ", m)
            }
        }
        return out
    }

    // ------------------------------------------------------------------ 12. 노드 출력 (+ 소스 매핑)

    private fun classesOut(): List<ClassOut> = repo.classes.values
        .filter { !norm.isAnonymous(it) && !it.name.endsWith("\$DefaultImpls") && !it.name.endsWith("\$WhenMappings") }
        .map { c ->
            val anns = c.node.anns()
            val file = sources?.fileFor(c.name, c.node.sourceFile)
            val snip = file?.let { sources?.type(it, c.name.substringAfterLast('/').substringAfterLast('$')) }
            ClassOut(c.name.toFqn(), classKind(c, anns), c.origin, c.module, anns.map { it.simpleName }.distinct(),
                snip?.file ?: file?.let { sources?.relPath(it) }, snip?.let { listOf(it.startLine, it.endLine) }, snip?.source)
        }.sortedBy { it.id }

    private fun classKind(c: LoadedClass, anns: List<Ann>): String = when {
        anns.has(SpringTypes.REST_CONTROLLER) || anns.has(SpringTypes.CONTROLLER) -> "CONTROLLER"
        anns.has(SpringTypes.REST_CONTROLLER_ADVICE) || anns.has(SpringTypes.CONTROLLER_ADVICE) -> "CONTROLLER_ADVICE"
        anns.has(SpringTypes.FEIGN_CLIENT) -> "FEIGN_CLIENT"
        c.isInterface && repo.isSubtypeOf(c.name, SpringTypes.SPRING_DATA_REPOSITORY) -> "REPOSITORY"
        anns.has(SpringTypes.ENTITY) || anns.has(SpringTypes.ENTITY_JAVAX) -> "ENTITY"
        anns.has(SpringTypes.KAFKA_LISTENER) || c.node.methods.any { m -> m.anns().has(SpringTypes.KAFKA_LISTENER) } -> "KAFKA_LISTENER"
        anns.has(SpringTypes.SERVICE) -> "SERVICE"
        anns.has(SpringTypes.REPOSITORY_ANN) -> "REPOSITORY"
        anns.has(SpringTypes.COMPONENT) -> "COMPONENT"
        c.isEnum -> "ENUM"
        c.isInterface -> "INTERFACE"
        repo.isThrowable(c.name) -> "EXCEPTION"
        else -> "CLASS"
    }

    private fun functionsOut(): List<FunctionOut> {
        val out = mutableListOf<FunctionOut>()
        for ((k, cm) in declared) {
            val (c, m) = cm
            val lines = fnLines[k]
            val file = sources?.fileFor(c.name, c.node.sourceFile)
            val snip = when {
                file == null -> null
                !lines.isNullOrEmpty() -> sources?.function(file, k.name, lines.min(), lines.max())
                else -> sources?.abstractFunction(file, c.name.substringAfterLast('/').substringAfterLast('$'), k.name) // 인터페이스/추상 메서드
            }
            out += FunctionOut(k.id, k.owner.toFqn(), k.name, signature(k), declared = true, inheritedFrom = null, origin = c.origin, module = c.module,
                annotations = m.anns().map { it.simpleName }.distinct(), suspend = k.isSuspend.takeIf { it },
                file = snip?.file ?: file?.let { sources?.relPath(it) }, lines = snip?.let { listOf(it.startLine, it.endLine) } ?: lines?.let { listOf(it.min(), it.max()) },
                kdoc = snip?.kdoc, source = snip?.source)
        }
        for ((k, decl) in referenced) {
            if (k in declared) continue
            out += FunctionOut(k.id, k.owner.toFqn(), k.name, signature(k), declared = false, inheritedFrom = decl?.toFqn(),
                origin = repo.classes[k.owner]?.origin ?: "external", module = repo.classes[k.owner]?.module, annotations = emptyList(), suspend = null,
                file = null, lines = null, kdoc = null, source = null)
        }
        return out.sortedBy { it.id }
    }

    private fun signature(k: FnKey): String {
        val ret = Type.getReturnType(k.desc).className.let { if (k.isSuspend) "suspend" else it }
        return "${k.name}(${k.displayParams().joinToString(", ") { it.substringAfterLast('.') }}): ${ret.substringAfterLast('.')}"
    }
}
