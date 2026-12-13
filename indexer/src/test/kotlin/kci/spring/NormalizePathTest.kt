package kci.spring

import kotlin.test.Test
import kotlin.test.assertEquals

class NormalizePathTest {
    @Test
    fun `경로 변수와 와일드카드 세그먼트를 같은 형태로 맞춘다`() {
        assertEquals("/api/v1/orders/{*}/cancel", normalizePath("/api/v1/orders", "/{orderId}/cancel"))
        assertEquals("/owners/{*}/pets/{*}/visits/new", normalizePath("/owners/*/pets/{petId}/visits/new"))
        assertEquals("/payments/{*}", normalizePath("payments/", "/{id}/"))
        assertEquals("/", normalizePath(null, ""))
        assertEquals("/ctx/api", normalizePath("/ctx", "", "api"))
    }
}
