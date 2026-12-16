package com.company.shop.batch

import com.company.shop.core.Notifier
import com.company.shop.core.ShopService
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.scheduling.annotation.Scheduled
import org.springframework.stereotype.Component

@SpringBootApplication(scanBasePackages = ["com.company.shop"])
class ShopBatchApplication

fun main(args: Array<String>) { runApplication<ShopBatchApplication>(*args) }

@Component
class CleanupJob(private val shopService: ShopService) {
    @Scheduled(fixedDelayString = "\${shop.cleanup.delay}")
    fun cleanup() = shopService.cancel(-1)
}

@Component
class NoopNotifier : Notifier {
    override fun send(orderId: Long) {}
}
