package kci

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kci.analysis.Indexer
import kci.input.Inputs
import kci.output.Graph
import kci.scan.ClassRepo
import kci.source.SourceMapper
import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """
Kotlin 호출 그래프 인덱서 — 컴파일된 .class 를 읽어 graph.json 을 만든다.

사용법:
  java -jar indexer.jar --base-package com.company [옵션]
  java -jar indexer.jar view [--out graph.html] a.json b.json ...   (여러 서비스 합쳐 보기)

옵션:
  --project-root <dir>     서비스 레포 루트 (기본: 현재 디렉터리). 모든 서브모듈의 build/classes/kotlin/main 을 찾는다.
  --base-package <pkg>     사내 패키지 접두어. 여러 개면 콤마로 구분. (필수)
  --service <name>         서비스 이름 (기본: spring.application.name → 디렉터리 이름)
  --boot-jar <file>        bootJar 경로 (기본: build/libs 에서 자동 탐색). 사내 공통 jar 스캔에 쓴다.
  --git-sha <sha>          (기본: CI_COMMIT_SHA 환경변수)
  --out <file>             출력 파일 (기본: graph.json)
  --report <file>          리포트 파일 (기본: index-report.md)
  --no-source              함수 소스 원문을 넣지 않음
  --html <file>            브라우저로 바로 여는 그래프 HTML 도 만든다 (데이터 내장, 외부 전송 없음)
  --extra-source <dirs>    추가 소스 루트(콤마 구분). 사내 공통 모듈 소스처럼 이 서비스 밖에 있는 src/main/kotlin
"""

const val INDEXER_VERSION = "0.1.0"

fun main(args: Array<String>) {
    if (args.firstOrNull() == "view") { view(args.drop(1)); return }
    val opts = parseArgs(args)
    if ("help" in opts || "base-package" !in opts) { println(USAGE.trimIndent()); exitProcess(if ("help" in opts) 0 else 2) }

    val root = File(opts["project-root"] ?: ".").absoluteFile.normalize()
    val basePackages = opts.getValue("base-package").split(',').map { it.trim().replace('.', '/') + "/" }
    val started = System.currentTimeMillis()

    val (graph, inputs) = try {
        runIndex(root, basePackages, opts["service"], withSource = "no-source" !in opts,
            bootJar = opts["boot-jar"]?.let { File(it) }, gitSha = opts["git-sha"] ?: System.getenv("CI_COMMIT_SHA"),
            extraSources = opts["extra-source"]?.split(',')?.map { File(it.trim()).absoluteFile.normalize() }.orEmpty())
    } catch (e: IllegalStateException) {
        System.err.println("[indexer] ${e.message}"); exitProcess(1)
    }
    val service = graph.service

    val out = File(opts["out"] ?: "graph.json")
    jacksonObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(out, graph)
    opts["html"]?.let { h ->
        ViewerHtml.write(File(h), listOf(out), "${service} 단독 그래프. 서비스 간 연결은 view 명령으로 여러 graph.json 을 합쳐 보세요.")
        println("[indexer] 그래프 HTML → $h")
    }
    val report = File(opts["report"] ?: "index-report.md")
    report.writeText(Report.render(graph, inputs, System.currentTimeMillis() - started))

    println("[indexer] $service: classes=${graph.classes.size} functions=${graph.functions.size} calls=${graph.calls.size} " +
        "ports=${graph.ports.size} throws=${graph.throws.size} unresolved=${graph.unresolved.size} → ${out.path} (${System.currentTimeMillis() - started}ms)")
}

private const val VIEW_USAGE = "사용법: java -jar indexer.jar view [--out graph.html] [--no-source] a.json b.json ...\n  --no-source  함수 소스를 빼고 그래프만 (파일이 너무 클 때)"

/** view: 여러 서비스의 graph.json 을 하나의 그래프 HTML 로 합친다. 서비스 간 HTTP/Kafka 연결이 여기서 보인다. */
private fun view(args: List<String>) {
    var out = "graph.html"
    var withSource = true
    val files = mutableListOf<File>()
    var i = 0
    while (i < args.size) {
        when (val a = args[i]) {
            "--out" -> { out = args.getOrNull(i + 1) ?: error("--out 뒤에 파일 이름"); i += 2; continue }
            "--no-source" -> { withSource = false; i++; continue }
            "-h", "--help" -> { println(VIEW_USAGE); return }
            else -> files += File(a).also { require(it.isFile) { "파일 없음: $a" } }
        }
        i++
    }
    if (files.isEmpty()) { System.err.println(VIEW_USAGE); exitProcess(2) }
    val o = File(out)
    ViewerHtml.write(o, files, "${files.size}개 graph.json 을 합친 그래프. 외부로 아무것도 보내지 않습니다.", withSource)
    println("[indexer] ${files.size}개 서비스 → $out (${o.length() / 1024 / 1024}MB, 브라우저로 여세요)")
}

