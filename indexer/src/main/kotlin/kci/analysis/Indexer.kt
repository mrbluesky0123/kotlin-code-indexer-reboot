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
    private val flow: MethodFlow,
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
    private val inlineCalls = mutableListOf<Triple<FnKey, String, Int?>>()   // (from, inline 함수 이름, line)
    private val declared = LinkedHashMap<FnKey, Pair<LoadedClass, MethodNode>>()
    private val referenced = LinkedHashMap<FnKey, String?>()                   // 선언 안 됐지만 호출되는 함수 -> 실제 선언 타입
    private val unresolved = mutableListOf<UnresolvedOut>()

    fun run(): Graph {
        collect()
        val calls = buildCalls()
        val overrides = buildOverrides()
        val (throws, throwsEx) = buildThrows()
        val ports = mutableListOf<PortOut>()
        ports += httpPorts()
        ports += kafkaOutPorts()
        ports += kafkaInPorts()
        val eventEdges = springEventEdges()
        val handlers = exceptionHandlers()
        val errorEnums = (throws.map { it.errorCode.substringBefore('#') } + handlers.flatMap { h -> h.errorCodes.map { it.substringBefore('#') } }).toSet()
        val errorCodes = errorCodes(errorEnums)
        val (repos, access) = repositories(calls)

        return Graph(
            service = service,
            gitSha = gitSha,
            indexedAt = Instant.now().toString(),
            indexerVersion = indexerVersion,
            classes = classesOut(),
            functions = functionsOut(),
            calls = (calls + eventEdges).distinct().sortedWith(compareBy({ it.from }, { it.line ?: 0 }, { it.to })),
            overrides = overrides.distinct().sortedBy { it.iface + it.impl },
            errorCodes = errorCodes.sortedBy { it.id },
            throws = throws.distinct().sortedWith(compareBy({ it.from }, { it.line ?: 0 })),
            throwsException = throwsEx.distinct().sortedBy { it.from },
            exceptionHandlers = handlers.sortedBy { it.fn },
            repositories = repos.sortedBy { it.id },
            entityAccess = access.distinct().sortedWith(compareBy({ it.from }, { it.repository }, { it.method })),
            ports = ports.distinct().sortedWith(compareBy({ it.kind }, { it.dir }, { it.fn })),
            unresolved = unresolved.distinct().sortedBy { it.toString() },
        )
    }

    // ------------------------------------------------------------------ 1. 수집

    private fun collect() {
        for (c in repo.classes.values) {
            val own = OwnLines(c.node.sourceDebug)
            for (m in c.node.methods) {
                val real = norm.realOf(c.name, m) ?: continue
                if (!norm.isAnonymous(c) && real == FnKey(c.name, m.name, m.desc) && isUserFunction(c, m)) declared[real] = c to m
                val flow = MethodFlow(c.name, m, repo)
                var line: Int? = null
                for (insn in m.instructions) {
                    when (insn) {
                        is LineNumberNode -> { line = insn.line; if (own.contains(insn.line)) fnLines.getOrPut(real) { mutableListOf() } += insn.line }
                        is MethodInsnNode -> if (own.contains(line)) callSites += CallSite(real, c, m, insn, line, flow)
                        is FieldInsnNode -> if (insn.opcode == Opcodes.GETSTATIC && insn.desc == "L${insn.owner};" && repo.isEnum(insn.owner))
                            enumRefs.getOrPut(real) { mutableSetOf() } += V.EnumConst(insn.owner, insn.name)
                    }
                }
                // inline 함수 호출 흔적: $i$f$<함수명> 지역변수
                m.localVariables?.filter { it.name.startsWith("\$i\$f\$") }?.forEach { lv ->
                    val ln = lineAt(m, lv.start)
                    inlineCalls += Triple(real, lv.name.removePrefix("\$i\$f\$"), ln)
                }
            }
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
        if (m.access and (Opcodes.ACC_SYNTHETIC or Opcodes.ACC_BRIDGE) != 0) return false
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
            if (cs.name == "<init>") continue
            var owner = cs.owner; var name = cs.name; var desc = cs.desc
            if (name.startsWith("access\$") && repo.classes.containsKey(owner)) {
                val t = norm.accessorTarget(owner, name, desc) ?: continue
                owner = t.owner; name = t.name; desc = t.desc
            }
            if (!repo.isBase(owner)) continue
            if (norm.isLambdaName(name) || norm.isNoiseCallee(owner, name, desc)) continue
            val ownerClass = repo.classes[owner]
            if (ownerClass != null && norm.isAnonymous(ownerClass)) continue
            val callee = norm.realOf(owner, name, desc) ?: continue
            if (callee == cs.from || callee.name == "<init>") continue
            register(callee)
            val calleeAsync = repo.classes[callee.owner]?.method(callee.name, callee.desc)?.anns()?.has(SpringTypes.ASYNC) == true
            out += CallOut(cs.from.id, callee.id, "CALL", async = cs.inClass.name in asyncClasses || calleeAsync, line = cs.line)
        }
        // inline 함수 호출 복원 (프로젝트 안에 같은 이름의 함수가 하나뿐일 때)
        val byName = declared.keys.groupBy { it.name }
        for ((from, fnName, line) in inlineCalls) {
            val target = byName[fnName]?.singleOrNull() ?: continue
            if (target != from) out += CallOut(from.id, target.id, "INLINE", async = false, line = line)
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
            if (feign != null && feignNameResolved == null) unresolved += UnresolvedOut(c.name.toFqn(), "FEIGN_NAME", feignName ?: "", "FeignClient name 을 해석하지 못함")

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
                                targetService = feignNameResolved ?: feignName, targetUrl = feignUrl,
                                confidence = if (feignNameResolved != null) "EXACT" else "UNRESOLVED")
                        }
                    }
                }
            }
        }
        return out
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
            if (conf == "UNRESOLVED") unresolved += UnresolvedOut(u.from.id, "KAFKA_TOPIC", t.raw, "발행 토픽을 해석하지 못함")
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
        is V.Ret -> TopicOut(null, "call:${v.owner.toFqn()}.${v.name}()") to "UNRESOLVED"
        else -> TopicOut(null, "unknown") to "UNRESOLVED"
    }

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

    // ------------------------------------------------------------------ 7. Kafka 수신 (IN)

    private fun kafkaInPorts(): List<PortOut> {
        val out = mutableListOf<PortOut>()
        for (c in repo.classes.values) {
            val classListener = c.node.anns().find(SpringTypes.KAFKA_LISTENER)
            for (m in c.node.methods) {
                val manns = m.anns()
                val listener = manns.find(SpringTypes.KAFKA_LISTENER)
                    ?: classListener?.takeIf { manns.has(SpringTypes.KAFKA_HANDLER) } ?: continue
                val fn = norm.realOf(c.name, m) ?: continue
                val group = listener.string("groupId", "id")?.let { resolveOrRaw(it) }
                val msg = listenerPayloadType(m)?.let { messageType(it) }
                val topics = listener.strings("topics").map { raw ->
                    val r = config.resolve(raw)
                    if (r == null) unresolved += UnresolvedOut(fn.id, "KAFKA_TOPIC", raw, "수신 토픽을 해석하지 못함")
                    TopicOut(r, raw)
                } + listener.strings("topicPattern").map { TopicOut(config.resolve(it), it, pattern = true) }
                for (t in topics) {
                    out += PortOut("IN", "KAFKA", fn.id, topic = t, messageType = msg, group = group,
                        confidence = when { t.value == null -> "UNRESOLVED"; msg == null -> "PARTIAL"; else -> "EXACT" })
                }
            }
        }
        return out
    }

    /** 리스너 메서드의 메시지 본문 타입: @Payload > 일반 파라미터, ConsumerRecord<K,V>/Message<T> 는 제네릭에서 */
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
            EntityAccessOut(call.from, owner, r.entity, if (writes.matches(method)) "WRITE" else "READ", method)
        }.distinct()
        return repos.values.toList() to access
    }

    // ------------------------------------------------------------------ 12. 노드 출력 (+ 소스 매핑)

    private fun classesOut(): List<ClassOut> = repo.classes.values
        .filter { !norm.isAnonymous(it) && !it.name.endsWith("\$DefaultImpls") && !it.name.endsWith("\$WhenMappings") }
        .map { c ->
            val anns = c.node.anns()
            val file = sources?.fileFor(c.name, c.node.sourceFile)
            val snip = file?.let { sources?.type(it, c.name.substringAfterLast('/').substringAfterLast('$')) }
            ClassOut(c.name.toFqn(), classKind(c, anns), c.origin, anns.map { it.simpleName }.distinct(),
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
            out += FunctionOut(k.id, k.owner.toFqn(), k.name, signature(k), declared = true, inheritedFrom = null, origin = c.origin,
                annotations = m.anns().map { it.simpleName }.distinct(), suspend = k.isSuspend.takeIf { it },
                file = snip?.file ?: file?.let { sources?.relPath(it) }, lines = snip?.let { listOf(it.startLine, it.endLine) } ?: lines?.let { listOf(it.min(), it.max()) },
                kdoc = snip?.kdoc, source = snip?.source)
        }
        for ((k, decl) in referenced) {
            if (k in declared) continue
            out += FunctionOut(k.id, k.owner.toFqn(), k.name, signature(k), declared = false, inheritedFrom = decl?.toFqn(),
                origin = repo.classes[k.owner]?.origin ?: "external", annotations = emptyList(), suspend = null,
                file = null, lines = null, kdoc = null, source = null)
        }
        return out.sortedBy { it.id }
    }

    private fun signature(k: FnKey): String {
        val ret = Type.getReturnType(k.desc).className.let { if (k.isSuspend) "suspend" else it }
        return "${k.name}(${k.displayParams().joinToString(", ") { it.substringAfterLast('.') }}): ${ret.substringAfterLast('.')}"
    }
}
