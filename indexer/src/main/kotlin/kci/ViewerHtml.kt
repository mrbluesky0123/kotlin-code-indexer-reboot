package kci

import com.fasterxml.jackson.databind.node.ArrayNode
import com.fasterxml.jackson.databind.node.ObjectNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import java.io.File

/**
 * jar 안의 뷰어 HTML 에 graph.json 들을 박아 넣어, 브라우저로 바로 여는 파일 하나를 만든다. 외부 전송 없음.
 * 데이터는 들여쓰기를 뺀 JSON 으로 <script type="application/json"> 에 넣는다 (브라우저가 JSON.parse 로 빠르게 읽는다).
 */
object ViewerHtml {
    private val mapper = jacksonObjectMapper()

    fun write(out: File, graphFiles: List<File>, provenance: String, withSource: Boolean = true) {
        val html = ViewerHtml::class.java.getResource("/kci/viewer.html")?.readText()
            ?: error("jar 에 viewer.html 이 없습니다")
        val marker = "<script>\n{"
        check(html.split(marker).size == 2) { "viewer.html 의 스크립트 위치를 찾지 못함" }
        val (head, tail) = html.split(marker)

        out.bufferedWriter().use { w ->
            w.write(head)
            w.write("<script type=\"application/json\" id=\"kci-data\">[")
            graphFiles.forEachIndexed { i, f ->
                val tree = mapper.readTree(f)
                if (!withSource) for (k in listOf("functions", "classes"))
                    (tree[k] as? ArrayNode)?.forEach { (it as? ObjectNode)?.remove("source") }
                if (i > 0) w.write(",")
                // JSON 안의 '<' 를 전부 < 로: "</script>" 나 "<!--" 가 HTML 파서를 깨지 못하게 (JSON 으로는 같은 값)
                w.write(mapper.writeValueAsString(tree).replace("<", "\\u003c"))
            }
            w.write("]</script>\n<script>window.KCI_PROV=")
            w.write(mapper.writeValueAsString(provenance).replace("<", "\\u003c"))
            w.write(";</script>\n")
            w.write(marker)
            w.write(tail)
        }
    }
}