/** 인덱싱 실행 (CLI 와 테스트에서 공용). */
/** 마지막 runIndex 에서 버린 (출발점이 함수가 아닌) 기록 수. 리포트용. */
var lastDropped = 0

fun runIndex(
    root: File,
    basePackages: List<String>,
    service: String? = null,
    withSource: Boolean = true,
    bootJar: File? = null,
    gitSha: String? = null,
    extraSources: List<File> = emptyList(),
): Pair<Graph, Inputs> {
    val inputs = Inputs.discover(root, listOfNotNull(bootJar))
    check(inputs.classDirs.isNotEmpty()) { "build/classes/kotlin/main 을 찾지 못했습니다. 먼저 ./gradlew classes (또는 bootJar) 를 실행하세요. root=$root" }
    val repo = ClassRepo(basePackages)
    inputs.classDirs.forEach { repo.loadProjectDir(it) }
    inputs.bootJars.forEach { runCatching { repo.loadBootJar(it) }.onFailure { e -> System.err.println("[indexer] bootJar 읽기 실패 ${it.name}: ${e.message}") } }
    val svc = service ?: inputs.config["spring.application.name"] ?: root.name
    val sources = if (withSource) SourceMapper(root, inputs.sourceRoots + extraSources.filter { it.isDirectory }) else null
    val indexer = Indexer(repo, inputs.config, sources, svc, gitSha, INDEXER_VERSION)
    val graph = indexer.run()
    lastDropped = indexer.droppedNonFunction
    return graph to inputs
}

private fun parseArgs(args: Array<String>): Map<String, String> {
    val m = LinkedHashMap<String, String>()
    var i = 0
    while (i < args.size) {
        val a = args[i]
        if (a == "-h" || a == "--help") { m["help"] = ""; i++; continue }
        require(a.startsWith("--")) { "알 수 없는 인자: $a" }
        val key = a.removePrefix("--")
        if (key.contains('=')) { m[key.substringBefore('=')] = key.substringAfter('='); i++; continue }
        val next = args.getOrNull(i + 1)
        if (next == null || next.startsWith("--")) { m[key] = ""; i++ } else { m[key] = next; i += 2 }
    }
    return m
}

object Report {
    fun render(g: Graph, inputs: Inputs, ms: Long): String = buildString {
        appendLine("# 인덱싱 리포트: ${g.service}")
        appendLine()
        appendLine("- 소요 시간: ${ms}ms, 인덱서 ${g.indexerVersion}, gitSha ${g.gitSha ?: "-"}")
        appendLine("- 입력: classes 디렉터리 ${inputs.classDirs.size}개, bootJar ${inputs.bootJars.size}개, 소스 루트 ${inputs.sourceRoots.size}개")
        appendLine()
        appendLine("| 항목 | 개수 |")
        appendLine("|---|---|")
        appendLine("| 클래스 | ${g.classes.size} |")
        appendLine("| 함수 | ${g.functions.size} (소스 매핑 ${g.functions.count { it.source != null }}) |")
        appendLine("| 호출 엣지 | ${g.calls.size} (비동기 ${g.calls.count { it.async }}) |")
        appendLine("| 오류코드 THROWS | ${g.throws.size} |")
        appendLine("| HTTP 포트 IN/OUT | ${g.ports.count { it.kind == "HTTP" && it.dir == "IN" }} / ${g.ports.count { it.kind == "HTTP" && it.dir == "OUT" }} |")
        appendLine("| Kafka 포트 IN/OUT | ${g.ports.count { it.kind == "KAFKA" && it.dir == "IN" }} / ${g.ports.count { it.kind == "KAFKA" && it.dir == "OUT" }} |")
        appendLine("| @Scheduled 진입점 | ${g.ports.count { it.kind == "SCHEDULED" }} |")
        appendLine("| 인터셉터 / 필터 / Aspect 엣지 | ${g.calls.count { it.kind == "INTERCEPTOR" }} / ${g.calls.count { it.kind == "FILTER" }} / ${g.calls.count { it.kind == "ASPECT" }} |")
        appendLine("| 생성자 등 함수 밖에서 나가 제외한 호출·throw | $lastDropped |")
        appendLine("| 미해결 | ${g.unresolved.size} |")
        if (g.unresolved.isNotEmpty()) {
            appendLine()
            appendLine("## 미해결 항목 (수동 보완 필요)")
            g.unresolved.forEach { appendLine("- `${it.kind}` ${it.fn ?: ""}: `${it.raw}` — ${it.reason}") }
        }
    }
}
