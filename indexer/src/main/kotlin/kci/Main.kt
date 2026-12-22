package kci

import kci.analysis.Explain

import com.fasterxml.jackson.databind.SerializationFeature
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import kci.analysis.Indexer
import kci.input.AppSpec
import kci.input.Config
import kci.input.PropertySources
import kci.input.ProjectScanner
import kci.analysis.toFqn
import kci.output.ApplicationOut
import kci.output.GraphMerger
import kci.output.LibMode
import kci.output.LibPruner
import kci.output.Graph
import kci.scan.ClassRepo
import kci.source.SourceMapper
import java.io.File
import kotlin.system.exitProcess

private const val USAGE = """
Kotlin 호출 그래프 인덱서 — 컴파일된 .class 를 읽어 graph.json 을 만든다. (빌드 %BUILD%)

사용법:
  java -jar indexer.jar --base-package com.company [옵션]
  java -jar indexer.jar view [--out graph.html] a.json b.json ...   (여러 서비스 합쳐 보기)

옵션:
  --project-root <dir>     레포 루트 (기본: 현재 디렉터리). 모든 서브모듈의 build/classes/kotlin/main 을 찾고,
                           @SpringBootApplication 이 있는 모듈마다 앱 하나로 분석해 한 파일로 합친다.
  --project <name>         프로젝트(레포) 이름 (기본: 루트 디렉터리 이름)
  --base-package <pkg>     사내 패키지 접두어. 여러 개면 콤마로 구분. (필수)
  --service <name>         앱 이름 (앱이 하나일 때만. 기본: 그 앱의 spring.application.name → 모듈 디렉터리 이름)
  --boot-jar <file>        bootJar 경로 (앱이 하나일 때만. 기본: 앱 모듈의 build/libs 에서 자동 탐색).
                           사내 공통 jar 스캔과, 앱이 쓰는 형제 모듈 판정에 쓴다.
  --git-sha <sha>          (기본: CI_COMMIT_SHA 환경변수)
  --out <file>             출력 파일 (기본: graph.json)
  --report <file>          리포트 파일 (기본: index-report.md)
  --no-source              함수 소스 원문을 넣지 않음
  --html <file>            브라우저로 바로 여는 그래프 HTML 도 만든다 (데이터 내장, 외부 전송 없음)
  --lib-functions <mode>   사내 공통 jar(BOOT-INF/lib 중 base-package 클래스가 든 jar) 함수를 어디까지 남길지
                             meaningful (기본) 앱 코드에서 불리고, 그 아래로 오류코드·예외·외부 호출·DB 접근에 닿는 것만
                             used              앱 코드에서 불리는 것 전부
                             all               전부 (안 쓰는 함수 포함)
  --explain <이름>         그 이름이 들어간 함수(예: OrderService#cancel) 안의 호출이 연결됐는지, 빠졌으면 이유를
                           화면과 <report>-explain.txt 에 적는다. 함수가 안 이어질 때 원인 확인용
  --profile <names>        설정 기준 프로필 (기본 prod, 콤마로 여러 개, 뒤가 우선). application-<p>.yml 과
                           @PropertySource("x-${'$'}{spring.profiles.active}.yml") 같은 환경별 파일을 이 기준으로 고른다
  --props <files>          설정값 보충 (콤마 구분): .properties / .yml / .env(KEY=VALUE). 배포 때 환경변수·ConfigMap 으로
                           넣는 값(토픽·서비스 URL 등)을 인덱싱 때 알려준다. yml 보다 우선. 환경변수 이름 그대로 써도 됨
  --extra-source <dirs>    추가 소스 루트(콤마 구분). 사내 공통 모듈 소스처럼 이 서비스 밖에 있는 src/main/kotlin
"""

/** jar 를 만든 커밋 (빌드 때 kci/build.txt 로 들어간다). 어떤 jar 로 돌렸는지 확인용. */
val BUILD: String = object {}.javaClass.getResource("/kci/build.txt")?.readText()?.trim()?.ifEmpty { null } ?: "dev"
val INDEXER_VERSION = "0.1.0+$BUILD"
private val KNOWN_OPTIONS = setOf("help", "project-root", "project", "base-package", "service", "boot-jar", "git-sha", "out", "report",
    "no-source", "html", "lib-functions", "extra-source", "explain", "props", "profile")

