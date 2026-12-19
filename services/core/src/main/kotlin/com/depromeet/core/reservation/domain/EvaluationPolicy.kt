package com.depromeet.core.reservation.domain

import com.depromeet.core.global.text.VisibleText
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.temporal.ChronoUnit

/** 평가표 입력 규칙과 제출 시간 (docs/design/evaluation.md). 받은 값을 고치지 않고 그대로 검사한다 */
object EvaluationPolicy {
    /** 한 줄 평 최대 글자 수 (EVL-03) */
    const val COMMENT_MAX = 100

    /** 그룹마다 최소 1개를 고른다. 상한은 없다 (EVL-02) */
    const val KEYWORDS_MIN = 1

    /** 평가 마감은 면접 당일 23:59(한국 시각)다 (EVL-01). 그 분이 끝나는 23:59:59까지 낼 수 있다 */
    val DEADLINE_TIME: LocalTime = LocalTime.of(23, 59, 59)

    /** 서류는 면접 시작 이 시간 전부터 열린다 */
    val DOCUMENTS_LEAD: Duration = Duration.ofHours(1)

    fun interviewEndsAt(startsAt: Instant): Instant = startsAt + RoomStatus.INTERVIEW_LENGTH

    /**
     * 면접이 끝난 날(한국 시각)의 23:59:59. 자정을 걸친 면접도 끝난 날에 마감해 마감이 면접 종료보다 앞서지 않는다.
     * 종료가 23:59:59를 넘는 초 미만 값이면(시작이 23:29:59.001~23:29:59.999) 당일 마감이 종료보다 앞서 제출 구간이 비므로,
     * 종료의 다음 정각 초까지 마감을 미룬다. 종료가 정확히 23:59:59인 방을 포함해 그 밖의 모든 방은 23:59:59 그대로다
     */
    fun deadline(startsAt: Instant): Instant {
        val endsAt = interviewEndsAt(startsAt)
        val endOfDay =
            endsAt
                .atZone(InterviewRoomPolicy.ZONE)
                .toLocalDate()
                .atTime(DEADLINE_TIME)
                .atZone(InterviewRoomPolicy.ZONE)
                .toInstant()
        return if (endsAt > endOfDay) endsAt.truncatedTo(ChronoUnit.SECONDS).plusSeconds(1) else endOfDay
    }

    /**
     * 결과 봉투는 면접관이 평가표를 낸 즉시 그 평가부터 열린다 (정책 EVL-03). 평가표가 하나라도 있으면 열려 있고,
     * 하나도 없으면 평가 마감을 넘긴 순간부터 연다(마감 정각까지는 아직 낼 수 있어 닫혀 있다). 마감 뒤에는 평가가 없었다는 것도 알려 준다.
     */
    fun isResultOpenAt(
        startsAt: Instant,
        now: Instant,
        hasEvaluation: Boolean,
    ): Boolean = hasEvaluation || now > deadline(startsAt)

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

    /**
     * [keywords]가 [group]에 속하는 서로 다른 코드 1개 이상인지. 개수 상한은 없다.
     * `없어요`([EvaluationKeyword.NONE])는 다른 아쉬운 점과 함께 고를 수 없다 (EVL-02)
     */
    fun isValidKeywords(
        keywords: List<EvaluationKeyword>,
        group: EvaluationKeywordGroup,
    ): Boolean =
        keywords.size >= KEYWORDS_MIN &&
            keywords.toSet().size == keywords.size &&
            keywords.all { it.group == group } &&
            (EvaluationKeyword.NONE !in keywords || keywords.size == 1)
}
