package com.company.order.app

import com.company.order.domain.OrderRepository
import com.company.order.event.OrderPlacedEvent
import org.springframework.stereotype.Component
import org.springframework.transaction.event.TransactionPhase
import org.springframework.transaction.event.TransactionalEventListener

@Component
class OrderPlacedListener(private val orderRepository: OrderRepository) {
    @TransactionalEventListener(phase = TransactionPhase.AFTER_COMMIT)
    fun onPlaced(event: OrderPlacedEvent) {
        orderRepository.findById(event.orderId)
    }
}
