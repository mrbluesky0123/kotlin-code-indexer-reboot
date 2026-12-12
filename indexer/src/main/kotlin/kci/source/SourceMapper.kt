package kci.source

import java.io.File

data class Snippet(val file: String, val startLine: Int, val endLine: Int, val source: String, val kdoc: String?)

/**
 * 함수/클래스의 원본 소스를 잘라낸다.
 * 컴파일러 파서를 쓰지 않는다 (Kotlin 버전 의존 제거): 바이트코드 줄번호로 위치를 잡고,
 * 문자열/주석/중괄호만 인식하는 가벼운 스캐너로 선언 시작~끝을 찾는다.
 */
class SourceMapper(private val projectRoot: File, sourceRoots: List<File>) {
    /** "com/company/order/app/OrderService.kt" -> 파일 */
    private val byPackagePath = HashMap<String, File>()
    private val byName = HashMap<String, MutableList<File>>()
    private val linesCache = HashMap<File, List<String>>()

    init {
        for (root in sourceRoots) root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            byPackagePath[f.relativeTo(root).invariantSeparatorsPath] = f
            byName.getOrPut(f.name) { mutableListOf() } += f
        }
    }

    /** 클래스 내부 이름 + SourceFile 속성으로 파일 찾기. 파일의 package 선언이 디렉터리와 달라도 이름으로 찾는다. */
    fun fileFor(classInternalName: String, sourceFile: String?): File? {
        sourceFile ?: return null
        val pkg = classInternalName.substringBeforeLast('/', "")
        byPackagePath["$pkg/$sourceFile".trimStart('/')]?.let { return it }
        val candidates = byName[sourceFile] ?: return null
        return candidates.singleOrNull() ?: candidates.firstOrNull { lines(it).any { l -> l.trim() == "package ${pkg.replace('/', '.')}" } }
    }

    fun relPath(f: File) = f.relativeTo(projectRoot).invariantSeparatorsPath

    private fun lines(f: File) = linesCache.getOrPut(f) { f.readLines() }

    /**
     * 함수 소스. [minLine]~[maxLine] 은 바이트코드 줄번호 범위(본문 실행문).
     * 위로 올라가며 `fun name` 선언을 찾고, 어노테이션/KDoc 을 포함한 뒤, 본문 끝 중괄호까지.
     */
    fun function(f: File, name: String, minLine: Int, maxLine: Int): Snippet? {
        val ls = lines(f)
        if (minLine < 1 || minLine > ls.size) return null
        val declRe = Regex("""\bfun\s+(<[^>]*>\s*)?([\w.<>?, ]+\.)?`?${Regex.escape(name)}`?\s*[(<]""")
        var decl = -1
        // 줄번호가 어노테이션 줄 등 선언보다 위에 찍히는 경우가 있어서, 조금 아래에서부터 위로 찾는다
        val from = minOf(minLine + 2, maxLine, ls.size) - 1
        for (i in from downTo maxOf(0, minLine - 60)) {
            if (declRe.containsMatchIn(ls[i])) { decl = i; break }
        }
        if (decl < 0) return block(f, minLine - 1, maxLine - 1)
        val end = declarationEnd(ls, decl, maxLine - 1)
        return block(f, withLeadingDocs(ls, decl), maxOf(end, maxLine - 1))
    }

    /**
     * 줄번호가 없는 함수(인터페이스/추상 메서드: Feign 클라이언트 등)의 소스.
     * 클래스 선언 이후 처음 나오는 `fun name(` 선언을 찾는다.
     */
    fun abstractFunction(f: File, classSimpleName: String, name: String): Snippet? {
        val ls = lines(f)
        val classRe = Regex("""\b(class|interface|object)\s+`?${Regex.escape(classSimpleName)}`?\b""")
        val from = ls.indexOfFirst { classRe.containsMatchIn(it) }.coerceAtLeast(0)
        val declRe = Regex("""\bfun\s+(<[^>]*>\s*)?`?${Regex.escape(name)}`?\s*[(<]""")
        val decl = (from until ls.size).firstOrNull { declRe.containsMatchIn(ls[it]) } ?: return null
        return block(f, withLeadingDocs(ls, decl), declarationEnd(ls, decl, decl))
    }

    /** 클래스 소스. 짧으면 전체, 길면 선언부(주 생성자까지). */
    fun type(f: File, simpleName: String, fullLimit: Int = 80): Snippet? {
        val ls = lines(f)
        val declRe = Regex("""\b(class|interface|object)\s+`?${Regex.escape(simpleName)}`?\b""")
        val decl = ls.indexOfFirst { declRe.containsMatchIn(it) && !it.trimStart().startsWith("//") }
        if (decl < 0) return null
        val start = withLeadingDocs(ls, decl)
        val end = declarationEnd(ls, decl, decl)
        return if (end - start + 1 <= fullLimit) block(f, start, end)
        else block(f, start, headerEnd(ls, decl))
    }

    private fun block(f: File, start0: Int, end0: Int): Snippet {
        val ls = lines(f)
        val s = start0.coerceIn(0, ls.size - 1)
        val e = end0.coerceIn(s, ls.size - 1)
        val text = ls.subList(s, e + 1).joinToString("\n")
        val kdoc = Regex("""/\*\*(.*?)\*/""", RegexOption.DOT_MATCHES_ALL).find(text)?.takeIf { text.substring(0, it.range.first).isBlank() }
            ?.groupValues?.get(1)?.lines()?.joinToString("\n") { it.trim().removePrefix("*").trim() }?.trim()
        return Snippet(relPath(f), s + 1, e + 1, text, kdoc?.ifBlank { null })
    }

    /** 선언 바로 위의 어노테이션 줄과 KDoc 블록까지 포함 */
    private fun withLeadingDocs(ls: List<String>, decl: Int): Int {
        var i = decl - 1
        while (i >= 0) {
            val t = ls[i].trim()
            when {
                t.startsWith("@") -> i--
                t.endsWith("*/") -> { while (i >= 0 && !ls[i].trim().startsWith("/**") && !ls[i].trim().startsWith("/*")) i--; i-- }
                else -> break
            }
        }
        return i + 1
    }

    /**
     * 선언의 끝 줄. 선언 줄부터 스캔하며 (괄호) 를 넘긴 뒤 처음 만나는 깊이 0 의 `{` 를 짝 맞춰 닫는다.
     * 본문 중괄호가 없으면(식 본문/선언만) [fallbackEnd].
     */
    private fun declarationEnd(ls: List<String>, decl: Int, fallbackEnd: Int): Int {
        val sc = Scanner(ls, decl)
        var paren = 0
        var angle = 0
        var sigClosedLine = -1   // 파라미터 괄호가 닫힌 줄
        val nextDecl = Regex("""^(@|fun |val |var |}|override |private |public |internal |protected |suspend |abstract |open |class |object |interface |/\*|//)""")
        while (sc.hasNext()) {
            // 본문 없는 선언(추상 메서드): 시그니처가 끝난 뒤 다음 선언이 시작되면 거기서 끝
            if (sigClosedLine >= 0 && sc.line > sigClosedLine && sc.atLineStart() &&
                nextDecl.containsMatchIn(ls.getOrNull(sc.line)?.trim() ?: "")) return sc.line - 1
            val ch = sc.next() ?: continue
            when (ch) {
                '(' -> paren++
                ')' -> { paren--; if (paren == 0) sigClosedLine = sc.line }
                '<' -> if (paren == 0) angle++
                '>' -> if (paren == 0 && angle > 0 && sc.prev != '-') angle--
                '=' -> if (paren == 0 && angle == 0 && sc.peek() != '=' && sc.prev !in "!<>=") return maxOf(fallbackEnd, sc.line)
                '{' -> if (paren == 0) return matchBrace(sc)
            }
        }
        return fallbackEnd
    }

    /** 주 생성자 괄호가 닫히는 줄 (긴 클래스의 헤더 용) */
    private fun headerEnd(ls: List<String>, decl: Int): Int {
        val sc = Scanner(ls, decl)
        var paren = 0
        var opened = false
        while (sc.hasNext()) {
            when (sc.next()) {
                '(' -> { paren++; opened = true }
                ')' -> { paren--; if (opened && paren == 0) return sc.line }
                '{' -> if (paren == 0) return sc.line
            }
        }
        return decl
    }

    private fun matchBrace(sc: Scanner): Int {
        var depth = 1
        while (sc.hasNext()) {
            when (sc.next()) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return sc.line }
            }
        }
        return sc.line
    }

    /**
     * 코드 문자만 돌려주는 스캐너. 문자열("..", """..""", 문자 리터럴)과 주석은 건너뛴다.
     * 문자열 템플릿 ${...} 안의 중괄호는 문자열의 일부로 취급.
     */
    private class Scanner(private val ls: List<String>, startLine: Int) {
        var line = startLine; private set
        private var col = 0
        var prev: Char = ' '; private set
        private var inBlockComment = false

        fun hasNext() = line < ls.size
        fun peek(): Char? = ls.getOrNull(line)?.getOrNull(col)
        fun atLineStart() = col == 0 && !inBlockComment

        fun next(): Char? {
            if (line >= ls.size) return null
            val s = ls[line]
            if (col >= s.length) { line++; col = 0; return null }
            if (inBlockComment) {
                val end = s.indexOf("*/", col)
                if (end < 0) { line++; col = 0 } else { col = end + 2; inBlockComment = false }
                return null
            }
            val c = s[col]
            when {
                s.startsWith("//", col) -> { line++; col = 0; return null }
                s.startsWith("/*", col) -> { inBlockComment = true; col += 2; return null }
                s.startsWith("\"\"\"", col) -> { skipRaw(); return null }
                c == '"' -> { skipString(); return null }
                c == '\'' -> { skipChar(); return null }
            }
            col++
            prev = c
            return c
        }

        private fun skipString() {
            val s = ls[line]; col++
            var depth = 0
            while (col < s.length) {
                val c = s[col]
                if (depth == 0 && c == '\\') { col += 2; continue }
                if (s.startsWith("\${", col)) { depth++; col += 2; continue }
                if (depth > 0 && c == '}') { depth--; col++; continue }
                if (depth == 0 && c == '"') { col++; return }
                col++
            }
        }

        private fun skipRaw() {
            col += 3
            while (line < ls.size) {
                val idx = ls[line].indexOf("\"\"\"", col)
                if (idx >= 0) { col = idx + 3; while (ls[line].getOrNull(col) == '"') col++; return }
                line++; col = 0
            }
        }

        private fun skipChar() {
            val s = ls[line]
            col++
            if (s.getOrNull(col) == '\\') col++
            col++
            if (s.getOrNull(col) == '\'') col++
        }
    }
}
