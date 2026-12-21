package kci

import kci.output.Graph
import org.junit.jupiter.api.DisplayName
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.TestInstance
import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * 골든 테스트: fixtures/ 의 샘플 MSA 를 인덱싱해서 "반드시 나와야 하는 사실" 을 확인한다.
 * 같은 테스트를 -PfixtureKotlinVersion=1.9.25 / 2.2.0 / 2.5.0 으로 돌려 Kotlin 버전 독립성을 검증한다.
 */
class FixtureGoldenTest {
    companion object {
        private val fixtures = File(System.getProperty("fixtures.dir") ?: "../fixtures")
        private val cache = HashMap<String, Graph>()
        fun graph(service: String): Graph = cache.getOrPut(service) {
            runIndex(File(fixtures, service), listOf("com/company/")).first
        }

        private const val P = "com.company.order"
        private const val ORDER_SERVICE = "$P.app.OrderService"
        private const val PLACE = "$ORDER_SERVICE#place(long,long,int)"
        private const val CANCEL = "$ORDER_SERVICE#cancel(long,java.lang.String)"
    }

    private fun Graph.call(from: String, to: String) = calls.firstOrNull { it.from == from && it.to == to }
    private fun Graph.wired(target: String, component: String) = wiring.singleOrNull { it.target == target && it.component == component }
    private fun Graph.assertWired(target: String, component: String, kind: String) {
        val w = wired(target, component) ?: fail("wiring 없음: $target -> $component\n실제: ${wiring.filter { it.target == target }.map { it.component }}")
        assertEquals(kind, w.kind)
        assertTrue(calls.none { it.from == target && it.to == component }, "wiring 이 calls 에도 들어감: $target -> $component")
    }

