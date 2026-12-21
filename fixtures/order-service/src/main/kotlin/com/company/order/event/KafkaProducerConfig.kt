package com.company.order.event

import org.springframework.beans.factory.config.YamlPropertiesFactoryBean
import org.springframework.boot.context.properties.ConfigurationProperties
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.annotation.Configuration
import org.springframework.context.annotation.PropertySource
import org.springframework.core.env.PropertiesPropertySource
import org.springframework.core.io.support.EncodedResource
import org.springframework.core.io.support.PropertySourceFactory
import org.springframework.kafka.core.KafkaTemplate
import org.springframework.stereotype.Component

/** 토픽 이름을 별도 yml(@PropertySource) + @ConfigurationProperties 로 관리하는 흔한 구조 */
@ConfigurationProperties(prefix = "kafka.topic")
class KafkaTopicProperties {
    lateinit var orderPaid: String
    var retry: Retry = Retry()

    class Retry {
        lateinit var orderRetry: String
    }
}

class YamlPropertySourceFactory : PropertySourceFactory {
    override fun createPropertySource(name: String?, resource: EncodedResource): org.springframework.core.env.PropertySource<*> {
        val props = YamlPropertiesFactoryBean().apply { setResources(resource.resource) }.getObject()!!
        return PropertiesPropertySource(name ?: resource.resource.filename!!, props)
    }
}

@Configuration
@EnableConfigurationProperties(KafkaTopicProperties::class)
@PropertySource(value = ["classpath:kafka/kafka-topic.yml"], factory = YamlPropertySourceFactory::class)
class KafkaProducerConfig

data class OrderPaid(val orderId: Long, val userId: Long, val amount: Long)

@Component
class OrderPaidProducer(
    private val kafkaTemplate: KafkaTemplate<String, Any>,
    private val topics: KafkaTopicProperties,
) {
    fun paid(e: OrderPaid) {
        kafkaTemplate.send(topics.orderPaid, e.orderId.toString(), e)
    }

    fun retry(e: OrderPaid) {
        kafkaTemplate.send(topics.retry.orderRetry, e.orderId.toString(), e)
    }
}
