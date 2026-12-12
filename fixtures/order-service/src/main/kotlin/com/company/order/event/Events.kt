package com.company.order.event

object Topics {
    const val ORDER_CREATED = "order.created"
}

data class OrderCreated(val orderId: Long, val userId: Long, val amount: Long)
data class OrderCanceled(val orderId: Long, val reason: String)

/** 서비스 내부 Spring 이벤트 */
data class OrderPlacedEvent(val orderId: Long)
