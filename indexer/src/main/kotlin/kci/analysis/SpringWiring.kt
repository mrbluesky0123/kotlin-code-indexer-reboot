package kci.analysis

import kci.output.CallOut
import kci.output.PortOut
import kci.output.UnresolvedOut
import kci.scan.ClassRepo
import kci.scan.LoadedClass
import kci.spring.Ann
import kci.spring.anns
import kci.spring.find
import kci.spring.has
import org.objectweb.asm.Opcodes
import org.objectweb.asm.Type
import org.objectweb.asm.tree.AbstractInsnNode
import org.objectweb.asm.tree.FieldInsnNode
import org.objectweb.asm.tree.MethodInsnNode
import org.objectweb.asm.tree.MethodNode
import org.objectweb.asm.tree.TypeInsnNode

/**
 * Spring 이 대신 불러서 코드에 호출문이 없는 것들을 엣지로 잇는다.
 *
 *  - INTERCEPTOR : HTTP 핸들러(컨트롤러 메서드) → HandlerInterceptor.preHandle/postHandle/afterCompletion
 *                  WebMvcConfigurer.addInterceptors 의 addPathPatterns / excludePathPatterns 를 읽어 경로별로 붙인다.
 *  - FILTER      : HTTP 핸들러 → Filter.doFilter / OncePerRequestFilter.doFilterInternal / WebFilter.filter
 *                  @Component 면 전체, FilterRegistrationBean 이면 addUrlPatterns/setUrlPatterns, @WebFilter 면 urlPatterns.
 *  - ASPECT      : 포인트컷에 걸리는 함수 → @Around/@Before/... 어드바이스 메서드
 *                  @annotation / @within / @target / within / execution / 이름 있는 @Pointcut 과 && || ! 조합.
 *
 * 실행 순서로는 인터셉터/필터가 핸들러보다 먼저지만, "이 API 를 타면 어디까지 닿나" 를 보려고 핸들러 → 인터셉터 방향으로 잇는다.
 */
