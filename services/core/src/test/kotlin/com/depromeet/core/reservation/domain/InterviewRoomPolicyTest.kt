package com.depromeet.core.reservation.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime

class InterviewRoomPolicyTest {
    private val zone = ZoneId.of("Asia/Seoul")

    private fun kst(
        month: Int,
        day: Int,
        hour: Int,
        minute: Int = 0,
    ): Instant = ZonedDateTime.of(2026, month, day, hour, minute, 0, 0, zone).toInstant()

    @Test
    fun `제목은 1~30글자`() {
        assertThat(InterviewRoomPolicy.isValidTitle("가".repeat(30))).isTrue()
        assertThat(InterviewRoomPolicy.isValidTitle("가".repeat(31))).isFalse()
        assertThat(InterviewRoomPolicy.isValidTitle("a")).isTrue()
    }

    @ParameterizedTest
    @ValueSource(strings = ["", "   ", "\t", "제목\n둘째줄", "제목\u0000"])
    fun `빈 제목과 제어 문자는 거절한다`(title: String) {
        assertThat(InterviewRoomPolicy.isValidTitle(title)).isFalse()
    }

    @Test
    fun `보이는 글자로 센다 - 이모지와 결합 문자 한 글자`() {
        assertThat(InterviewRoomPolicy.isValidTitle("👨‍👩‍👧".repeat(30))).isTrue()
        assertThat(InterviewRoomPolicy.isValidTitle("👨‍👩‍👧".repeat(31))).isFalse()
        assertThat(InterviewRoomPolicy.isValidTitle("é".repeat(30))).isTrue()
    }

    @Test
    fun `정원은 1~2`() {
        assertThat((-1..4).filter(InterviewRoomPolicy::isValidSeats)).containsExactly(1, 2)
    }

    @Test
    fun `시작은 지금보다 뒤`() {
        val now = kst(12, 1, 12)
        assertThat(InterviewRoomPolicy.isValidStart(now.plusSeconds(1), now)).isTrue()
        assertThat(InterviewRoomPolicy.isValidStart(now, now)).isFalse()
        assertThat(InterviewRoomPolicy.isValidStart(now.minusSeconds(1), now)).isFalse()
    }

    @Test
    fun `공개 시각은 시작보다 앞`() {
        val start = kst(12, 3, 20)
        assertThat(InterviewRoomPolicy.isValidOpensAt(start.minusSeconds(1), start)).isTrue()
        assertThat(InterviewRoomPolicy.isValidOpensAt(start, start)).isFalse()
        assertThat(InterviewRoomPolicy.isValidOpensAt(kst(1, 1, 0), start)).isTrue()
    }

    @Test
    fun `마이크로초 미만만 다르면 DB에서 같은 값이라 공개 시각으로 거절한다`() {
        val start = kst(12, 3, 20).plusNanos(200)
        assertThat(InterviewRoomPolicy.isValidOpensAt(start.minusNanos(100), start)).isFalse()
        assertThat(InterviewRoomPolicy.isValidOpensAt(start.minusNanos(1_000), start)).isTrue()
    }

    @Test
    fun `기본 공개 시각은 시작 날 한국 시각 00시`() {
        assertThat(InterviewRoomPolicy.defaultOpensAt(kst(12, 3, 20))).isEqualTo(kst(12, 3, 0))
        assertThat(InterviewRoomPolicy.defaultOpensAt(kst(12, 3, 9))).isEqualTo(kst(12, 3, 0))
        assertThat(InterviewRoomPolicy.defaultOpensAt(kst(12, 3, 21).plusNanos(500))).isEqualTo(kst(12, 3, 0))
        // 월 경계
        assertThat(InterviewRoomPolicy.defaultOpensAt(kst(12, 1, 9))).isEqualTo(kst(12, 1, 0))
    }

    @Test
    fun `고정 편성은 하루 9개 정각이다`() {
        val slots = (0..23).filter { InterviewRoomPolicy.isFixedSlot(kst(12, 3, it)) }
        assertThat(slots).containsExactly(9, 10, 11, 14, 15, 16, 19, 20, 21)
    }

    @Test
    fun `정각이 아니면 고정 편성이 아니다`() {
        assertThat(InterviewRoomPolicy.isFixedSlot(kst(12, 3, 20, 1))).isFalse()
        assertThat(InterviewRoomPolicy.isFixedSlot(kst(12, 3, 20).plusNanos(1))).isFalse()
        assertThat(InterviewRoomPolicy.isFixedSlot(kst(12, 3, 20).plusSeconds(1))).isFalse()
    }

    @Test
    fun `한국 날짜는 UTC로 전날 15시부터 하루`() {
        val (start, end) = InterviewRoomPolicy.dayRange(LocalDate.of(2026, 12, 3))
        assertThat(start).isEqualTo(Instant.parse("2026-12-02T15:00:00Z"))
        assertThat(end).isEqualTo(Instant.parse("2026-12-03T15:00:00Z"))
    }

    @Test
    fun `오늘은 한국 시각 기준이다`() {
        // UTC로는 12/2 16:00 → 한국은 12/3 01:00
        assertThat(InterviewRoomPolicy.today(Instant.parse("2026-12-02T16:00:00Z"))).isEqualTo(LocalDate.of(2026, 12, 3))
    }
}
