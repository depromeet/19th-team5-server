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

    fun interviewEndsAt(startsAt: Instant): Instant = startsAt + RoomStatus.SLOT_LENGTH

    /**
     * 면접이 끝난 날(한국 시각)의 23:59:59. 자정을 걸친 면접도 끝난 날에 마감해 마감이 면접 종료보다 앞서지 않는다.
     * 종료가 23:59:59를 넘는 초 미만 값이면(시작이 23:09:59.001~23:09:59.999) 당일 마감이 종료보다 앞서 제출 구간이 비므로,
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

    /** 마감 뒤 결과를 여는 시각: 면접이 끝난 날의 다음 날 00:00(한국 시각) (정책 EVL-03 「면접 당일 24시」) */
    fun publicationAt(startsAt: Instant): Instant =
        interviewEndsAt(startsAt)
            .atZone(InterviewRoomPolicy.ZONE)
            .toLocalDate()
            .plusDays(1)
            .atStartOfDay(InterviewRoomPolicy.ZONE)
            .toInstant()

    /**
     * 결과 봉투는 그 방의 유효한 면접관 전원이 평가표를 내면 즉시, 아니면 [publicationAt]에 열린다 (정책 EVL-03).
     * 일부만 낸 동안에는 닫혀 있다. 마감 정각까지는 아직 낼 수 있으므로 마감을 넘긴 뒤에만 시각으로 연다
     * (마감이 늦춰진 방은 마감이 [publicationAt]과 같을 수 있다). 열린 뒤에는 평가가 더 늘지 않는다.
     */
    fun isResultOpenAt(
        startsAt: Instant,
        now: Instant,
        allInterviewersSubmitted: Boolean,
    ): Boolean = allInterviewersSubmitted || (now >= publicationAt(startsAt) && now > deadline(startsAt))

    /**
     * 결과 봉투가 열린 시각(피드백 도착). [isResultOpenAt]의 두 조건 중 먼저 참이 된 시점이다.
     * 필수 면접관 전원이 냈으면 마지막 제출 시각([requiredSubmittedAts])과 [publicationAt] 중 이른 쪽, 아니면 [publicationAt]이다.
     * 저장한 값이 아니라 판정과 같은 규칙으로 계산하므로, 열린 뒤 필수 면접관 집합이 바뀌면(예: 탈퇴) 값이 달라질 수 있다.
     * 호출하는 쪽이 결과가 열린 것을 먼저 확인한다.
     */
    fun resultOpenedAt(
        startsAt: Instant,
        requiredSubmittedAts: List<Instant>,
        allInterviewersSubmitted: Boolean,
    ): Instant {
        val publication = publicationAt(startsAt)
        return if (allInterviewersSubmitted &&
            requiredSubmittedAts.isNotEmpty()
        ) {
            minOf(requiredSubmittedAts.max(), publication)
        } else {
            publication
        }
    }

    /** 실제 면접 진행 길이(분, 내림). 면접은 대기실 준비가 끝난 시각에 시작하고 [finishedAt] 때 끝난다. 조기 종료로 시작보다 앞서면 0이다 */
    fun interviewMinutes(
        startsAt: Instant,
        finishedAt: Instant?,
    ): Long = maxOf(0L, Duration.between(startsAt + RoomStatus.PREPARATION_LENGTH, finishedAt(startsAt, finishedAt)).toMinutes())

    /** 면접관이 면접자 서류를 보는 시간: 대기실 오픈(예약 시각, DOC-05)부터 평가 마감 정각까지. 권한 규칙 `RESUME_READ`와 같은 구간이다 */
    fun isDocumentsOpenAt(
        startsAt: Instant,
        now: Instant,
    ): Boolean = now >= startsAt && now <= deadline(startsAt)

    /** 면접이 실제로 끝난 시각. 조기 종료(INT-08)는 앞당길 뿐 뒤로 미루지 않는다. 알림이 없으면 [interviewEndsAt]이다 */
    fun finishedAt(
        startsAt: Instant,
        finishedAt: Instant?,
    ): Instant = minOf(finishedAt ?: interviewEndsAt(startsAt), interviewEndsAt(startsAt))

    /** 면접이 끝난 때부터 마감 정각까지. 권한 규칙 `EVALUATION_SUBMIT`과 같은 구간이다 */
    fun isOpenAt(
        startsAt: Instant,
        now: Instant,
        finishedAt: Instant? = null,
    ): Boolean = now >= finishedAt(startsAt, finishedAt) && now <= deadline(startsAt)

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
