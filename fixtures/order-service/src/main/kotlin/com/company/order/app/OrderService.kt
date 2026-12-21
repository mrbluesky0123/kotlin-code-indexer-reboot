package com.company.order.app

import com.company.order.web.LegacyContext
import com.company.order.web.RequestContext
import com.company.order.client.PayRequest
import com.company.order.client.PaymentClient
import com.company.order.domain.Order
import com.company.order.domain.OrderRepository
import com.company.order.domain.UserRepository
import com.company.order.error.BusinessException
import com.company.order.error.ErrorCode
import com.company.order.error.fail
import com.company.order.event.OrderCanceled
import com.company.order.event.OrderCreated
import com.company.order.event.OrderEventPublisher
import com.company.order.event.OrderPlacedEvent
import com.company.order.event.Topics
import com.company.order.payment.PaymentGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import org.springframework.beans.factory.annotation.Value
import org.springframework.context.ApplicationEventPublisher
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

@Service
class OrderService(
    private val orderRepository: OrderRepository,
    private val userRepository: UserRepository,
    private val paymentClient: PaymentClient,
    private val paymentGateway: PaymentGateway,
    private val eventPublisher: OrderEventPublisher,
    private val kafkaTemplate: KafkaTemplate<String, Any>,
    private val springEvents: ApplicationEventPublisher,
    @Value("\${app.topic.order-canceled}") private val orderCanceledTopic: String,
) {
    /** 주문을 생성한다. */
    @Transactional
    fun place(userId: Long, amount: Long, count: Int = 1): Long {
        val user = userRepository.findById(userId).orElseThrow { BusinessException(ErrorCode.USER_NOT_FOUND) }
        if (count > 10) fail(ErrorCode.ORDER_LIMIT_EXCEEDED)
        if (!paymentGateway.authorize(user.id, amount)) fail(ErrorCode.ORDER_LIMIT_EXCEEDED)

        val order = orderRepository.save(Order(id = System.nanoTime(), userId = user.id, amount = amount))
        paymentClient.pay(order.id, PayRequest(amount))

        // 래퍼 경유 발행 (토픽 = const val)
        eventPublisher.publish(Topics.ORDER_CREATED, OrderCreated(order.id, user.id, amount))
        // 서비스 내부 Spring 이벤트
        springEvents.publishEvent(OrderPlacedEvent(order.id))
        return order.id
    }

    @Transactional
    fun cancel(orderId: Long, reason: String) {
        val order = orderRepository.findById(orderId).orElse(null) ?: throw BusinessException(ErrorCode.ORDER_NOT_FOUND)
        if (order.isSystem) order.createdBy = "user"   // 상속받은 단순 getter/setter 는 제외, 계산 getter(isSystem)는 유지
        order.status = "CANCELED"
        // KafkaTemplate 직접 발행 (토픽 = @Value 설정값)
        kafkaTemplate.send(orderCanceledTopic, order.id.toString(), OrderCanceled(order.id, reason))
    }

    /** suspend 함수 + 코루틴 람다 정규화 확인용 */
    fun currentUser(): Long = RequestContext.valueOf<Long>("userId") + LegacyContext.valueOf("x").length

    suspend fun warmUp(userId: Long) {
        userRepository.findById(userId)
        CoroutineScope(Dispatchers.IO).launch { orderRepository.count() }
    }
}
