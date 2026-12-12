package com.company.order.payment

import org.springframework.context.annotation.Primary
import org.springframework.stereotype.Component

interface PaymentGateway {
    fun authorize(orderId: Long, amount: Long): Boolean
}

@Primary
@Component
class TossGateway : PaymentGateway {
    override fun authorize(orderId: Long, amount: Long): Boolean = amount < 1_000_000
}

@Component
class KakaoGateway : PaymentGateway {
    override fun authorize(orderId: Long, amount: Long): Boolean = true
}
