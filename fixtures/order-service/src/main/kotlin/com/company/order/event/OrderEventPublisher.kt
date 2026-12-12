package com.company.order.event

import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Component

/** 회사에서 흔한 KafkaTemplate 래퍼: 실제 발행 지점은 publish() 를 부른 쪽으로 기록돼야 한다. */
@Component
class OrderEventPublisher(private val kafkaTemplate: KafkaTemplate<String, Any>) {
    fun publish(topic: String, event: Any) {
        kafkaTemplate.send(topic, event)
    }
}
