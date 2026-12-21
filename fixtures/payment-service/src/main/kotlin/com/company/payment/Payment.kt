package com.company.payment

import com.company.common.CommonErrorCode
import com.company.common.PaymentHook
import com.company.common.failCommon
import com.company.common.maskCard
import com.company.common.requireAmount
import org.springframework.stereotype.Service
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

enum class PaymentErrorCode(val code: String, val message: String) {
    PAYMENT_DECLINED("P-3001", "결제가 거절되었습니다"),
}

class PaymentException(val errorCode: PaymentErrorCode) : RuntimeException(errorCode.message)

data class PayRequest(val amount: Long)
data class PayResponse(val paymentId: String)

@RestController
@RequestMapping("/api/v1/payments")
class PaymentController(private val paymentService: PaymentService) {
    @PostMapping("/{orderId}")
    fun pay(@PathVariable orderId: Long, @RequestBody req: PayRequest): PayResponse = paymentService.pay(orderId, req.amount)
}

@Service
class PaymentAuditHook : PaymentHook {
    override fun onPaid(orderId: Long) { println("paid $orderId") }
}

@Service
class PaymentService(private val hook: PaymentHook) {
    fun pay(orderId: Long, amount: Long): PayResponse {
        requireAmount(amount)
        hook.onPaid(orderId)
        println("card ${"1234567812345678".maskCard()}")
        if (amount > 5_000_000) throw PaymentException(PaymentErrorCode.PAYMENT_DECLINED)
        if (!pgAvailable()) failCommon(CommonErrorCode.EXTERNAL_TIMEOUT)
        return PayResponse("pay-$orderId")
    }

    fun pgAvailable(): Boolean = true
}
