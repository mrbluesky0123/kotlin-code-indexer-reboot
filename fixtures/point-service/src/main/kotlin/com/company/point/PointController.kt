package com.company.point

import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

data class PointBalance(val userId: Long, val balance: Long)
data class UsePointRequest(val amount: Long)

@RestController
@RequestMapping("/api/v1/points")
class PointController {
    @GetMapping("/{userId}")
    fun balance(@PathVariable userId: Long) = PointBalance(userId, 0)

    @PostMapping("/{userId}/use")
    fun use(@PathVariable userId: Long, @RequestBody req: UsePointRequest) = Unit

    @GetMapping("/{userId}/history")
    fun history(@PathVariable userId: Long): List<Long> = emptyList()

    @GetMapping("/ranking")
    fun ranking(): List<Long> = emptyList()
}
