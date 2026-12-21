package kci.output

/**
 * 사내 공통 jar(origin = lib:*) 함수 중 무엇을 출력에 남길지. 분석은 전부 하고, 내보낼 때만 거른다.
 * 레포 안 모듈(origin = project) 함수는 항상 전부 남긴다.
 *
 *  - ALL        : 전부 남긴다 (예전 동작)
 *  - USED       : 이 앱 코드에서 (건너서라도) 불리는 공통 함수만
 *  - MEANINGFUL : USED 이면서, 호출을 따라 내려가면 오류코드(throws) · 예외(throwsException) · 외부 호출(OUT 포트) ·
 *                 DB 접근(entityAccess) 중 하나에 닿는 공통 함수만. (기본값)
 *
 * 공통 jar 안의 진입점(IN 포트)·@ExceptionHandler 함수는 어느 모드든 남긴다.
 * MEANINGFUL 의 목적지 = 오류코드·예외·OUT 포트·엔티티 접근, 그리고 앱 코드(공통 인터페이스 → 앱 구현체로 돌아오는 경로를 끊지 않도록).
 * "닿는다" 의 엣지 = calls(모든 kind) + wiring(대상 → 인터셉터·필터·어드바이스) + overrides(인터페이스 → 구현).
 */
enum class LibMode { ALL, USED, MEANINGFUL;
    companion object { fun of(s: String?) = when (s?.lowercase()) { null, "", "meaningful" -> MEANINGFUL; "used" -> USED; "all" -> ALL
        else -> error("--lib-functions 는 meaningful | used | all 중 하나: $s") } }
}

object LibPruner {
    data class Result(val graph: Graph, val droppedFunctions: Int)

    fun prune(g: Graph, mode: LibMode): Result {
        if (mode == LibMode.ALL) return Result(g, 0)
        val isLib = g.functions.filter { it.origin.startsWith("lib:") }.map { it.id }.toSet()
        if (isLib.isEmpty()) return Result(g, 0)

        val down = HashMap<String, MutableList<String>>()
        val up = HashMap<String, MutableList<String>>()
        fun edge(a: String, b: String) { down.getOrPut(a) { mutableListOf() } += b; up.getOrPut(b) { mutableListOf() } += a }
        g.calls.forEach { edge(it.from, it.to) }
        g.wiring.forEach { edge(it.target, it.component) }
        g.overrides.forEach { edge(it.iface, it.impl) }

        val anchors = (g.ports.filter { it.dir == "IN" }.map { it.fn } + g.exceptionHandlers.map { it.fn }).toSet()

        // 이 앱 코드(project)와 진입점에서 내려가며 닿는 함수
        val used = bfs(g.functions.filter { !it.origin.startsWith("lib:") }.map { it.id } + anchors, down)
        val keep: Set<String> = if (mode == LibMode.USED) used else {
            // 거꾸로: 의미 있는 지점에서 올라가며 닿는 함수
            // 앱 코드(project 함수)도 목적지로 본다: 공통 jar 의 인터페이스·추상 함수를 거쳐 다시 앱 구현체로 내려가는
            // 경우(예: 공통 모듈이 정의한 Hook 인터페이스 → 서비스의 구현체), 그 공통 함수를 지우면 호출 흐름이 끊긴다.
            val sinks = g.throws.map { it.from } + g.throwsException.map { it.from } +
                g.ports.filter { it.dir == "OUT" }.map { it.fn } + g.entityAccess.map { it.from } +
                g.functions.filter { !it.origin.startsWith("lib:") }.map { it.id }
            used intersect bfs(sinks, up)
        }
        val drop = isLib.filter { it !in keep && it !in anchors }.toSet()
        if (drop.isEmpty()) return Result(g, 0)

        val functions = g.functions.filter { it.id !in drop }
        val calls = g.calls.filter { it.from !in drop && it.to !in drop }
        val throws = g.throws.filter { it.from !in drop }
        val throwsEx = g.throwsException.filter { it.from !in drop }
        val access = g.entityAccess.filter { it.from !in drop }
        val ports = g.ports.filter { it.fn !in drop }
        val handlers = g.exceptionHandlers.filter { it.fn !in drop }
        val errorCodeIds = (throws.map { it.errorCode } + handlers.flatMap { it.errorCodes }).toSet()
        val errorCodes = g.errorCodes.filter { it.id in errorCodeIds }
        val repos = g.repositories.filter { r -> access.any { it.repository == r.id } || g.classes.any { it.id == r.id && it.origin == "project" } }

        // 공통 jar 클래스는 남은 함수가 있거나, 남은 기록이 이름으로 가리키는 것만 (오류코드 enum, 예외, 엔티티, 메시지 타입)
        val referenced = HashSet<String>().apply {
            functions.forEach { add(it.classId) }
            errorCodes.forEach { add(it.enumClass) }
            throws.forEach { it.exception?.let(::add) }
            throwsEx.forEach { add(it.exception) }
            access.forEach { it.entity?.let(::add) }
            handlers.forEach { addAll(it.exceptions) }
            repos.forEach { add(it.id); it.entity?.let(::add) }
            ports.forEach { p -> p.messageType?.fqn?.let(::add) }
        }
        val classes = g.classes.filter { it.origin == "project" || it.id in referenced }

        return Result(g.copy(
            classes = classes, functions = functions, calls = calls,
            wiring = g.wiring.filter { it.target !in drop && it.component !in drop },
            overrides = g.overrides.filter { it.iface !in drop && it.impl !in drop },
            errorCodes = errorCodes, throws = throws, throwsException = throwsEx, exceptionHandlers = handlers,
            repositories = repos, entityAccess = access, ports = ports,
            unresolved = g.unresolved.filter { it.fn == null || it.fn !in drop },
        ), drop.size)
    }

    private fun bfs(starts: Collection<String>, adj: Map<String, List<String>>): Set<String> {
        val seen = LinkedHashSet<String>(starts)
        val q = ArrayDeque(starts)
        while (q.isNotEmpty()) for (n in adj[q.removeFirst()].orEmpty()) if (seen.add(n)) q += n
        return seen
    }
}
