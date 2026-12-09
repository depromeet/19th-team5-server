package com.depromeet.core.reservation.domain

import com.depromeet.core.global.text.VisibleText
import java.time.Duration
import java.time.Instant

/** 평가표 입력 규칙과 제출 시간 (docs/design/evaluation.md). 받은 값을 고치지 않고 그대로 검사한다 */
object EvaluationPolicy {
    /** 한 줄 평 최대 글자 수 (EVL-03) */
    const val COMMENT_MAX = 100

    /** 그룹마다 고르는 키워드 수 (EVL-07) */
    const val KEYWORDS_MIN = 1
    const val KEYWORDS_MAX = 3

    /** 면접이 끝나고 평가표를 낼 수 있는 시간 (EVL-06) */
    val GRACE: Duration = Duration.ofMinutes(5)

    /** 서류는 면접 시작 이 시간 전부터 열린다 */
    val DOCUMENTS_LEAD: Duration = Duration.ofHours(1)

    fun interviewEndsAt(startsAt: Instant): Instant = startsAt + RoomStatus.INTERVIEW_LENGTH

    fun deadline(startsAt: Instant): Instant = interviewEndsAt(startsAt) + GRACE

    /**
     * 결과 봉투는 평가 마감이 지난 뒤에 한꺼번에 연다 (EVL-14 개발 임시값). 마감 정각까지는 평가표를 낼 수 있어서
     * 그 정각은 아직 닫혀 있고, 마감을 넘긴 순간부터 열린다. 열린 뒤에는 평가가 더 늘지 않으므로 결과가 바뀌지 않는다.
     */
    fun isResultOpenAt(
        startsAt: Instant,
        now: Instant,
    ): Boolean = now > deadline(startsAt)

    /** 면접관이 면접자 서류를 보는 시간: 시작 1시간 전부터 평가 마감 정각까지. 권한 규칙 `RESUME_READ`와 같은 구간이다 */
    fun isDocumentsOpenAt(
        startsAt: Instant,
        now: Instant,
    ): Boolean = now >= startsAt.minus(DOCUMENTS_LEAD) && now <= deadline(startsAt)

    /** 면접이 끝난 때부터 마감 정각까지. 권한 규칙 `EVALUATION_SUBMIT`과 같은 구간이다 */
    fun isOpenAt(
        startsAt: Instant,
        now: Instant,
    ): Boolean = now >= interviewEndsAt(startsAt) && now <= deadline(startsAt)

    /** 한 줄 평은 한 줄이라 줄바꿈도 막는다. 비어 있거나 공백뿐이면 없는 것으로 본다(호출하는 쪽이 null로 바꾼다) */
    fun isValidComment(raw: String): Boolean = !VisibleText.hasControlChar(raw) && VisibleText.fits(raw, COMMENT_MAX)

    /** [keywords]가 [group]에 속하는 서로 다른 코드 1~3개인지 */
    fun isValidKeywords(
        keywords: List<EvaluationKeyword>,
        group: EvaluationKeywordGroup,
    ): Boolean = keywords.size in KEYWORDS_MIN..KEYWORDS_MAX && keywords.toSet().size == keywords.size && keywords.all { it.group == group }
}