    private fun Graph.assertCall(from: String, to: String, kind: String = "CALL", async: Boolean? = null) {
        val c = call(from, to) ?: fail("호출 엣지 없음: $from -> $to\n실제: ${calls.filter { it.from == from }.map { it.to }}")
        assertEquals(kind, c.kind, "$from -> $to kind")
        if (async != null) assertEquals(async, c.async, "$from -> $to async")
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("order-service 내부 호출")
    inner class InternalCalls {
        private val g = graph("order-service")

        @Test
        fun `동명 함수 save 와 findById 가 리시버 타입별로 구분된다`() {
            g.assertCall(PLACE, "$P.domain.OrderRepository#save(java.lang.Object)")
            g.assertCall(PLACE, "$P.domain.UserRepository#findById(java.lang.Object)")
            assertTrue(g.call(PLACE, "$P.domain.OrderRepository#findById(java.lang.Object)") == null, "place 는 OrderRepository.findById 를 부르지 않는다")
        }

        @Test
        fun `상속받은 메서드는 선언 위치를 기록한다`() {
            val save = g.functions.first { it.id == "$P.domain.OrderRepository#save(java.lang.Object)" }
            assertEquals(false, save.declared)
            assertEquals("org.springframework.data.repository.CrudRepository", save.inheritedFrom)
        }

        @Test
        fun `컨트롤러 → 서비스, 인터페이스 호출과 구현체`() {
            g.assertCall("$P.api.OrderController#create($P.api.CreateOrderRequest)", PLACE)
            g.assertCall(PLACE, "$P.payment.PaymentGateway#authorize(long,long)")
            val impls = g.overrides.filter { it.iface == "$P.payment.PaymentGateway#authorize(long,long)" }
            assertEquals(setOf("$P.payment.TossGateway#authorize(long,long)", "$P.payment.KakaoGateway#authorize(long,long)"), impls.map { it.impl }.toSet())
            assertTrue(impls.first { it.impl.contains("Toss") }.primary)
        }

        @Test
        fun `기본 인자 함수는 원래 함수로 합쳐진다`() {
            assertTrue(g.functions.none { it.id.contains("\$default") || it.id.contains("\$lambda") || it.id.contains("\$suspendImpl") },
                "합성 함수가 노드로 남으면 안 됨: ${g.functions.map { it.id }.filter { it.contains('$') }}")
        }

        @Test
        fun `코루틴 launch 안의 호출은 바깥 suspend 함수에 비동기로 귀속된다`() {
            val warmUp = "$ORDER_SERVICE#warmUp(long)"
            g.assertCall(warmUp, "$P.domain.OrderRepository#count()", async = true)
            g.assertCall(warmUp, "$P.domain.UserRepository#findById(java.lang.Object)", async = false)
            assertEquals(true, g.functions.first { it.id == warmUp }.suspend)
        }

        @Test
        fun `reified inline 함수는 노드가 되고, inline 호출은 같은 이름의 다른 함수가 아니라 실제 위치로 잇는다`() {
            val cur = "$ORDER_SERVICE#currentUser()"
            val inl = "$P.web.RequestContext#valueOf(java.lang.String)"
            assertTrue(g.functions.any { it.id == inl }, "reified inline 함수 노드 없음")
            g.assertCall(cur, inl, "INLINE")
            g.assertCall(cur, "$P.web.LegacyContext#valueOf(java.lang.String)")
            assertTrue(g.throws.any { it.from == inl && it.errorCode == "$P.error.ErrorCode#USER_NOT_FOUND" }, "inline 함수 안의 throw: ${g.throws.filter { it.from == inl }}")
        }

        @Test
        fun `Spring 이벤트 발행 → 리스너 연결`() {
            g.assertCall(PLACE, "$P.app.OrderPlacedListener#onPlaced($P.event.OrderPlacedEvent)", kind = "SPRING_EVENT")
            val e = g.call(PLACE, "$P.app.OrderPlacedListener#onPlaced($P.event.OrderPlacedEvent)")!!
            assertEquals("AFTER_COMMIT", e.detail?.get("phase"))
        }

        @Test
        fun `부모 클래스의 단순 getter-setter 는 제외하고 계산 getter 는 남긴다`() {
            assertTrue(g.calls.none { it.from == CANCEL && (it.to.contains("#getCreatedBy") || it.to.contains("#setCreatedBy")) },
                "상속받은 단순 접근자가 남음: ${g.calls.filter { it.from == CANCEL }.map { it.to }}")
            g.assertCall(CANCEL, "$P.domain.Order#isSystem()")
        }

        @Test
        fun `데이터 클래스 접근자와 생성 메서드는 호출 엣지에서 제외된다`() {
            assertTrue(g.calls.none { (it.to.contains("#get") && !it.to.contains("Repository")) || it.to.contains("#component") || it.to.contains("#copy") },
                "노이즈 엣지: ${g.calls.filter { it.to.contains("#get") }}")
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("오류코드")
    inner class ErrorCodes {
        private val g = graph("order-service")

        @Test
        fun `직접 생성, orElseThrow 람다, 헬퍼 경유가 모두 THROWS 로 잡힌다`() {
            val t = g.throws.map { Triple(it.from, it.errorCode.substringAfter('#'), it.via) }.toSet()
            assertTrue(Triple(PLACE, "USER_NOT_FOUND", "direct") in t, "orElseThrow { BusinessException(USER_NOT_FOUND) }")
            assertTrue(Triple(PLACE, "ORDER_LIMIT_EXCEEDED", "helper") in t, "fail(ORDER_LIMIT_EXCEEDED)")
            assertTrue(Triple(CANCEL, "ORDER_NOT_FOUND", "direct") in t, "throw BusinessException(ORDER_NOT_FOUND)")
        }

        @Test
        fun `오류코드 enum 의 코드와 메시지를 추출한다`() {
            val e = g.errorCodes.first { it.name == "ORDER_LIMIT_EXCEEDED" }
            assertEquals("O-1001", e.code)
            assertEquals("주문 한도를 초과했습니다", e.message)
        }

        @Test
        fun `오류코드 enum 의 정수 필드도 추출한다`() {
            val byName = g.errorCodes.associateBy { it.name }
            // sipush 422 / bipush -100 / iconst_m1 / iconst_3
            assertEquals(422, byName.getValue("ORDER_LIMIT_EXCEEDED").fields["status"])
            assertEquals(-100, byName.getValue("ORDER_LIMIT_EXCEEDED").fields["priority"])
            assertEquals(-1, byName.getValue("USER_NOT_FOUND").fields["priority"])
            assertEquals(3, byName.getValue("ORDER_NOT_FOUND").fields["priority"])
            // 기본값 인자를 쓴 항목 (합성 생성자 + mask): 명시한 값은 살리고, 기본값 자리는 null
            val inv = byName.getValue("INVALID_INPUT")
            assertEquals("C-0001", inv.code)
            assertEquals("입력값이 올바르지 않습니다", inv.message)
            assertEquals(null, inv.fields["status"])
        }

        @Test
        fun `예외 핸들러를 전달형과 고정형으로 분류한다`() {
            val h = g.exceptionHandlers.associateBy { it.fn.substringAfter('#').substringBefore('(') }
            assertEquals("PASS_THROUGH", h.getValue("handleBusiness").mode)
            assertEquals("FIXED", h.getValue("handleValidation").mode)
            assertEquals(listOf("$P.error.ErrorCode#INVALID_INPUT"), h.getValue("handleValidation").errorCodes)
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("서비스 간 포트")
    inner class CrossServicePorts {
        @Test
        fun `HTTP - Controller IN 과 Feign OUT 이 같은 키로 맞물린다`() {
            val feign = graph("order-service").ports.first { it.kind == "HTTP" && it.dir == "OUT" && it.client == "FEIGN" }
            assertEquals("payment-service", feign.targetService)
            assertEquals("POST", feign.method)
            assertEquals("/api/v1/payments/{*}", feign.path)

            val payment = graph("payment-service")
            assertEquals(listOf("payment-service"), payment.applications.map { it.name })
            val endpoint = payment.ports.first { it.kind == "HTTP" && it.dir == "IN" }
            assertEquals(listOf("payment-service"), endpoint.applications)
            assertEquals(feign.path, endpoint.path)
            assertEquals(feign.method, endpoint.method)

            val orders = graph("order-service").ports.filter { it.kind == "HTTP" && it.dir == "IN" }.map { "${it.method} ${it.path}" }.toSet()
            assertEquals(setOf("POST /api/v1/orders", "POST /api/v1/orders/{*}/cancel", "GET /api/v1/orders/health"), orders)
        }

        @Test
        fun `HTTP - WebClient 호출을 baseUrl 빈과 경로로 복원해 대상 서비스 Controller 와 맞물린다`() {
            val wc = graph("order-service").ports.filter { it.client == "WEBCLIENT" }.associateBy { it.fn.substringAfterLast('.') }
            val pointIn = graph("point-service").ports.filter { it.kind == "HTTP" && it.dir == "IN" }.map { "${it.method} ${it.path}" }.toSet()

            fun check(fn: String, expected: String) {
                val p = wc[fn] ?: fail("$fn 의 WebClient 포트 없음: ${wc.keys}")
                assertEquals(expected, "${p.method} ${p.path}", fn)
                assertEquals("point-service", p.targetService, "@Bean baseUrl(@Value clients.point.url) 의 호스트")
                assertEquals("EXACT", p.confidence, fn)
                assertTrue(expected in pointIn, "point-service 에 $expected 엔드포인트가 있어야 함: $pointIn")
            }
            check("PointClient#balance(long)", "GET /api/v1/points/{*}")                 // uri("/x/{userId}", userId)
            check("PointClient#use(long,long)", "POST /api/v1/points/{*}/use")           // "$userId" 문자열 템플릿
            check("PointClient#ranking()", "GET /api/v1/points/ranking")                 // uri { it.path(...) }
            check("PointClient#history(long)", "GET /api/v1/points/{*}/history")         // 래퍼 call(method, path) 경유
            assertEquals("$P.client.PointClient#call(org.springframework.http.HttpMethod,java.lang.String,java.lang.Class)", wc.getValue("PointClient#history(long)").viaFunction)
            assertTrue(wc.keys.none { it.startsWith("PointClient#call(") }, "래퍼 자체는 포트가 아니라 요약으로만 쓰인다")
            assertEquals("http://point-service:8080", wc.getValue("PointClient#balance(long)").targetUrl)

            // 게이트웨이 경유: 서비스 이름 대신 게이트웨이 호스트 + prefix 가 붙은 경로 → 서버 Linker 가 suffix 로 매칭
            val gw = wc["GatewayPointClient#balanceViaGateway(long)"] ?: fail("게이트웨이 포트 없음: ${wc.keys}")
            assertEquals("api-gateway", gw.targetService)
            assertEquals("GET /point-api/api/v1/points/{*}", "${gw.method} ${gw.path}")
            assertTrue(pointIn.any { "${gw.method} ${gw.path}".endsWith(it.substringAfter(' ')) && it.startsWith(gw.method!!) })
        }

        @Test
        fun `Kafka 발행 - 래퍼 경유(const 토픽)와 직접 발행(@Value 토픽)`() {
            val out = graph("order-service").ports.filter { it.kind == "KAFKA" && it.dir == "OUT" }
            val created = out.firstOrNull { it.topic?.value == "order.created" } ?: fail("order.created 발행 없음: $out")
            assertEquals(PLACE, created.fn, "래퍼(publish)가 아니라 실제 호출자(place)가 발행자")
            assertEquals("$P.event.OrderEventPublisher#publish(java.lang.String,java.lang.Object)", created.viaFunction)
            assertEquals("OrderCreated", created.messageType?.simpleName)
            assertEquals("EXACT", created.confidence)

            val canceled = out.firstOrNull { it.topic?.value == "order.canceled" } ?: fail("order.canceled 발행 없음: $out")
            assertEquals(CANCEL, canceled.fn)
            assertEquals("\${app.topic.order-canceled}", canceled.topic?.raw)
            assertEquals("OrderCanceled", canceled.messageType?.simpleName)
            assertTrue(out.none { it.fn.contains("OrderEventPublisher") }, "래퍼 자체는 발행자로 남지 않는다")
        }

        @Test
        fun `Kafka 수신 - 메서드 리스너, ConsumerRecord 제네릭, 클래스 레벨 KafkaHandler`() {
            val g = graph("point-service")
            val inPorts = g.ports.filter { it.kind == "KAFKA" && it.dir == "IN" }
            fun port(fnPart: String) = inPorts.firstOrNull { it.fn.contains(fnPart) } ?: fail("$fnPart 수신 포트 없음: ${inPorts.map { it.fn }}")

            port("onOrderCreated").let { assertEquals("order.created", it.topic?.value); assertEquals("point", it.group); assertEquals("OrderCreated", it.messageType?.simpleName) }
            port("onOrderCanceled").let { assertEquals("order.canceled", it.topic?.value); assertEquals("OrderCanceled", it.messageType?.simpleName) }
            port("OrderAuditConsumer#onCreated").let { assertEquals("order.created", it.topic?.value); assertEquals("point-audit", it.group); assertEquals("OrderCreated", it.messageType?.simpleName) }
            // 공통 DTO 없음: 발행 쪽과 FQN 은 다르지만 단순 이름과 필드로 매칭 가능해야 한다
            val pub = graph("order-service").ports.first { it.kind == "KAFKA" && it.topic?.value == "order.created" }.messageType!!
            val sub = port("onOrderCreated").messageType!!
            assertTrue(pub.fqn != sub.fqn)
            assertEquals(pub.simpleName, sub.simpleName)
            assertEquals(pub.fields, sub.fields)
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("소스 매핑")
    inner class SourceMapping {
        private val g = graph("order-service")

        @Test
        fun `함수 소스에 어노테이션, KDoc, 본문 전체가 들어간다`() {
            val place = g.functions.first { it.id == PLACE }
            val src = assertNotNull(place.source)
            assertTrue(src.trimStart().startsWith("/** 주문을 생성한다. */"), src)
            assertTrue(src.contains("@Transactional"))
            assertTrue(src.trimEnd().endsWith("}"))
            assertTrue(src.contains("return order.id"))
            assertEquals("주문을 생성한다.", place.kdoc)
        }

        @Test
        fun `본문 없는 인터페이스 메서드(Feign)도 소스가 들어간다`() {
            val pay = g.functions.first { it.id == "$P.client.PaymentClient#pay(long,$P.client.PayRequest)" }
            val src = assertNotNull(pay.source)
            assertTrue(src.contains("@PostMapping(\"/{orderId}\")") && src.contains("fun pay("), src)
            assertTrue(src.trimEnd().endsWith("): PayResponse"), "다음 선언까지 넘어가면 안 됨: $src")
        }

        @Test
        fun `선언된 함수는 모두 소스가 있다`() {
            val missing = g.functions.filter { it.declared && it.origin == "project" && it.source == null }.map { it.id }
            assertTrue(missing.isEmpty(), "소스 없음: $missing")
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("사내 공통 jar 와 ProducerRecord")
    inner class CommonLib {
        @Test
        fun `bootJar 안의 사내 공통 jar 를 분석해서 헬퍼 경유 오류코드를 잡는다`() {
            val g = graph("payment-service")
            val pay = "com.company.payment.PaymentService#pay(long,long)"
            val t = g.throws.firstOrNull { it.from == pay && it.errorCode == "com.company.common.CommonErrorCode#EXTERNAL_TIMEOUT" }
                ?: fail("공통 jar 헬퍼 경유 THROWS 없음: ${g.throws}")
            assertEquals("helper", t.via)
            assertEquals("com.company.common.CommonKt#failCommon(com.company.common.CommonErrorCode)", t.viaFunction)
            assertEquals("X-9001", g.errorCodes.first { it.name == "EXTERNAL_TIMEOUT" }.code)
            assertEquals("lib:common-lib.jar", g.classes.first { it.id == "com.company.common.CommonErrorCode" }.origin)
        }

        @Test
        fun `ProducerRecord 로 발행해도 토픽과 메시지 타입을 생성자 인자에서 찾는다`() {
            val out = graph("point-service").ports.filter { it.kind == "KAFKA" && it.dir == "OUT" }
            val p = out.singleOrNull() ?: fail("발행 포트가 하나여야 함: $out")
            assertEquals("com.company.point.PointService#accrue(long,long)", p.fn)
            assertEquals("point.accrued", p.topic?.value)
            assertEquals("PointAccrued", p.messageType?.simpleName)
            assertEquals("EXACT", p.confidence)
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("Spring 이 대신 부르는 것들 (인터셉터 / 필터 / Aspect / @Scheduled) 과 생성자")
    inner class SpringWired {
        private val g = graph("order-service")
        private val ctl = "$P.api.OrderController"
        private val create = "$ctl#create($P.api.CreateOrderRequest)"
        private val cancel = "$ctl#cancel(long)"
        private val health = "$ctl#health()"
        private val auth = "$P.web.AuthInterceptor#preHandle(jakarta.servlet.http.HttpServletRequest,jakarta.servlet.http.HttpServletResponse,java.lang.Object)"
        private val audit = "$P.web.AuditInterceptor#afterCompletion(jakarta.servlet.http.HttpServletRequest,jakarta.servlet.http.HttpServletResponse,java.lang.Object,java.lang.Exception)"
        private val trace = "$P.web.TraceFilter#doFilterInternal(jakarta.servlet.http.HttpServletRequest,jakarta.servlet.http.HttpServletResponse,jakarta.servlet.FilterChain)"
        private val reqId = "$P.web.RequestIdFilter#doFilterInternal(jakarta.servlet.http.HttpServletRequest,jakarta.servlet.http.HttpServletResponse,jakarta.servlet.FilterChain)"
        private val loginAdvice = "$P.web.LoginCheckAspect#check(org.aspectj.lang.ProceedingJoinPoint,$P.web.LoginCheck)"
        private val logAdvice = "$P.web.ServiceLogAspect#log()"

        @Test
        fun `인터셉터는 addPathPatterns 와 excludePathPatterns 대로 핸들러에 붙는다`() {
            g.assertWired(create, auth, "INTERCEPTOR")
            g.assertWired(cancel, auth, "INTERCEPTOR")
            assertTrue(g.wired(health, auth) == null, "health 는 excludePathPatterns 로 빠져야 함")
            g.assertWired(cancel, audit, "INTERCEPTOR")   // new AuditInterceptor() + listOf("/api/v1/orders/*/cancel")
            assertTrue(g.wired(create, audit) == null, "audit 은 cancel 경로에만")
            assertEquals("/api/**", g.wired(create, auth)!!.pattern)
        }

        @Test
        fun `인터셉터에서 던지는 오류코드가 그 API 에서 닿는다`() {
            assertTrue(g.throws.any { it.from == auth && it.errorCode == "$P.error.ErrorCode#INVALID_INPUT" }, "AuthInterceptor THROWS 없음")
        }

        @Test
        fun `필터는 컴포넌트면 전체, FilterRegistrationBean 이면 urlPatterns 대로`() {
            for (h in listOf(create, cancel, health)) {
                g.assertWired(h, reqId, "FILTER")
                g.assertWired(h, trace, "FILTER")
            }
            assertEquals("/api/*", g.wired(create, trace)!!.pattern)
        }

        @Test
        fun `Aspect 는 어노테이션 바인딩, 이름 있는 포인트컷, 부정 조합을 해석한다`() {
            g.assertWired(cancel, loginAdvice, "ASPECT")
            g.wired(cancel, loginAdvice)!!.let { assertEquals("Around", it.advice); assertEquals(null, it.pattern); assertEquals("$P.web.LoginCheckAspect", it.componentClass) }
            assertTrue(g.wired(create, loginAdvice) == null, "@LoginCheck 없는 create 에는 안 붙음")
            g.assertWired(PLACE, logAdvice, "ASPECT")
            g.assertWired(CANCEL, logAdvice, "ASPECT")
            assertTrue(g.wiring.none { it.component == logAdvice && it.target.startsWith(ctl) }, "컨트롤러는 app..*Service 가 아님")
            assertTrue(g.unresolved.none { it.kind.startsWith("POINTCUT") }, "포인트컷 미해결: ${g.unresolved}")
        }

        @Test
        fun `Scheduled 메서드는 진입점 포트가 된다`() {
            val p = g.ports.singleOrNull { it.kind == "SCHEDULED" } ?: fail("SCHEDULED 포트 없음: ${g.ports}")
            assertEquals("$P.web.OrderCleanupJob#cleanup()", p.fn)
            assertEquals("cron:0 0 * * * *", p.schedule)
        }

        @Test
        fun `생성자에서 나가는 호출과 throw 는 출력에 남지 않는다 (출발점은 모두 함수 노드)`() {
            val ids = g.functions.map { it.id }.toSet()
            assertTrue(g.calls.all { it.from in ids && it.to in ids }, "함수 목록에 없는 출발/도착: ${g.calls.filter { it.from !in ids || it.to !in ids }}")
            assertTrue(g.throws.all { it.from in ids }, "${g.throws.filter { it.from !in ids }}")
            assertTrue(g.functions.none { it.name == "<init>" })
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("멀티모듈 레포: @SpringBootApplication 마다 앱, 공통 모듈 함수는 노드 하나")
    inner class MultiApp {
        private val g = graph("shop")
        private val core = "com.company.shop.core"
        private val cancel = "$core.ShopService#cancel(long)"
        private val send = "$core.Notifier#send(long)"

        private fun apps(from: String, to: String) = g.calls.firstOrNull { it.from == from && it.to == to }?.applications
            ?: fail("호출 없음 $from -> $to: ${g.calls}")

        @Test
        fun `앱 2개와 각 앱이 포함하는 모듈을 bootJar 로 찾는다`() {
            assertEquals(listOf("shop-admin", "shop-api", "shop-batch"), g.applications.map { it.name })
            val api = g.applications.first { it.name == "shop-api" }
            assertEquals("com.company.shop.api.ShopApiApplication", api.mainClass)
            assertEquals("shop-api", api.module)
            assertEquals(listOf("shop-api", "shop-core"), api.modules)
            assertEquals(listOf("shop-batch", "shop-core"), g.applications.first { it.name == "shop-batch" }.modules)
            assertEquals("shop", g.project)
        }

        @Test
        fun `공통 모듈 함수는 노드 하나, 여러 앱의 호출이 거기로 모인다`() {
            assertEquals(1, g.functions.count { it.id == cancel })
            assertEquals("shop-core", g.functions.first { it.id == cancel }.module)
            assertEquals(listOf("shop-api"), apps("com.company.shop.api.ShopController#cancel(long)", cancel))
            assertEquals(listOf("shop-batch"), apps("com.company.shop.batch.CleanupJob#cleanup()", cancel))
            assertEquals(listOf("shop-admin", "shop-api", "shop-batch"), apps(cancel, send))
            assertEquals(listOf("shop-admin", "shop-api", "shop-batch"), g.throws.single { it.from == cancel }.applications)
        }

        @Test
        fun `앱 이름은 자기 모듈 yml 에서만 읽고, 겹치면 모듈 이름으로 구분한다`() {
            val byName = g.applications.associateBy { it.name }
            // admin 은 자기 yml 에 이름이 없음 → 공통 모듈 yml 의 shop-common 을 빌려 쓰지 않고 모듈 이름
            assertEquals(null, byName.getValue("shop-admin").serviceName)
            assertTrue(g.applications.none { it.name == "shop-common" })
            // batch 가 api 와 같은 spring.application.name → 둘 다 모듈 이름으로, 원래 이름은 serviceName 에
            assertEquals("shop-api", byName.getValue("shop-api").serviceName)
            assertEquals("shop-api", byName.getValue("shop-batch").serviceName)
        }

        @Test
        fun `구현체는 앱마다 다르게 붙는다`() {
            val byImpl = g.overrides.filter { it.iface == send }.associate { it.impl.substringAfterLast('.') to it.applications }
            assertEquals(mapOf("SmsNotifier#send(long)" to listOf("shop-api"), "NoopNotifier#send(long)" to listOf("shop-batch")), byImpl)
        }

        @Test
        fun `진입점은 자기 앱에만, 설정값은 자기 앱 yml 로 푼다`() {
            val http = g.ports.filter { it.kind == "HTTP" }
            assertEquals(listOf("shop-api"), http.single { it.path!!.startsWith("/api/shop/") }.applications)
            assertEquals(listOf("shop-admin"), http.single { it.path!!.startsWith("/admin/") }.applications)
            val job = g.ports.single { it.kind == "SCHEDULED" }
            assertEquals(listOf("shop-batch"), job.applications)
            assertEquals("fixedDelay:60000", job.schedule)
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("출력이 schema/graph.schema.json 을 지킨다")
    inner class Schema {
        private val schema = com.networknt.schema.JsonSchemaFactory.getInstance(com.networknt.schema.SpecVersion.VersionFlag.V202012)
            .getSchema(File(fixtures.parentFile, "schema/graph.schema.json").toURI())
        private val mapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()

        @Test
        fun `모든 픽스처 출력이 스키마를 통과하고 null 필드도 빠짐없이 나온다`() {
            for (s in listOf("order-service", "payment-service", "point-service", "shop")) {
                val errors = schema.validate(mapper.valueToTree<com.fasterxml.jackson.databind.JsonNode>(graph(s)))
                assertTrue(errors.isEmpty(), "$s 스키마 위반:\n" + errors.take(20).joinToString("\n"))
            }
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("QueryDSL (kapt Q클래스) → entityAccess")
    inner class Querydsl {
        private val g = graph("order-service")
        private val q = "$P.domain.OrderQueryRepository"
        private fun acc(fn: String) = g.entityAccess.filter { it.from == "$q#$fn" && it.via == "QUERYDSL" }
            .map { "${it.entity!!.substringAfterLast('.')} ${it.mode} ${it.method}" }.toSet()

        @Test
        fun `Q클래스를 쓰는 함수는 그 엔티티 READ`() {
            assertEquals(setOf("Order READ null"), acc("findBig(long)"))
        }

        @Test
        fun `별칭 인스턴스와 조인은 엔티티마다 READ`() {
            assertEquals(setOf("Order READ null", "User READ null"), acc("findWithUser(java.lang.String)"))
        }

        @Test
        fun `update 대상 엔티티는 WRITE`() {
            assertEquals(setOf("Order WRITE update"), acc("cancelAll(long)"))
        }

        @Test
        fun `Q클래스 자체는 노드로 나오지 않는다`() {
            assertTrue(g.classes.none { it.id.substringAfterLast('.').let { n -> n.startsWith("Q") && n.length > 1 && n[1].isUpperCase() } }, "${g.classes.map { it.id }}")
            assertTrue(g.entityAccess.filter { it.via == "QUERYDSL" }.all { it.repository == null })
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("사내 공통 jar 함수 거르기 (--lib-functions)")
    inner class LibFunctions {
        private val pay = "com.company.payment.PaymentService#pay(long,long)"
        private val ext = "com.company.common.HttpServletExtensionsKt"
        private fun libFns(mode: kci.output.LibMode) =
            runIndex(File(fixtures, "payment-service"), listOf("com/company/"), libMode = mode).first
                .functions.filter { it.origin.startsWith("lib:") }.map { it.id.substringAfter("com.company.common.") }.toSet()

        @Test
        fun `meaningful - 오류코드에 닿는 공통 함수만 남고 유틸과 안 쓰는 함수는 빠진다`() {
            val g = graph("payment-service")   // 기본값 = meaningful
            val lib = g.functions.filter { it.origin.startsWith("lib:") }.map { it.id }.toSet()
            assertEquals(setOf("com.company.common.CommonKt#failCommon(com.company.common.CommonErrorCode)", "$ext#requireAmount(long)",
                "com.company.common.PaymentHook#onPaid(long)"), lib)
            assertTrue(g.calls.any { it.from == pay && it.to == "$ext#requireAmount(long)" })
            assertTrue(g.calls.none { it.to.contains("maskCard") }, "유틸 호출 엣지도 빠져야 함")
            assertTrue(g.throws.any { it.from == "$ext#requireAmount(long)" && it.errorCode.endsWith("#EXTERNAL_TIMEOUT") })
        }

        @Test
        fun `meaningful - 공통 인터페이스를 거쳐 앱 구현체로 가는 흐름은 끊지 않는다`() {
            val g = graph("payment-service")
            val hook = "com.company.common.PaymentHook#onPaid(long)"
            g.assertCall(pay, hook)
            assertTrue(g.overrides.any { it.iface == hook && it.impl == "com.company.payment.PaymentAuditHook#onPaid(long)" }, "${g.overrides}")
        }

        @Test
        fun `used 는 불리는 유틸까지, all 은 안 쓰는 함수까지`() {
            val used = libFns(kci.output.LibMode.USED)
            assertTrue("HttpServletExtensionsKt#maskCard(java.lang.String)" in used, "$used")
            assertTrue(used.none { it.contains("unusedCommonHelper") })
            assertTrue(libFns(kci.output.LibMode.ALL).any { it.contains("unusedCommonHelper") })
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("Kafka 리스너 변형 · 함수 타입 invoke")
    inner class KafkaVariants {
        private val g by lazy { graph("point-service") }
        private val onPaid = "com.company.point.OrderPaidConsumer#onPaid(com.company.point.OrderCreated)"

        @Test
        fun `사내 합성 어노테이션 + SpEL 로 감싼 토픽도 IN 포트가 된다`() {
            val p = g.ports.singleOrNull { it.fn == onPaid && it.kind == "KAFKA" } ?: fail("IN 포트 없음: ${g.ports.filter { it.kind == "KAFKA" }}")
            assertEquals("order.paid", p.topic?.value)
            assertEquals("point-paid", p.group)
            assertEquals("OrderCreated", p.messageType?.simpleName)
        }

        @Test
        fun `함수 타입으로 주입받은 빈의 invoke 를 구현 클래스로 잇는다`() {
            g.assertCall(onPaid, "com.company.point.PointCalculator#invoke(long)")
        }
    }

    @Nested
    @TestInstance(TestInstance.Lifecycle.PER_CLASS)
    @DisplayName("토픽이 @ConfigurationProperties + @PropertySource(yml) 에 있을 때")
    inner class KafkaTopicFromProperties {
        private val g by lazy { graph("order-service") }
        private fun topicOf(fn: String) = g.ports.singleOrNull { it.kind == "KAFKA" && it.dir == "OUT" && it.fn == fn }
            ?: fail("OUT 포트 없음 $fn: ${g.ports.filter { it.kind == "KAFKA" }.map { it.fn }}")

        @Test
        fun `send(props·x, key, value) 의 토픽을 별도 yml 에서 푼다`() {
            val p = topicOf("com.company.order.event.OrderPaidProducer#paid(com.company.order.event.OrderPaid)")
            assertEquals("order.paid", p.topic?.value)
            assertEquals("\${kafka.topic.order-paid}", p.topic?.raw)
        }

        @Test
        fun `중첩 프로퍼티 클래스도 prefix 를 이어붙인다`() {
            val p = topicOf("com.company.order.event.OrderPaidProducer#retry(com.company.order.event.OrderPaid)")
            assertEquals("order.retry", p.topic?.value)
        }
    }
}
