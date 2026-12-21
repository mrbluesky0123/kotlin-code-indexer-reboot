package kci.output

/**
 * 앱별로 따로 분석한 결과를 레포 하나의 graph.json 으로 합친다.
 *  - 노드(클래스/함수/오류코드/리포지토리): id 로 하나만. 선언된 것 > 상속만 된 것, 소스 있는 것 > 없는 것.
 *  - 관계: applications 를 뺀 나머지가 같으면 같은 관계 → applications 를 합친다.
 */
object GraphMerger {
    fun merge(project: String, gitSha: String?, indexedAt: String, indexerVersion: String, apps: List<ApplicationOut>, graphs: List<Graph>): Graph =
        Graph(
            project = project,
            gitSha = gitSha,
            indexedAt = indexedAt,
            indexerVersion = indexerVersion,
            applications = apps,
            classes = nodes(graphs.flatMap { it.classes }, { it.id }, compareBy({ it.origin != "project" }, { it.source == null })),
            functions = nodes(graphs.flatMap { it.functions }, { it.id }, compareBy({ !it.declared }, { it.source == null }, { it.origin != "project" })),
            calls = rel(graphs.flatMap { it.calls }, { it.copy(applications = emptyList()) }, { r, a -> r.copy(applications = a) })
                .sortedWith(compareBy({ it.from }, { it.line ?: 0 }, { it.to }, { it.kind })),
            wiring = rel(graphs.flatMap { it.wiring }, { it.copy(applications = emptyList()) }, { r, a -> r.copy(applications = a) })
                .sortedWith(compareBy({ it.target }, { it.kind }, { it.component })),
            overrides = rel(graphs.flatMap { it.overrides }, { it.copy(applications = emptyList()) }, { r, a -> r.copy(applications = a) })
                .sortedWith(compareBy({ it.iface }, { it.impl })),
            errorCodes = nodes(graphs.flatMap { it.errorCodes }, { it.id }, compareBy { it.code == null }),
            throws = rel(graphs.flatMap { it.throws }, { it.copy(applications = emptyList()) }, { r, a -> r.copy(applications = a) })
                .sortedWith(compareBy({ it.from }, { it.line ?: 0 }, { it.errorCode })),
            throwsException = rel(graphs.flatMap { it.throwsException }, { it.copy(applications = emptyList()) }, { r, a -> r.copy(applications = a) })
                .sortedWith(compareBy({ it.from }, { it.exception }, { it.line ?: 0 })),
            exceptionHandlers = rel(graphs.flatMap { it.exceptionHandlers }, { it.copy(applications = emptyList()) }, { r, a -> r.copy(applications = a) })
                .sortedBy { it.fn },
            repositories = nodes(graphs.flatMap { it.repositories }, { it.id }, compareBy { it.entity == null }),
            entityAccess = rel(graphs.flatMap { it.entityAccess }, { it.copy(applications = emptyList()) }, { r, a -> r.copy(applications = a) })
                .sortedWith(compareBy({ it.from }, { it.entity }, { it.mode }, { it.method })),
            ports = rel(graphs.flatMap { it.ports }, { it.copy(applications = emptyList()) }, { r, a -> r.copy(applications = a) })
                .sortedWith(compareBy({ it.kind }, { it.dir }, { it.fn }, { it.path }, { it.topic?.raw })),
            unresolved = rel(graphs.flatMap { it.unresolved }, { it.copy(applications = emptyList()) }, { r, a -> r.copy(applications = a) })
                .sortedBy { it.toString() },
        )

    private fun <T> nodes(all: List<T>, id: (T) -> String, prefer: Comparator<T>): List<T> =
        all.groupBy(id).map { (_, xs) -> xs.sortedWith(prefer).first() }.sortedBy(id)

    private fun <T> rel(all: List<T>, key: (T) -> T, withApps: (T, List<String>) -> T): List<T> {
        val apps = LinkedHashMap<T, MutableSet<String>>()
        for (r in all) apps.getOrPut(key(r)) { sortedSetOf() } += appsOf(r)
        return apps.map { (k, a) -> withApps(k, a.toList()) }
    }

    private fun appsOf(r: Any?): List<String> = when (r) {
        is CallOut -> r.applications
        is WiringOut -> r.applications
        is OverrideOut -> r.applications
        is ThrowsOut -> r.applications
        is ThrowsExceptionOut -> r.applications
        is ExceptionHandlerOut -> r.applications
        is EntityAccessOut -> r.applications
        is PortOut -> r.applications
        is UnresolvedOut -> r.applications
        else -> emptyList()
    }
}
