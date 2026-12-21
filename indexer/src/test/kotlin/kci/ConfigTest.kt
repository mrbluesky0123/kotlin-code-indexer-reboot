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
}
