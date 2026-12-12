package com.company.order.client

import org.springframework.cloud.openfeign.FeignClient
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody

data class PayRequest(val amount: Long)
data class PayResponse(val paymentId: String)

@FeignClient(name = "payment-service", path = "/api/v1/payments")
interface PaymentClient {
    @PostMapping("/{orderId}")
    fun pay(@PathVariable orderId: Long, @RequestBody req: PayRequest): PayResponse
}
