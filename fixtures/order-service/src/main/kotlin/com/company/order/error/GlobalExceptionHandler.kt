package com.company.order.error

import org.springframework.http.ResponseEntity
import org.springframework.web.bind.MethodArgumentNotValidException
import org.springframework.web.bind.annotation.ExceptionHandler
import org.springframework.web.bind.annotation.RestControllerAdvice

data class ErrorResponse(val code: String, val message: String) {
    companion object {
        fun of(errorCode: ErrorCode) = ErrorResponse(errorCode.code, errorCode.message)
    }
}

@RestControllerAdvice
class GlobalExceptionHandler {
    /** 전달형: 예외에 담긴 코드를 그대로 응답 */
    @ExceptionHandler(BusinessException::class)
    fun handleBusiness(e: BusinessException): ResponseEntity<ErrorResponse> =
        ResponseEntity.badRequest().body(ErrorResponse.of(e.errorCode))

    /** 고정형: 핸들러가 코드를 직접 정함 */
    @ExceptionHandler(MethodArgumentNotValidException::class)
    fun handleValidation(e: MethodArgumentNotValidException): ResponseEntity<ErrorResponse> =
        ResponseEntity.badRequest().body(ErrorResponse.of(ErrorCode.INVALID_INPUT))
}