fun main(args: Array<String>) {
    if (args.firstOrNull() == "view") { view(args.drop(1)); return }
    val opts = parseArgs(args)
    val unknown = opts.keys - KNOWN_OPTIONS
    if (unknown.isNotEmpty()) {
        System.err.println("[indexer] 모르는 옵션: ${unknown.joinToString { "--$it" }} (빌드 $BUILD — jar 가 오래됐으면 새로 받으세요)")
        println(USAGE.trimIndent().replace("%BUILD%", BUILD)); exitProcess(2)
    }
    if ("help" in opts || "base-package" !in opts) { println(USAGE.trimIndent().replace("%BUILD%", BUILD)); exitProcess(if ("help" in opts) 0 else 2) }

    val root = File(opts["project-root"] ?: ".").absoluteFile.normalize()
    val basePackages = opts.getValue("base-package").split(',').map { it.trim().replace('.', '/') + "/" }
    val started = System.currentTimeMillis()
    Explain.pattern = opts["explain"]?.takeIf { it.isNotBlank() }

    val (graph, info) = try {
        runIndex(root, basePackages, opts["service"], withSource = "no-source" !in opts, project = opts["project"],
            libMode = LibMode.of(opts["lib-functions"]),
            profiles = (opts["profile"] ?: "prod").split(',').map { it.trim() }.filter { it.isNotEmpty() },
            props = Config.loadProps(opts["props"]?.split(',')?.map { File(it.trim()) }?.onEach { require(it.isFile) { "--props 파일 없음: $it" } }.orEmpty()),
            bootJar = opts["boot-jar"]?.let { File(it) }, gitSha = opts["git-sha"] ?: System.getenv("CI_COMMIT_SHA"),
            extraSources = opts["extra-source"]?.split(',')?.map { File(it.trim()).absoluteFile.normalize() }.orEmpty())
    } catch (e: IllegalStateException) {
        System.err.println("[indexer] ${e.message}"); exitProcess(1)
    }
    val service = graph.project

    val out = File(opts["out"] ?: "graph.json")
    jacksonObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValue(out, graph)   // null 도 그대로 출력 (스키마 v2)
    opts["html"]?.let { h ->
        ViewerHtml.write(File(h), listOf(out), "${service} 그래프 (앱 ${graph.applications.joinToString { it.name }}). 다른 레포와의 연결은 view 명령으로 여러 graph.json 을 합쳐 보세요.")
        println("[indexer] 그래프 HTML → $h")
    }
    val report = File(opts["report"] ?: "index-report.md")
    report.writeText(Report.render(graph, info, System.currentTimeMillis() - started))

    if (Explain.pattern != null) {
        val ex = Explain.all()
        val text = buildString {
            appendLine("[explain] '${Explain.pattern}' 이 들어간 함수 안의 호출 (사내 패키지만):")
            if (ex.isEmpty()) appendLine("  (해당 이름의 함수가 없거나, 그 안에 사내 패키지 호출이 없음)")
            ex.forEach { appendLine("  $it") }
        }
        print(text)
        File(report.path.removeSuffix(".md") + "-explain.txt").writeText(text)
    }
    println("[indexer] 빌드 $BUILD · $service (앱 ${graph.applications.joinToString { it.name }}): classes=${graph.classes.size} functions=${graph.functions.size} calls=${graph.calls.size} " +
        "ports=${graph.ports.size} throws=${graph.throws.size} unresolved=${graph.unresolved.size} → ${out.path} (${System.currentTimeMillis() - started}ms)")
}

