package kci.analysis

/**
 * --explain <이름> : 그 이름이 들어간 함수(예: OrderService, OrderService#cancel) 안의 호출을 하나씩
 * "연결됨 / 빠짐(이유)" 으로 적는다. 사내 코드를 밖으로 꺼내지 않고 왜 엣지가 없는지 확인하는 용도.
 */
object Explain {
    var pattern: String? = null
    private val lines = LinkedHashMap<String, Pair<String, Int>>()   // 줄 → (함수, 줄번호) 정렬 키
    var app: String = ""

    /** 콤마로 여러 개: --explain 'MobileIdTokenService#getWalletToken,MobileIdUserService#load' */
    fun on(id: String): Boolean = pattern?.split(',')?.map { it.trim() }?.any { it.isNotEmpty() && id.contains(it) } == true
    fun log(fromId: String, line: Int?, what: String, result: String) {
        lines.putIfAbsent("[$app] ${short(fromId)} L${line ?: "?"}  $what  →  $result", "$app ${short(fromId)}" to (line ?: Int.MAX_VALUE))
    }
    fun note(s: String) { lines.putIfAbsent("[$app] $s", "$app" to 0) }
    fun all(): List<String> = lines.entries.sortedWith(compareBy({ it.value.first }, { it.value.second })).map { it.key }

    /** com.company.order.app.OrderService#cancel(long) → OrderService#cancel(long) */
    fun short(id: String): String {
        val cls = id.substringBefore('#'); val rest = id.substringAfter('#', "")
        val params = rest.substringAfter('(', "").removeSuffix(")").split(',').filter { it.isNotEmpty() }
            .joinToString(",") { it.substringAfterLast('.') }
        val name = rest.substringBefore('(')
        return cls.substringAfterLast('.') + if (rest.isEmpty()) "" else "#$name($params)"
    }
}