class SpringWiring(
    private val repo: ClassRepo,
    private val norm: Normalizer,
    private val callSites: List<CallSite>,
    private val isFunction: (FnKey) -> Boolean,
    private val allFunctions: () -> Collection<FnKey>,
    private val unresolved: MutableList<UnresolvedOut>,
    private val contextPath: String?,
) {
    private data class Handler(val fn: String, val path: String)

    fun edges(ports: List<PortOut>): List<CallOut> {
        val ctx = contextPath?.let { normalizeCtx(it) }.orEmpty()
        val handlers = ports.filter { it.dir == "IN" && it.kind == "HTTP" && it.path != null }
            .map { Handler(it.fn, it.path!!.let { p -> if (ctx.isNotEmpty() && p.startsWith(ctx)) p.removePrefix(ctx).ifEmpty { "/" } else p }) }
            .distinct()
        return interceptorEdges(handlers) + filterEdges(handlers) + aspectEdges()
    }

    private fun normalizeCtx(p: String) = "/" + p.trim('/').let { if (it.isEmpty()) return "" else it }

    // ------------------------------------------------------------------ 인터셉터

    private fun interceptorEdges(handlers: List<Handler>): List<CallOut> {
        val out = mutableListOf<CallOut>()
        for (cs in callSites) {
            if (cs.owner != INTERCEPTOR_REGISTRY || cs.name != "addInterceptor") continue
            val types = beanTypes(cs, cs.flow.origin(cs.flow.argValue(cs.insn, 0, 1)), HANDLER_INTERCEPTOR)
            if (types.isEmpty()) {
                unresolved += UnresolvedOut(cs.from.id, "INTERCEPTOR", "addInterceptor", "등록된 인터셉터 클래스를 알아내지 못함"); continue
            }
            // 같은 메서드 안에서 이 registration 에 이어 붙은 addPathPatterns / excludePathPatterns
            val includes = mutableListOf<String>(); val excludes = mutableListOf<String>()
            var unknownPattern = false
            for (o in callSites) {
                if (o.inMethod !== cs.inMethod || o.owner != INTERCEPTOR_REGISTRATION) continue
                if (o.name != "addPathPatterns" && o.name != "excludePathPatterns") continue
                if (chainRoot(o.flow, o.insn, INTERCEPTOR_REGISTRATION) !== cs.insn) continue
                val ps = o.flow.strings(o.flow.argValue(o.insn, 0, 1))
                if (ps == null) { unknownPattern = true; continue }
                if (o.name == "addPathPatterns") includes += ps else excludes += ps
            }
            if (unknownPattern) unresolved += UnresolvedOut(cs.from.id, "INTERCEPTOR_PATTERN", types.joinToString { it.toFqn() }, "경로 패턴을 리터럴로 풀지 못함 (모든 경로로 간주)")
            val inc = includes.ifEmpty { listOf("/**") }
            for (h in handlers) {
                val hit = inc.firstOrNull { antMatch(it, h.path) } ?: continue
                if (excludes.any { antMatch(it, h.path) }) continue
                for (t in types) for (fn in methodsOf(t, INTERCEPTOR_METHODS))
                    out += CallOut(h.fn, fn.id, "INTERCEPTOR", async = false, line = null,
                        detail = mapOf("component" to t.toFqn(), "phase" to fn.name, "pattern" to hit))
            }
        }
        return out
    }

    /** a.b().c().d() 체인에서 [owner] 타입 호출을 거슬러 올라가 맨 처음(owner 가 아닌) 호출 명령어. */
    private fun chainRoot(flow: MethodFlow, insn: MethodInsnNode, owner: String): AbstractInsnNode? {
        var cur: AbstractInsnNode? = flow.origin(flow.receiverValue(insn))
        var guard = 0
        while (cur is MethodInsnNode && cur.owner == owner && guard++ < 20) cur = flow.origin(flow.receiverValue(cur))
        return cur
    }

    /**
     * 값 하나가 어떤 (프로젝트) 클래스의 인스턴스인지: new X / 필드 타입 / 메서드 반환 타입 / 파라미터 타입.
     * 인터페이스·추상 타입이면 그 하위 구현체 전부.
     */
    private fun beanTypes(cs: CallSite, o: AbstractInsnNode?, base: String): List<String> {
        val declared: String? = when {
            o is TypeInsnNode && o.opcode == Opcodes.NEW -> o.desc
            o is FieldInsnNode -> Type.getType(o.desc).takeIf { it.sort == Type.OBJECT }?.internalName
            o is MethodInsnNode -> Type.getReturnType(o.desc).takeIf { it.sort == Type.OBJECT }?.internalName
            else -> cs.flow.paramIndexOf(o)?.let { Type.getArgumentTypes(cs.inMethod.desc).getOrNull(it) }?.takeIf { it.sort == Type.OBJECT }?.internalName
        }
        return concreteSubtypes(declared ?: base, base)
    }

    private fun concreteSubtypes(type: String, base: String): List<String> {
        val c = repo.classes[type]
        if (c != null && !c.isInterface && !c.isAbstract) return listOf(type)
        return repo.classes.values.filter { !it.isInterface && !it.isAbstract && repo.isBase(it.name) && !norm.isAnonymous(it) &&
            repo.isSubtypeOf(it.name, type) && repo.isSubtypeOf(it.name, base) }.map { it.name }
    }

    /** 클래스(와 프로젝트 상위 클래스)에 실제로 구현된, 이름이 [names] 인 함수. 하위 클래스 것이 우선. */
    private fun methodsOf(type: String, names: Set<String>): List<FnKey> {
        val found = LinkedHashMap<String, FnKey>()
        for (s in repo.supertypes(type)) {
            val c = repo.classes[s] ?: continue
            for (m in c.node.methods) {
                if (m.name !in names || m.name in found || m.access and (Opcodes.ACC_ABSTRACT or Opcodes.ACC_SYNTHETIC or Opcodes.ACC_BRIDGE) != 0) continue
                val k = norm.realOf(s, m) ?: continue
                if (isFunction(k)) found[m.name] = k
            }
        }
        return found.values.toList()
    }

    // ------------------------------------------------------------------ 필터

    private fun filterEdges(handlers: List<Handler>): List<CallOut> {
        val filters = repo.classes.values.filter { c ->
            repo.isBase(c.name) && !c.isInterface && !c.isAbstract && !norm.isAnonymous(c) && FILTER_TYPES.any { repo.isSubtypeOf(c.name, it) }
        }
        if (filters.isEmpty()) return emptyList()
        // FilterRegistrationBean(new X()) 와 그 빈의 addUrlPatterns / setUrlPatterns
        val registered = HashMap<String, MutableList<String>>()          // filter -> url patterns (비어 있으면 전체)
        for (cs in callSites) {
            if (cs.owner != FILTER_REGISTRATION_BEAN || cs.name != "<init>" || Type.getArgumentTypes(cs.desc).isEmpty()) continue
            val n = Type.getArgumentTypes(cs.desc).size
            val types = beanTypes(cs, cs.flow.origin(cs.flow.argValue(cs.insn, 0, n)), "java/lang/Object").filter { t -> filters.any { it.name == t } }
            val bean = cs.newInsnOf()
            val pats = mutableListOf<String>()
            for (o in callSites) {
                if (o.inMethod !== cs.inMethod || o.name !in setOf("addUrlPatterns", "setUrlPatterns")) continue
                if (bean == null || o.flow.origin(o.flow.receiverValue(o.insn)) !== bean) continue
                val ps = o.flow.strings(o.flow.argValue(o.insn, 0, 1))
                if (ps != null) pats += ps
                else unresolved += UnresolvedOut(o.from.id, "FILTER_PATTERN", types.joinToString { it.toFqn() }, "URL 패턴을 리터럴로 풀지 못함 (모든 경로로 간주)")
            }
            types.forEach { registered.getOrPut(it) { mutableListOf() } += pats }
        }
        val out = mutableListOf<CallOut>()
        for (f in filters) {
            val anns = f.node.anns()
            val webFilter = anns.find(WEB_FILTER) ?: anns.find(WEB_FILTER_JAVAX)
            val patterns: List<String> = when {
                f.name in registered -> registered.getValue(f.name).ifEmpty { listOf("/*") }
                webFilter != null -> webFilter.strings("urlPatterns", "value").ifEmpty { listOf("/*") }
                isBean(f) || isBeanMethodType(f.name) -> listOf("/*")
                else -> continue   // 등록되지 않은 필터는 동작하지 않는다
            }
            val fns = methodsOf(f.name, FILTER_METHODS)
            for (h in handlers) {
                val hit = patterns.firstOrNull { servletMatch(it, h.path) } ?: continue
                for (fn in fns) out += CallOut(h.fn, fn.id, "FILTER", async = false, line = null,
                    detail = mapOf("component" to f.name.toFqn(), "phase" to fn.name, "pattern" to hit))
            }
        }
        return out
    }

    private val beanMethodTypes: Set<String> by lazy {
        repo.classes.values.flatMap { c -> c.node.methods.filter { it.anns().has(BEAN) }.mapNotNull { Type.getReturnType(it.desc).takeIf { t -> t.sort == Type.OBJECT }?.internalName } }.toSet()
    }
    private fun isBeanMethodType(t: String) = t in beanMethodTypes

    /** 스테레오타입(@Component, @Service ... 또는 그걸 붙인 사내 어노테이션) 이 붙은 클래스. */
    private fun isBean(c: LoadedClass): Boolean = c.node.anns().any { isStereotype(it.type, 0) }
    private fun isStereotype(type: String, depth: Int): Boolean {
        if (type in STEREOTYPES) return true
        if (depth > 2) return false
        val a = repo.classes[type] ?: return false
        return a.node.anns().any { it.type != type && isStereotype(it.type, depth + 1) }
    }

    // ------------------------------------------------------------------ Aspect

    private class Advice(val cls: LoadedClass, val m: MethodNode, val kind: String, val expr: String)

    private fun aspectEdges(): List<CallOut> {
        val aspects = repo.classes.values.filter { it.node.anns().has(ASPECT) }
        if (aspects.isEmpty()) return emptyList()
        val advices = aspects.flatMap { c -> c.node.methods.mapNotNull { m ->
            val a = m.anns().firstOrNull { it.type in ADVICE_TYPES } ?: return@mapNotNull null
            val expr = a.string("value", "pointcut") ?: return@mapNotNull null
            Advice(c, m, a.simpleName, expr)
        } }
        val aspectNames = aspects.map { it.name }.toSet()
        val targets = allFunctions().filter { k ->
            val c = repo.classes[k.owner] ?: return@filter false
            val m = c.method(k.name, k.desc) ?: return@filter false
            k.owner !in aspectNames && !c.isInterface && repo.isBase(c.name) && isBean(c) &&
                m.access and Opcodes.ACC_PUBLIC != 0 && m.access and (Opcodes.ACC_STATIC or Opcodes.ACC_ABSTRACT) == 0
        }
        val out = mutableListOf<CallOut>()
        for (ad in advices) {
            val adviceFn = norm.realOf(ad.cls.name, ad.m) ?: continue
            if (!isFunction(adviceFn)) continue
            val pc = try { PointcutParser(ad.expr).parse() } catch (e: Exception) {
                unresolved += UnresolvedOut(adviceFn.id, "POINTCUT", ad.expr, "포인트컷을 해석하지 못함: ${e.message}"); continue
            }
            val ctx = PcContext(ad, mutableSetOf())
            var hits = 0
            for (t in targets) {
                if (t == adviceFn) continue
                if (eval(pc, t, ctx) == true) {
                    hits++
                    out += CallOut(t.id, adviceFn.id, "ASPECT", async = false, line = null,
                        detail = mapOf("component" to ad.cls.name.toFqn(), "advice" to ad.kind, "pointcut" to ad.expr))
                }
            }
            if (ctx.unknown.isNotEmpty())
                unresolved += UnresolvedOut(adviceFn.id, "POINTCUT", ad.expr, "지원하지 않는 포인트컷 조각을 '안 걸림' 으로 봄: ${ctx.unknown.joinToString()}")
        }
        return out
    }

    private class PcContext(val advice: Advice, val unknown: MutableSet<String>, val depth: Int = 0)

    private fun eval(pc: Pc, k: FnKey, ctx: PcContext): Boolean = when (pc) {
        is Pc.And -> eval(pc.a, k, ctx) && eval(pc.b, k, ctx)
        is Pc.Or -> eval(pc.a, k, ctx) || eval(pc.b, k, ctx)
        is Pc.Not -> !eval(pc.a, k, ctx)
        is Pc.Prim -> evalPrim(pc, k, ctx)
    }

    private fun evalPrim(p: Pc.Prim, k: FnKey, ctx: PcContext): Boolean {
        val c = repo.classes[k.owner]!!
        val m = c.method(k.name, k.desc)!!
        val arg = p.arg.trim()
        return when (p.name) {
            "@annotation" -> annType(arg, ctx)?.let { t -> m.anns().has(t) } ?: false
            "@within", "@target" -> annType(arg, ctx)?.let { t -> c.node.anns().has(t) } ?: false
            "within" -> typeMatch(arg, c.name)
            "execution" -> executionMatch(arg, c, m)
            "args", "this", "target", "@args" -> true    // 바인딩/런타임 조건: 정적으로는 통과로 본다
            else -> {
                // 이름 있는 포인트컷 참조: serviceLayer() / com.x.Pointcuts.serviceLayer()
                if (p.isRef) {
                    val ref = namedPointcut(p.name, ctx.advice.cls)
                    if (ref == null || ctx.depth > 8) { ctx.unknown += "${p.name}()"; false }
                    else eval(PointcutParser(ref.second).parse(), k, PcContext(Advice(ref.first, ctx.advice.m, ctx.advice.kind, ref.second), ctx.unknown, ctx.depth + 1))
                } else { ctx.unknown += "${p.name}(${p.arg})"; false }
            }
        }
    }

    /** @annotation(x) 의 x: FQN 이면 그 타입, 바인딩 이름이면 어드바이스 메서드 파라미터 타입. */
    private fun annType(arg: String, ctx: PcContext): String? {
        if (arg.contains('.')) return arg.replace('.', '/').let { t -> resolveNested(t) }
        val m = ctx.advice.m
        val static = m.access and Opcodes.ACC_STATIC != 0
        val types = Type.getArgumentTypes(m.desc)
        var slot = if (static) 0 else 1
        types.forEach { t ->
            val lv = m.localVariables?.firstOrNull { it.index == slot && it.name == arg }
            if (lv != null) return t.internalName
            slot += t.size
        }
        return types.firstOrNull { it.sort == Type.OBJECT && it.internalName.substringAfterLast('/').equals(arg, ignoreCase = true) }?.internalName
    }

    /** com/x/Outer/Inner → com/x/Outer$Inner (로딩된 클래스 기준) */
    private fun resolveNested(t: String): String {
        if (repo.header(t) != null) return t
        var s = t
        while (s.contains('/')) {
            val i = s.lastIndexOf('/')
            s = s.substring(0, i) + "$" + s.substring(i + 1)
            if (repo.header(s) != null) return s
        }
        return t
    }

    private fun namedPointcut(name: String, from: LoadedClass): Pair<LoadedClass, String>? {
        val (owner, simple) = if (name.contains('.')) name.substringBeforeLast('.').replace('.', '/').let { resolveNested(it) } to name.substringAfterLast('.') else from.name to name
        val candidates = listOfNotNull(repo.classes[owner]) + repo.supertypes(owner).drop(1).mapNotNull { repo.classes[it] }
        for (c in candidates) for (m in c.node.methods) {
            if (m.name != simple) continue
            val a = m.anns().find(POINTCUT) ?: continue
            return c to (a.string("value") ?: return null)
        }
        return null
    }

    /** execution([수식어] 반환타입 [선언타입.]이름(파라미터) [throws ..]) — 파라미터는 보지 않는다. */
    private fun executionMatch(arg: String, c: LoadedClass, m: MethodNode): Boolean {
        val head = arg.substringBefore('(').trim()
        val tokens = head.split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (tokens.isEmpty()) return false
        val annReq = tokens.filter { it.startsWith("@") }.map { resolveNested(it.drop(1).replace('.', '/')) }
        if (annReq.any { !m.anns().has(it) }) return false
        val mods = tokens.dropLast(1).filter { !it.startsWith("@") }
        if ("public" in mods && m.access and Opcodes.ACC_PUBLIC == 0) return false
        val sig = tokens.last()
        val dot = sig.lastIndexOf('.')
        val namePat = if (dot < 0) sig else sig.substring(dot + 1)
        val typePat = when {
            dot < 0 -> "*"
            dot > 0 && sig[dot - 1] == '.' -> sig.substring(0, dot + 1) + "*"   // com.x..find* → 타입 com.x..*
            else -> sig.substring(0, dot)
        }
        return Regex(wild(namePat)).matches(m.name) && typeMatch(typePat, c.name)
    }

    /** AspectJ 타입 패턴: com.x..*Service / com.x.Foo+ / * */
    private fun typeMatch(pattern: String, internalName: String): Boolean {
        val p = pattern.trim()
        if (p == "*" || p == "*..*") return true
        val sub = p.endsWith("+")
        val rx = Regex(typeRegex(p.removeSuffix("+")))
        val names = if (sub) repo.supertypes(internalName) else listOf(internalName)
        return names.any { rx.matches(it.replace('/', '.').replace('$', '.')) }
    }

    private fun typeRegex(p: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < p.length) {
            when {
                p.startsWith("..", i) -> { sb.append("\\.(?:[^.]+\\.)*"); i += 2 }
                p[i] == '*' -> { sb.append("[^.]*"); i++ }
                p[i] == '.' -> { sb.append("\\."); i++ }
                else -> { sb.append(Regex.escape(p[i].toString())); i++ }
            }
        }
        return sb.toString()
    }

    private fun wild(p: String) = p.split('*').joinToString("[^.]*") { Regex.escape(it) }

    // ------------------------------------------------------------------ 경로 매칭

    // Spring MVC 패턴(/api/**, /x/{id}, /x/*.json) 과 인덱서 경로(/api/v1/orders/{*}).
    fun antMatch(pattern: String, path: String): Boolean {
        val ps = pattern.trim('/').split('/').filter { it.isNotEmpty() }
        val xs = path.trim('/').split('/').filter { it.isNotEmpty() }
        return matchSeg(ps, 0, xs, 0)
    }

    private fun matchSeg(ps: List<String>, i: Int, xs: List<String>, j: Int): Boolean {
        if (i == ps.size) return j == xs.size
        val p = ps[i]
        if (p == "**" || (p.startsWith("{*") && p.endsWith("}"))) return (j..xs.size).any { matchSeg(ps, i + 1, xs, it) }
        if (j == xs.size) return false
        return segMatch(p, xs[j]) && matchSeg(ps, i + 1, xs, j + 1)
    }

    private fun segMatch(p: String, x: String): Boolean {
        val pIsWild = p == "*" || (p.startsWith("{") && p.endsWith("}"))
        if (x == "{*}") return pIsWild            // 경로 변수 자리는 "아무 값" 패턴만 받는다
        if (pIsWild) return true
        val rx = p.replace(Regex("""\{[^}]*}"""), "*").split('*').joinToString("[^/]*") { Regex.escape(it) }
        return Regex(rx).matches(x)
    }

    // 서블릿 url-pattern: /* , /api/* , *.do , /exact
    fun servletMatch(pattern: String, path: String): Boolean = when {
        pattern == "/*" || pattern == "/" || pattern == "/**" -> true
        pattern.endsWith("/*") -> pattern.removeSuffix("/*").let { pre -> path == pre || path.startsWith("$pre/") }
        pattern.startsWith("*.") -> path.endsWith(pattern.drop(1))
        else -> antMatch(pattern, path)
    }

    companion object {
        const val INTERCEPTOR_REGISTRY = "org/springframework/web/servlet/config/annotation/InterceptorRegistry"
        const val INTERCEPTOR_REGISTRATION = "org/springframework/web/servlet/config/annotation/InterceptorRegistration"
        const val HANDLER_INTERCEPTOR = "org/springframework/web/servlet/HandlerInterceptor"
        val INTERCEPTOR_METHODS = setOf("preHandle", "postHandle", "afterCompletion", "afterConcurrentHandlingStarted")
        val FILTER_TYPES = listOf("jakarta/servlet/Filter", "javax/servlet/Filter", "org/springframework/web/server/WebFilter")
        val FILTER_METHODS = setOf("doFilter", "doFilterInternal", "filter")
        const val FILTER_REGISTRATION_BEAN = "org/springframework/boot/web/servlet/FilterRegistrationBean"
        const val WEB_FILTER = "jakarta/servlet/annotation/WebFilter"
        const val WEB_FILTER_JAVAX = "javax/servlet/annotation/WebFilter"
        const val BEAN = "org/springframework/context/annotation/Bean"
        const val ASPECT = "org/aspectj/lang/annotation/Aspect"
        const val POINTCUT = "org/aspectj/lang/annotation/Pointcut"
        val ADVICE_TYPES = setOf("Around", "Before", "After", "AfterReturning", "AfterThrowing").map { "org/aspectj/lang/annotation/$it" }.toSet()
        val STEREOTYPES = setOf(
            "org/springframework/stereotype/Component", "org/springframework/stereotype/Service",
            "org/springframework/stereotype/Repository", "org/springframework/stereotype/Controller",
            "org/springframework/web/bind/annotation/RestController", "org/springframework/context/annotation/Configuration",
        )
    }
}

