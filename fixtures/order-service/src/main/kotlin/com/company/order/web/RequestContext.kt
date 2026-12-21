package com.company.order.web

import com.company.order.error.BusinessException
import com.company.order.error.ErrorCode

/** reified inline 함수: 바이트코드에서는 ACC_SYNTHETIC 이지만 함수 노드로 남아야 하고, 안의 throw 도 잡혀야 한다. */
object RequestContext {
    val store = mutableMapOf<String, Any>()

    inline fun <reified T> valueOf(key: String): T =
        store[key] as? T
            ?: throw BusinessException(ErrorCode.USER_NOT_FOUND)
}

/** 같은 이름의 다른 함수: inline 호출 복원이 이름만 보고 여기로 잘못 잇지 않아야 한다. */
object LegacyContext {
    fun valueOf(key: String): String = key
}
