package com.company.order.error

/** status/priority: 정수 필드 (bipush/sipush/iconst 로 컴파일되는 값) 도 추출돼야 한다 */
enum class ErrorCode(val code: String, val message: String, val status: Int = 400, val priority: Int = 0) {
    USER_NOT_FOUND("U-2001", "유저를 찾을 수 없습니다", 404, -1),
    ORDER_LIMIT_EXCEEDED("O-1001", "주문 한도를 초과했습니다", 422, -100),
    ORDER_NOT_FOUND("O-1002", "주문을 찾을 수 없습니다", 404, 3),
    INVALID_INPUT("C-0001", "입력값이 올바르지 않습니다"),
}

class BusinessException(val errorCode: ErrorCode) : RuntimeException(errorCode.message)

/** 헬퍼 경유 throw: 호출자 쪽에 THROWS 가 붙어야 한다. */
fun fail(code: ErrorCode): Nothing = throw BusinessException(code)
