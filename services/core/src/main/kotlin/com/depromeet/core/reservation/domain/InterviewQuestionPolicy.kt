package com.depromeet.core.reservation.domain

import com.depromeet.core.global.text.VisibleText

/**
 * 준비 질문 입력 규칙 (docs/design/question.md). 면접자당 3개까지다 (QST-01). 글자 수 상한은 개발 임시값이다.
 * 받은 값을 고치지 않고 그대로 검사한다. 공백만 있으면 빈 값으로 본다.
 */
object InterviewQuestionPolicy {
    const val COUNT_MAX = 3
    const val QUESTION_MAX = 200
    const val INTENT_MAX = 200
    const val ANSWER_GUIDE_MAX = 500

    fun isValidQuestion(raw: String): Boolean = isValid(raw, QUESTION_MAX, allowNewline = false)

    fun isValidIntent(raw: String): Boolean = isValid(raw, INTENT_MAX, allowNewline = false)

    /** 모범 답변 방향은 선택이라 호출하는 쪽이 비어 있으면 null로 바꾼 뒤 부른다. 여러 줄을 허용한다 */
    fun isValidAnswerGuide(raw: String): Boolean = isValid(raw, ANSWER_GUIDE_MAX, allowNewline = true)

    private fun isValid(
        raw: String,
        max: Int,
        allowNewline: Boolean,
    ): Boolean = raw.isNotBlank() && !VisibleText.hasControlChar(raw, allowNewline) && VisibleText.fits(raw, max)
}