/** 포인트컷 식 트리 */
sealed interface Pc {
    data class And(val a: Pc, val b: Pc) : Pc
    data class Or(val a: Pc, val b: Pc) : Pc
    data class Not(val a: Pc) : Pc
    /** designator(arg) — isRef 면 이름 있는 포인트컷 참조 serviceLayer() */
    data class Prim(val name: String, val arg: String, val isRef: Boolean) : Pc
}

/** && || ! (and or not) 괄호 를 지원하는 작은 재귀 하강 파서. */
class PointcutParser(private val s: String) {
    private var i = 0
    private val designators = setOf("execution", "within", "@within", "@annotation", "@target", "@args", "args", "this", "target", "bean")

    fun parse(): Pc { val r = or(); ws(); require(i == s.length) { "남은 문자: ${s.substring(i)}" }; return r }

    private fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
    private fun word(w: String): Boolean {
        ws()
        if (s.startsWith(w, i) && (i + w.length == s.length || !s[i + w.length].isLetterOrDigit())) { i += w.length; return true }
        return false
    }
    private fun sym(t: String): Boolean { ws(); if (s.startsWith(t, i)) { i += t.length; return true }; return false }

    private fun or(): Pc { var l = and(); while (sym("||") || word("or")) l = Pc.Or(l, and()); return l }
    private fun and(): Pc { var l = not(); while (sym("&&") || word("and")) l = Pc.And(l, not()); return l }
    private fun not(): Pc = if (sym("!") || word("not")) Pc.Not(not()) else atom()

    private fun atom(): Pc {
        ws()
        if (sym("(")) { val r = or(); require(sym(")")) { "')' 없음" }; return r }
        val start = i
        while (i < s.length && (s[i].isLetterOrDigit() || s[i] in "@._$")) i++
        val name = s.substring(start, i)
        require(name.isNotEmpty()) { "식이 비어 있음 (위치 $start)" }
        ws()
        require(i < s.length && s[i] == '(') { "'(' 없음: $name" }
        // 짝 맞는 ) 까지 그대로 인자
        var depth = 0; val argStart = i + 1
        while (i < s.length) { if (s[i] == '(') depth++; if (s[i] == ')') { depth--; if (depth == 0) break }; i++ }
        require(i < s.length) { "')' 없음: $name" }
        val arg = s.substring(argStart, i); i++
        return Pc.Prim(name, arg, isRef = name !in designators)
    }
}
