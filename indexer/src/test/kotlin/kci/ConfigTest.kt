package kci

import kci.input.Config
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class ConfigTest {
    private val yml = mapOf(
        "app.topic.order-created" to "\${ORDER_CREATED_TOPIC:order.created.v1}",
        "app.topic.paid" to "order.paid",
    )

    @Test
    fun `yml 기본값과 중첩 플레이스홀더`() {
        val c = Config(yml)
        assertEquals("order.created.v1", c.resolve("\${app.topic.order-created}"))
        assertEquals("x", c.resolve("\${NOPE:\${ALSO_NOPE:x}}"))
        assertNull(c.resolve("\${ORDER_PAID_TOPIC}"))
        assertEquals(listOf("ORDER_PAID_TOPIC"), c.missingKeys("\${ORDER_PAID_TOPIC}"))
    }

    @Test
    fun `--props 값이 yml 보다 우선하고 환경변수 이름으로도 찾는다`() {
        val c = Config(yml, mapOf("ORDER_CREATED_TOPIC" to "prod.created", "APP_TOPIC_PAID" to "prod.paid", "ORDER_PAID_TOPIC" to "p2"))
        assertEquals("prod.created", c.resolve("\${app.topic.order-created}"))
        assertEquals("prod.paid", c.resolve("\${app.topic.paid}"))
        assertEquals("p2", c.resolve("\${ORDER_PAID_TOPIC}"))
    }

    @Test
    fun `활성 프로필 파일이 기본 yml 을 덮고, 다른 프로필은 빈 키만 채운다`(@org.junit.jupiter.api.io.TempDir dir: java.io.File) {
        java.io.File(dir, "application.yml").writeText("t:\n  a: base\n  b: base\n")
        java.io.File(dir, "application-prod.yml").writeText("t:\n  a: prod\n")
        java.io.File(dir, "application-dev.yml").writeText("t:\n  a: dev\n  c: dev\n")
        java.io.File(dir, "application-multi.yml").writeText("t:\n  d: x\n---\nspring:\n  config:\n    activate:\n      on-profile: prod\nt:\n  b: prod-doc\n")
        val files = dir.listFiles()!!.toList()
        val prod = Config.load(files, profiles = listOf("prod"))
        assertEquals("prod", prod.resolve("\${t.a}"))
        assertEquals("prod-doc", prod.resolve("\${t.b}"))
        assertEquals("dev", prod.resolve("\${t.c}"))
        assertEquals("kafka-prod.yml", prod.resolve("kafka-\${spring.profiles.active}.yml"))
        val dev = Config.load(files, profiles = listOf("dev"))
        assertEquals("dev", dev.resolve("\${t.a}"))
        assertEquals("base", dev.resolve("\${t.b}"))
    }
}