/** --explain: 최종 그래프에 남았는지, 공통 jar 필터로 빠졌는지, 구현체로 이어지는지. */
private fun explainFinal(raw: Graph, g: Graph, mode: LibMode) {
    val kept = g.calls.map { it.from to it.to }.toSet()
    val impls = g.overrides.groupBy({ it.iface }, { it.impl })
    val matched = raw.functions.filter { Explain.on(it.id) }
    if (matched.isEmpty()) {
        val last = Explain.pattern!!.substringAfterLast('.').substringBefore('(')
        val near = raw.functions.map { it.id }.filter { it.contains(last.substringBefore('#'), ignoreCase = true) }.take(5)
        Explain.note("이름에 맞는 함수가 없음" + if (near.isNotEmpty()) " (비슷한 것: ${near.joinToString { Explain.short(it) }})" else "")
        return
    }
    for (c in raw.calls.filter { Explain.on(it.from) }) {
        val to = Explain.short(c.to)
        if (c.from to c.to in kept) {
            val im = impls[c.to].orEmpty()
            Explain.log(c.from, c.line, to, "최종 연결됨" + if (im.isNotEmpty()) " (구현체: ${im.joinToString { Explain.short(it) }})" else "")
        } else Explain.log(c.from, c.line, to, "빠짐: --lib-functions ${mode.name.lowercase()} 필터 (공통 jar 함수). --lib-functions all 로 확인")
    }
    for (w in raw.wiring.filter { Explain.on(it.target) })
        Explain.log(w.target, null, Explain.short(w.component), "적용(${w.kind}) — 호출이 아니라 wiring")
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

/** 앱 하나의 분석 입력/결과 요약 (리포트용). */
data class AppRun(val app: ApplicationOut, val spec: AppSpec, val classDirs: Int, val bootJars: Int, val sourceRoots: Int, val dropped: Int, val droppedLib: Int,
                  val duplicates: Map<String, List<String>> = emptyMap())
data class RunInfo(val apps: List<AppRun>, val libMode: LibMode)

/**
 * 인덱싱 실행 (CLI 와 테스트에서 공용).
 * 레포 안의 @SpringBootApplication 마다 따로 분석(자기 모듈 + bootJar 에 든 형제 모듈, 자기 설정 파일만)한 뒤 하나로 합친다.
 */
fun runIndex(
    root: File,
    basePackages: List<String>,
    service: String? = null,
    withSource: Boolean = true,
    bootJar: File? = null,
    gitSha: String? = null,
    extraSources: List<File> = emptyList(),
    project: String? = null,
    libMode: LibMode = LibMode.MEANINGFUL,
    props: Map<String, String> = emptyMap(),
    profiles: List<String> = listOf("prod"),
): Pair<Graph, RunInfo> {
    val specs = ProjectScanner.apps(root, listOfNotNull(bootJar))
    check(specs.any { s -> s.modules.isNotEmpty() }) { "build/classes/kotlin/main 을 찾지 못했습니다. 먼저 ./gradlew bootJar 를 실행하세요. root=$root" }
    val names = appNames(root, specs, service)
    val runs = mutableListOf<AppRun>()
    val graphs = mutableListOf<Graph>()
    for ((spec, nm) in specs.zip(names)) {
        val repo = ClassRepo(basePackages)
        spec.modules.forEach { m -> m.classDirs.forEach { repo.loadProjectDir(it, m.name) } }
        spec.modules.forEach { m -> m.generatedClassDirs.forEach { repo.loadHeaderDir(it) } }
        spec.bootJars.forEach { runCatching { repo.loadBootJar(it) }.onFailure { e -> System.err.println("[indexer] bootJar 읽기 실패 ${it.name}: ${e.message}") } }
        val baseConfig = Config.load(spec.modules.flatMap { it.resources }, props, profiles)   // 앱 모듈 설정이 먼저(우선), --props 가 최우선
        if (runs.isEmpty()) System.err.println("[indexer] 설정 프로필: ${profiles.joinToString(",").ifEmpty { "(없음)" }}  (--profile 로 바꿀 수 있음)")
        val ps = PropertySources.find(repo, spec.modules, spec.bootJars, baseConfig)
        ps.notes.forEach { System.err.println("[indexer] $it") }
        val config = baseConfig.withLowerPriority(ps.files)
        val (name, serviceName, nameNote) = nm
        val srcRoots = spec.modules.flatMap { it.sourceRoots } + extraSources.filter { it.isDirectory }
        val sources = if (withSource) SourceMapper(root, srcRoots) else null
        val indexer = Indexer(repo, config, sources, name, gitSha, INDEXER_VERSION)
        Explain.app = name
        val raw = indexer.run()
        val pruned = LibPruner.prune(raw, libMode)   // 사내 공통 jar 함수 거르기 (앱 기준)
        if (Explain.pattern != null) explainFinal(raw, pruned.graph, libMode)
        graphs += pruned.graph
        val app = ApplicationOut(name, serviceName, spec.mainClass?.toFqn(), spec.module?.name, spec.modules.map { it.name })
        val dupNote = repo.duplicates.filterKeys { repo.classes[it]?.origin == "project" }.takeIf { it.isNotEmpty() }?.let { d ->
            "같은 클래스가 여러 위치에 있음 ${d.size}개 (가장 최근 컴파일본을 씀. 남은 옛 build 폴더면 지우세요) 예: ${d.keys.first().toFqn()} → 안 읽은 것 ${d.values.first().first()}"
        }
        dupNote?.let { System.err.println("[indexer] $name: $it") }
        val notes = listOfNotNull(spec.note, nameNote, dupNote)
        runs += AppRun(app, if (notes.isEmpty()) spec else spec.copy(note = notes.joinToString(" / ")), spec.modules.sumOf { it.classDirs.size }, spec.bootJars.size, srcRoots.size, indexer.droppedNonFunction, pruned.droppedFunctions,
            repo.duplicates.filterKeys { repo.classes[it]?.origin == "project" }.mapValues { (k, v) -> listOf(repo.classes[k]?.file?.path ?: "?") + v })
    }
    val graph = GraphMerger.merge(project ?: root.name, gitSha, java.time.Instant.now().toString(), INDEXER_VERSION, runs.map { it.app }, graphs)
    return graph to RunInfo(runs, libMode)
}

/**
 * 앱 이름 정하기. spring.application.name 은 **앱 모듈 자기 설정 파일에서만** 읽는다 (공통 모듈 yml 의 값을 빌려 쓰지 않는다).
 * 이름이 겹치면 (예: api 와 batch 가 둘 다 order) 겹친 앱들은 모듈 디렉터리 이름으로 구분하고,
 * spring.application.name 은 serviceName 으로 남긴다 (다른 서비스가 부를 때 쓰는 이름이라 Linker 가 이걸로도 맞춘다).
 */
private fun appNames(root: File, specs: List<AppSpec>, override: String?): List<Triple<String, String?, String?>> {
    val base = specs.map { spec ->
        val own = Config.load(spec.module?.resources ?: spec.modules.flatMap { it.resources })
        val svc = own["spring.application.name"]?.let { own.resolve(it) ?: it }
        val name = (if (specs.size == 1) override else null) ?: svc ?: spec.module?.simpleName ?: root.name
        Triple(name, svc, spec)
    }
    val dup = base.groupBy { it.first }.filter { it.value.size > 1 }.keys
    val out = base.map { (name, svc, spec) ->
        if (name !in dup) Triple(name, svc, null)
        else {
            val m = spec.module?.simpleName ?: name
            Triple(m, svc, "앱 이름 '$name' 이 다른 앱과 겹쳐서 모듈 이름 '$m' 으로 구분함 (serviceName=${svc ?: "-"})")
        }
    }
    // 모듈 이름까지 겹치면 경로로
    val dup2 = out.groupBy { it.first }.filter { it.value.size > 1 }.keys
    return out.mapIndexed { i, t -> if (t.first in dup2) Triple(specs[i].module?.name?.replace('/', '-') ?: "${t.first}-$i", t.second, t.third) else t }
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
    fun render(g: Graph, info: RunInfo, ms: Long): String = buildString {
        appendLine("# 인덱싱 리포트: ${g.project}")
        appendLine()
        appendLine("- 소요 시간: ${ms}ms, 인덱서 ${g.indexerVersion}, gitSha ${g.gitSha ?: "-"}, 스키마 v${g.schemaVersion}")
        appendLine()
        appendLine("## 애플리케이션 ${info.apps.size}개")
        appendLine()
        appendLine("공통 jar 함수: `${info.libMode.name.lowercase()}` 기준으로 남김")
        appendLine()
        appendLine("| 앱 | 메인 클래스 | 포함 모듈 | 입력 (classes/bootJar/소스) | 진입점 HTTP/Kafka/@Scheduled | 제외한 생성자 등 기록 | 제외한 공통 jar 함수 |")
        appendLine("|---|---|---|---|---|---|---|")
        for (r in info.apps) {
            val a = r.app.name
            fun cnt(k: String) = g.ports.count { it.dir == "IN" && it.kind == k && a in it.applications }
            appendLine("| $a | ${r.app.mainClass ?: "(못 찾음: 레포 전체를 한 앱으로)"} | ${r.app.modules.joinToString(", ")} | ${r.classDirs}/${r.bootJars}/${r.sourceRoots} | ${cnt("HTTP")}/${cnt("KAFKA")}/${cnt("SCHEDULED")} | ${r.dropped} | ${r.droppedLib} |")
        }
        info.apps.mapNotNull { r -> r.spec.note?.let { "- ${r.app.name}: $it" } }.takeIf { it.isNotEmpty() }?.let { notes ->
            appendLine(); notes.forEach { appendLine(it) }
        }
        appendLine()
        appendLine("## 전체")
        appendLine()
        appendLine("| 항목 | 개수 |")
        appendLine("|---|---|")
        appendLine("| 클래스 | ${g.classes.size} |")
        appendLine("| 함수 | ${g.functions.size} (소스 매핑 ${g.functions.count { it.source != null }}, 여러 앱이 공유 ${shared(g)}) |")
        appendLine("| 호출 엣지 | ${g.calls.size} (비동기 ${g.calls.count { it.async }}) |")
        appendLine("| 오류코드 THROWS | ${g.throws.size} |")
        appendLine("| HTTP 포트 IN/OUT | ${g.ports.count { it.kind == "HTTP" && it.dir == "IN" }} / ${g.ports.count { it.kind == "HTTP" && it.dir == "OUT" }} |")
        appendLine("| Kafka 포트 IN/OUT | ${g.ports.count { it.kind == "KAFKA" && it.dir == "IN" }} / ${g.ports.count { it.kind == "KAFKA" && it.dir == "OUT" }} |")
        appendLine("| @Scheduled 진입점 | ${g.ports.count { it.kind == "SCHEDULED" }} |")
        appendLine("| 인터셉터 / 필터 / Aspect 엣지 | ${g.wiring.count { it.kind == "INTERCEPTOR" }} / ${g.wiring.count { it.kind == "FILTER" }} / ${g.wiring.count { it.kind == "ASPECT" }} |")
        appendLine("| 엔티티 접근 (Spring Data / QueryDSL) | ${g.entityAccess.count { it.via == "SPRING_DATA" }} / ${g.entityAccess.count { it.via == "QUERYDSL" }} |")
        appendLine("| 미해결 | ${g.unresolved.size} |")
        if (g.unresolved.isNotEmpty()) {
            appendLine()
            appendLine("## 미해결 항목 (수동 보완 필요)")
            g.unresolved.forEach { appendLine("- [${it.applications.joinToString()}] `${it.kind}` ${it.fn ?: ""}: `${it.raw}` — ${it.reason}") }
        }
        val dups = info.apps.flatMap { r -> r.duplicates.map { (k, v) -> Triple(r.app.name, k, v) } }
        if (dups.isNotEmpty()) {
            appendLine()
            appendLine("## 같은 클래스가 여러 위치에 있음 (${dups.size}건) — 첫 번째(가장 최근 컴파일본)를 읽음")
            appendLine("남아 있는 옛 build 폴더라면 지우세요. 둘 다 쓰는 모듈이라면 같은 이름 클래스가 두 모듈에 있는 것.")
            for ((app, k, v) in dups.sortedBy { it.second }.take(500)) appendLine("- [$app] `${k.replace('/', '.')}`: 읽음 ${v.first()} / 안 읽음 ${v.drop(1).joinToString()}")
            if (dups.size > 500) appendLine("- … 외 ${dups.size - 500}건")
        }
    }

    /** 2개 이상 앱의 관계에 등장하는 함수 수 */
    private fun shared(g: Graph): Int {
        val apps = HashMap<String, MutableSet<String>>()
        for (c in g.calls) for (id in listOf(c.from, c.to)) apps.getOrPut(id) { HashSet() } += c.applications
        return apps.count { it.value.size > 1 }
    }
}
