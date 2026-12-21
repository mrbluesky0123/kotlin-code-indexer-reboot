package com.company.common

enum class CommonErrorCode(val code: String, val message: String) {
    EXTERNAL_TIMEOUT("X-9001", "외부 연동 시간 초과"),
}

class CommonException(val errorCode: CommonErrorCode) : RuntimeException(errorCode.message)

/** 공통 헬퍼: 라이브러리 안에서 throw 한다 → 서비스 쪽 호출자에 THROWS 가 붙어야 한다 */
fun failCommon(code: CommonErrorCode): Nothing = throw CommonException(code)

/** 공통 모듈이 정의하고 각 서비스가 구현하는 확장 지점. 구현체가 오류·외부호출·DB 에 안 닿아도 호출 흐름은 이어져야 한다. */
interface PaymentHook {
    fun onPaid(orderId: Long)
}
