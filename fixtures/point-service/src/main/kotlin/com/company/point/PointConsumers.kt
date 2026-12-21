package com.company.point

import org.apache.kafka.clients.consumer.ConsumerRecord
import org.apache.kafka.clients.producer.ProducerRecord
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.kafka.annotation.KafkaHandler
import org.springframework.kafka.annotation.KafkaListener
import org.springframework.stereotype.Component
import org.springframework.stereotype.Service

/** 공통 DTO 없음: order-service 의 이벤트를 각자 복사해서 정의 (패키지가 다름) */
data class OrderCreated(val orderId: Long, val userId: Long, val amount: Long)
data class OrderCanceled(val orderId: Long, val reason: String)

data class PointAccrued(val userId: Long, val point: Long)

@Service
class PointService(private val kafkaTemplate: KafkaTemplate<String, Any>) {
    fun accrue(userId: Long, amount: Long) {
        // ProducerRecord 로 발행 (토픽은 생성자 인자)
        kafkaTemplate.send(ProducerRecord("point.accrued", userId.toString(), PointAccrued(userId, amount)))
    }
    fun revoke(orderId: Long) {}
}

/** 메서드 레벨 리스너 (리터럴 토픽, 객체 파라미터) */
@Component
class OrderCreatedConsumer(private val pointService: PointService) {
    @KafkaListener(topics = ["order.created"], groupId = "point")
    fun onOrderCreated(event: OrderCreated) {
        pointService.accrue(event.userId, event.amount / 100)
    }
}

/** 메서드 레벨 리스너 (설정값 토픽, ConsumerRecord 제네릭) */
@Component
class OrderCanceledConsumer(private val pointService: PointService) {
    @KafkaListener(topics = ["\${app.topic.order-canceled}"], groupId = "point")
    fun onOrderCanceled(record: ConsumerRecord<String, OrderCanceled>) {
        pointService.revoke(record.value().orderId)
    }
}

/** 클래스 레벨 리스너 + @KafkaHandler (타입별 분기) */
@Component
@KafkaListener(topics = ["order.created"], groupId = "point-audit")
class OrderAuditConsumer {
    @KafkaHandler
    fun onCreated(event: OrderCreated) {}

    @KafkaHandler(isDefault = true)
    fun onUnknown(payload: Any) {}
}

/** 사내 합성 어노테이션: @KafkaListener 를 메타로 달고 topics/groupId 를 넘긴다. */
@Target(AnnotationTarget.FUNCTION)
@Retention(AnnotationRetention.RUNTIME)
@KafkaListener
annotation class PointListener(
    @get:org.springframework.core.annotation.AliasFor(annotation = KafkaListener::class, attribute = "topics") val topics: Array<String> = [],
    @get:org.springframework.core.annotation.AliasFor(annotation = KafkaListener::class, attribute = "groupId") val groupId: String = "",
)

/** operator invoke 를 가진 빈을 함수 타입으로 주입받아 호출한다. */
@Component
class PointCalculator : (Long) -> Long {
    override fun invoke(amount: Long): Long = amount / 100
}

@Component
class OrderPaidConsumer(private val calc: (Long) -> Long, private val pointService: PointService) {
    @PointListener(topics = ["#{'\${app.topic.order-paid:order.paid}'}"], groupId = "point-paid")
    fun onPaid(event: OrderCreated) {
        pointService.accrue(event.userId, calc(event.amount))
    }
}
