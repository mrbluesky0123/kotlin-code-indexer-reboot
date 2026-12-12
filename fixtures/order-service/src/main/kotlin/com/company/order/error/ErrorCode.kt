package com.company.order.error

enum class ErrorCode(val code: String, val message: String) {
    USER_NOT_FOUND("U-2001", "유저를 찾을 수 없습니다"),
    ORDER_LIMIT_EXCEEDED("O-1001", "주문 한도를 초과했습니다"),
    ORDER_NOT_FOUND("O-1002", "주문을 찾을 수 없습니다"),
    INVALID_INPUT("C-0001", "입력값이 올바르지 않습니다"),
}

class BusinessException(val errorCode: ErrorCode) : RuntimeException(errorCode.message)

/** 헬퍼 경유 throw: 호출자 쪽에 THROWS 가 붙어야 한다. */
fun fail(code: ErrorCode): Nothing = throw BusinessException(code)
