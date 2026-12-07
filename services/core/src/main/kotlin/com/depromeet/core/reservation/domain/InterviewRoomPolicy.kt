package com.depromeet.core.reservation.domain

import com.depromeet.core.global.text.VisibleText
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.temporal.ChronoUnit

/** 방 등록 입력 규칙과 공개 시각·날짜 계산 (docs/design/reservation.md 「입력 규칙」). 받은 값을 고치지 않고 그대로 검사한다 */
object InterviewRoomPolicy {
    const val TITLE_MAX = 30
    const val SEATS_MIN = 1
    const val SEATS_MAX = 2

    /** 날짜와 기본 공개 시각을 정하는 시간대 (COM-02) */
    val ZONE: ZoneId = ZoneId.of("Asia/Seoul")

    private val DEFAULT_OPEN_TIME = LocalTime.of(8, 0)

    /** 이모지 규칙은 두지 않는다. 운영자만 쓰는 제목이다 */
    fun isValidTitle(raw: String): Boolean = raw.isNotBlank() && !VisibleText.hasControlChar(raw) && VisibleText.fits(raw, TITLE_MAX)

    fun isValidSeats(seats: Int): Boolean = seats in SEATS_MIN..SEATS_MAX

    fun isValidStart(
        startsAt: Instant,
        now: Instant,
    ): Boolean = startsAt > now

    /** DB `TIMESTAMPTZ`는 마이크로초까지만 저장한다. 검사와 저장이 같은 값을 보도록 마이크로초 미만은 버린다 */
    fun toStoredPrecision(instant: Instant): Instant = instant.truncatedTo(ChronoUnit.MICROS)

    /** 보낸 `opensAt`은 시작보다 앞이어야 한다. 지난 시각이면 등록하자마자 공개된다. 저장 정밀도로 맞춘 뒤 비교한다 */
    fun isValidOpensAt(
        opensAt: Instant,
        startsAt: Instant,
    ): Boolean = toStoredPrecision(opensAt) < toStoredPrecision(startsAt)

    /** 시작 날 한국 시각 08:00. 그 시각이 시작보다 늦거나 같으면(시작이 08:00 이전) 전날 08:00 */
    fun defaultOpensAt(rawStartsAt: Instant): Instant {
        val startsAt = toStoredPrecision(rawStartsAt)
        val startDate = startsAt.atZone(ZONE).toLocalDate()
        val sameDay = startDate.atTime(DEFAULT_OPEN_TIME).atZone(ZONE).toInstant()
        return if (sameDay < startsAt) {
            sameDay
        } else {
            startDate
                .minusDays(1)
                .atTime(DEFAULT_OPEN_TIME)
                .atZone(ZONE)
                .toInstant()
        }
    }

    /** 한국 날짜 하루를 [시작, 끝) 시각 범위로 바꾼다 */
    fun dayRange(date: LocalDate): Pair<Instant, Instant> =
        date.atStartOfDay(ZONE).toInstant() to date.plusDays(1).atStartOfDay(ZONE).toInstant()

    fun today(now: Instant): LocalDate = now.atZone(ZONE).toLocalDate()
}
