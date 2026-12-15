package com.company.order.api

import com.company.order.app.OrderService
import com.company.order.web.LoginCheck
import com.company.order.web.Money
import org.springframework.web.bind.annotation.GetMapping
import jakarta.validation.Valid
import jakarta.validation.constraints.Positive
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class CreateOrderRequest(@field:Positive val userId: Long, @field:Positive val amount: Long, val count: Int = 1)

@RestController
@RequestMapping("/api/v1/orders")
class OrderController(private val orderService: OrderService) {
    @PostMapping
    fun create(@Valid @RequestBody req: CreateOrderRequest): Long = orderService.place(req.userId, req.amount, req.count)

    @LoginCheck
    @PostMapping("/{orderId}/cancel")
    fun cancel(@PathVariable orderId: Long) = orderService.cancel(orderId, "user")

    @GetMapping("/health")
    fun health(): Long = Money(0).amount
}
