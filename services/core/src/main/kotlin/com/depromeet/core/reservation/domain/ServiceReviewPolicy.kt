package com.depromeet.core.reservation.domain

import com.depromeet.core.global.text.VisibleText

/** 서비스 평가 입력 규칙 (정책 EVL-04, docs/design/service-review.md) */
object ServiceReviewPolicy {
    const val COMMENT_MAX = 100

    /** 한 줄 평은 한 줄이라 줄바꿈도 막는다. 비어 있거나 공백뿐인 값은 호출하는 쪽이 null로 바꾼 뒤라 여기 오지 않는다 */
    fun isValidComment(raw: String): Boolean =
        !VisibleText.hasControlChar(raw) && raw.none { it in LINE_SEPARATORS } && VisibleText.fits(raw, COMMENT_MAX)

    /** 제어 문자가 아니어서 따로 막는 유니코드 줄·문단 구분자 */
    private const val LINE_SEPARATORS = "\u2028\u2029"
}
