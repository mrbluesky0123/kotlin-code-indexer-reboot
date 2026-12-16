package com.company.shop.api

import com.company.shop.core.Notifier
import com.company.shop.core.ShopService
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.stereotype.Component
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

@SpringBootApplication(scanBasePackages = ["com.company.shop"])
class ShopApiApplication

fun main(args: Array<String>) { runApplication<ShopApiApplication>(*args) }

@RestController
class ShopController(private val shopService: ShopService) {
    @PostMapping("/api/shop/{orderId}/cancel")
    fun cancel(@PathVariable orderId: Long) = shopService.cancel(orderId)
}

@Component
class SmsNotifier : Notifier {
    override fun send(orderId: Long) { println("sms $orderId") }
}
