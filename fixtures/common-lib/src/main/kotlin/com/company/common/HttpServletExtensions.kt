package com.company.common

/** 공통 유틸 (오류코드·외부 호출·DB 어디에도 안 닿음): 서비스가 불러도 노드로 남기지 않는다 (--lib-functions meaningful) */
fun String.maskCard(): String = mask(this, 4)

private fun mask(s: String, keep: Int): String = "*".repeat((s.length - keep).coerceAtLeast(0)) + s.takeLast(keep)

/** 공통 검증: 안에서 failCommon 으로 오류코드를 던진다 → 남긴다 */
fun requireAmount(amount: Long) {
    if (amount <= 0) failCommon(CommonErrorCode.EXTERNAL_TIMEOUT)
}

/** 아무도 안 부르는 공통 함수 → 남기지 않는다 */
fun unusedCommonHelper(x: Int): Int = x * 2
