package com.depromeet.core.reservation.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class RoomRequestPolicyTest {
    private val zone = ZoneId.of("Asia/Seoul")

    private fun kst(
        month: Int,
        day: Int,
        hour: Int = 0,
        minute: Int = 0,
        second: Int = 0,
    ): Instant = ZonedDateTime.of(2026, month, day, hour, minute, second, 0, zone).toInstant()

    @Test
    fun `제목은 면접방 제목과 같은 규칙 1~30글자`() {
        assertThat(RoomRequestPolicy.isValidTitle("가".repeat(30))).isTrue()
        assertThat(RoomRequestPolicy.isValidTitle("가".repeat(31))).isFalse()
        assertThat(RoomRequestPolicy.isValidTitle("   ")).isFalse()
    }

    @Test
    fun `사유는 1~100글자이고 줄바꿈은 되지만 다른 제어 문자는 안 된다`() {
        assertThat(RoomRequestPolicy.isValidReason("가".repeat(100))).isTrue()
        assertThat(RoomRequestPolicy.isValidReason("가".repeat(101))).isFalse()
        assertThat(RoomRequestPolicy.isValidReason("첫째 줄\n둘째 줄")).isTrue()
        assertThat(RoomRequestPolicy.isValidReason("")).isFalse()
        assertThat(RoomRequestPolicy.isValidReason(" \n ")).isFalse()
        assertThat(RoomRequestPolicy.isValidReason("사유\u0000")).isFalse()
        assertThat(RoomRequestPolicy.isValidReason("사유\t")).isFalse()
    }

    @Test
    fun `시작은 지금 뒤 14일 이내의 정각`() {
        val now = kst(12, 1, 12, 30)
        assertThat(RoomRequestPolicy.isValidStart(kst(12, 1, 13), now)).isTrue()
        assertThat(RoomRequestPolicy.isValidStart(kst(12, 15, 12), now)).isTrue() // 정확히 14일 뒤는 12:30보다 앞인 정각이다
        assertThat(RoomRequestPolicy.isValidStart(kst(12, 15, 13), now)).isFalse() // 14일을 넘는다
        assertThat(RoomRequestPolicy.isValidStart(kst(12, 1, 12), now)).isFalse() // 이미 지난 정각
    }

    @Test
    fun `지금이 정각이면 지금 시각은 안 되고 14일 뒤 같은 시각은 된다`() {
        val now = kst(12, 1, 12)
        assertThat(RoomRequestPolicy.isValidStart(now, now)).isFalse()
        assertThat(RoomRequestPolicy.isValidStart(now + Duration.ofDays(14), now)).isTrue()
        assertThat(RoomRequestPolicy.isValidStart(now + Duration.ofDays(14) + Duration.ofHours(1), now)).isFalse()
    }

    @ParameterizedTest
    @ValueSource(longs = [1, 59, 60, 1800, 3599])
    fun `정각이 아니면 안 된다`(offsetSeconds: Long) {
        val now = kst(12, 1, 12)
        assertThat(RoomRequestPolicy.isValidStart(kst(12, 3, 11) + Duration.ofSeconds(offsetSeconds), now)).isFalse()
    }

    @Test
    fun `나노초가 붙은 정각도 안 된다`() {
        val now = kst(12, 1, 12)
        assertThat(RoomRequestPolicy.isValidStart(kst(12, 3, 11).plusNanos(1), now)).isFalse()
    }

    @Test
    fun `한 주는 한국 시각 월요일 0시에 시작한다`() {
        // 2026-12-07은 월요일
        assertThat(RoomRequestPolicy.weekStart(kst(12, 7, 0))).isEqualTo(kst(12, 7))
        assertThat(RoomRequestPolicy.weekStart(kst(12, 9, 15, 30))).isEqualTo(kst(12, 7))
        assertThat(RoomRequestPolicy.weekStart(kst(12, 13, 23, 59, 59))).isEqualTo(kst(12, 7))
        assertThat(RoomRequestPolicy.weekStart(kst(12, 14))).isEqualTo(kst(12, 14))
    }

    @Test
    fun `월요일 0시 직전은 지난 주이고 UTC로는 일요일 15시다`() {
        val sundayLate = kst(12, 6, 23, 59, 59)
        assertThat(RoomRequestPolicy.weekStart(sundayLate)).isEqualTo(kst(11, 30))
        assertThat(RoomRequestPolicy.weekStart(kst(12, 7))).isEqualTo(Instant.parse("2026-12-06T15:00:00Z"))
    }

    @Test
    fun `초기화 시각은 다음 월요일 0시`() {
        assertThat(RoomRequestPolicy.resetsAt(kst(12, 9, 15))).isEqualTo(kst(12, 14))
        assertThat(RoomRequestPolicy.resetsAt(kst(12, 7))).isEqualTo(kst(12, 14))
        assertThat(RoomRequestPolicy.resetsAt(kst(12, 6, 23, 59, 59))).isEqualTo(kst(12, 7))
        assertThat(RoomRequestPolicy.resetsAt(kst(12, 6, 23, 59, 59))).isEqualTo(Instant.parse("2026-12-06T15:00:00Z"))
    }

    @Test
    fun `연말에도 월요일 기준으로 센다`() {
        // 2026-12-31은 목요일, 다음 월요일은 2027-01-04
        val now = ZonedDateTime.of(2026, 12, 31, 10, 0, 0, 0, zone).toInstant()
        assertThat(RoomRequestPolicy.resetsAt(now)).isEqualTo(ZonedDateTime.of(2027, 1, 4, 0, 0, 0, 0, zone).toInstant())
    }
}
