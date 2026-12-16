package com.company.shop.core

import org.springframework.stereotype.Service

enum class ShopError(val code: String, val message: String) {
    BAD_ID("S-0001", "잘못된 주문 번호"),
}

class ShopException(val error: ShopError) : RuntimeException(error.message)

/** 구현체는 앱마다 다르다: api = SmsNotifier, batch = NoopNotifier */
interface Notifier { fun send(orderId: Long) }

@Service
class ShopService(private val notifier: Notifier) {
    fun cancel(orderId: Long) {
        if (orderId < 0) throw ShopException(ShopError.BAD_ID)
        notifier.send(orderId)
    }
}
