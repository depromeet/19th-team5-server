package com.depromeet.core.reservation.domain

import com.depromeet.core.global.text.VisibleText
import java.time.DayOfWeek
import java.time.Duration
import java.time.Instant
import java.time.temporal.TemporalAdjusters

/** 개설 요청 입력 규칙과 주간 한도 계산 (docs/design/reservation.md 「개설 요청」). 받은 값을 고치지 않고 그대로 검사한다 */
object RoomRequestPolicy {
    const val TITLE_MAX = InterviewRoomPolicy.TITLE_MAX
    const val REASON_MAX = 100

    /** 한 주에 접수할 수 있는 요청 수. 한국 시각 월요일 0시에 새로 센다 */
    const val WEEKLY_LIMIT = 2

    /** 시작 시각은 지금부터 이 기간 안이어야 한다 */
    val MAX_LEAD: Duration = Duration.ofDays(14)

    fun isValidTitle(raw: String): Boolean = InterviewRoomPolicy.isValidTitle(raw)

    /** 사유는 자유 형식이라 줄바꿈은 허용한다. 다른 제어 문자는 막는다 */
    fun isValidReason(raw: String): Boolean =
        raw.isNotBlank() && !VisibleText.hasControlChar(raw, allowNewline = true) && VisibleText.fits(raw, REASON_MAX)

    /** 지금보다 뒤이고 14일 이내의 정각(분·초 0). 한국은 UTC와 정각이 같아서 UTC 기준으로 본다 */
    fun isValidStart(
        startsAt: Instant,
        now: Instant,
    ): Boolean = startsAt > now && startsAt <= now + MAX_LEAD && startsAt.epochSecond % 3600 == 0L && startsAt.nano == 0

    /** [now]가 속한 한국 주(월요일 0시 시작)의 시작 시각 */
    fun weekStart(now: Instant): Instant =
        now
            .atZone(InterviewRoomPolicy.ZONE)
            .toLocalDate()
            .with(TemporalAdjusters.previousOrSame(DayOfWeek.MONDAY))
            .atStartOfDay(InterviewRoomPolicy.ZONE)
            .toInstant()

    /** 다음 한도 초기화 시각. 다음 월요일 0시(한국 시각) */
    fun resetsAt(now: Instant): Instant =
        weekStart(now)
            .atZone(InterviewRoomPolicy.ZONE)
            .toLocalDate()
            .plusWeeks(1)
            .atStartOfDay(InterviewRoomPolicy.ZONE)
            .toInstant()
}
