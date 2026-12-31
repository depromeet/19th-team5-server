package com.depromeet.core.reservation.domain

import com.depromeet.core.global.text.VisibleText

/** 서비스 평가 입력 규칙 (정책 EVL-04, docs/design/service-review.md) */
object ServiceReviewPolicy {
    const val COMMENT_MAX = 100

    /** 한 줄 평은 한 줄이라 줄바꿈도 막는다. 비어 있거나 공백뿐인 값은 호출하는 쪽이 null로 바꾼 뒤라 여기 오지 않는다 */
    fun isValidComment(raw: String): Boolean = !VisibleText.hasControlChar(raw) && VisibleText.fits(raw, COMMENT_MAX)
}
