package kci

import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper

/** jar 안의 뷰어 HTML 에 graph.json 들을 박아 넣어, 브라우저로 바로 여는 파일 하나를 만든다. 외부 전송 없음. */
object ViewerHtml {
    fun render(graphsJson: List<String>, provenance: String): String {
        val html = ViewerHtml::class.java.getResource("/kci/viewer.html")?.readText()
            ?: error("jar 에 viewer.html 이 없습니다")
        val marker = "<script>\n{"
        check(html.split(marker).size == 2) { "viewer.html 의 스크립트 위치를 찾지 못함" }
        val js = "window.KCI_GRAPHS=[" + graphsJson.joinToString(",") + "];window.KCI_PROV=" +
            jacksonObjectMapper().writeValueAsString(provenance) + ";"
        // 데이터 안의 "</script>" 가 태그를 닫지 않게
        val safe = js.replace("</", "<\\/").replace("\u2028", "\\u2028").replace("\u2029", "\\u2029")
        return html.replace(marker, "<script>$safe</script>\n$marker")
    }
}
