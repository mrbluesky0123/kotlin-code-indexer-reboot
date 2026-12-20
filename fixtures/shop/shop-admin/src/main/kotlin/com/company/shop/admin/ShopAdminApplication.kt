package com.company.shop.admin

import com.company.shop.core.ShopService
import org.springframework.boot.autoconfigure.SpringBootApplication
import org.springframework.boot.runApplication
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RestController

/** 자기 yml 에 spring.application.name 이 없는 앱: 공통 모듈(shop-core) yml 의 이름을 빌려 쓰면 안 된다 → 모듈 이름 shop-admin */
@SpringBootApplication(scanBasePackages = ["com.company.shop"])
class ShopAdminApplication

fun main(args: Array<String>) { runApplication<ShopAdminApplication>(*args) }

@RestController
class AdminController(private val shopService: ShopService) {
    @PostMapping("/admin/shop/cancel")
    fun forceCancel() = shopService.cancel(1)
}
