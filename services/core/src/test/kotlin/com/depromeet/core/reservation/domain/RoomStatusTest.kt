package com.depromeet.core.reservation.domain

import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import java.time.Instant
import java.time.ZoneId
import java.time.ZonedDateTime

class RoomStatusTest {
    // 방 31: 한국 시각 12/3 20:00 시작
    private val startsAt: Instant = ZonedDateTime.of(2026, 12, 3, 20, 0, 0, 0, ZoneId.of("Asia/Seoul")).toInstant()

    private fun at(
        hour: Int,
        minute: Int,
        second: Int = 0,
    ): Instant = ZonedDateTime.of(2026, 12, 3, hour, minute, second, 0, ZoneId.of("Asia/Seoul")).toInstant()

    private fun statusAt(now: Instant) = RoomStatus.of(startsAt, null, now)

    @Test
    fun `경계 시각은 뒤 상태다`() {
        // 예약 시각 20:00 = 대기실 오픈, 20:20 면접 시작, 20:50 종료
        assertThat(statusAt(at(18, 59, 59))).isEqualTo(RoomStatus.OPEN)
        assertThat(statusAt(at(19, 0))).isEqualTo(RoomStatus.LOCKED)
        assertThat(statusAt(at(19, 59, 59))).isEqualTo(RoomStatus.LOCKED)
        assertThat(statusAt(at(20, 0))).isEqualTo(RoomStatus.WAITING)
        assertThat(statusAt(at(20, 19, 59))).isEqualTo(RoomStatus.WAITING)
        assertThat(statusAt(at(20, 20))).isEqualTo(RoomStatus.IN_PROGRESS)
        assertThat(statusAt(at(20, 49, 59))).isEqualTo(RoomStatus.IN_PROGRESS)
        assertThat(statusAt(at(20, 50))).isEqualTo(RoomStatus.FINISHED)
    }

    @Test
    fun `취소된 방은 시각과 상관없이 CANCELED다`() {
        for (now in listOf(at(9, 0), at(19, 30), at(20, 10), at(23, 0))) {
            assertThat(RoomStatus.of(startsAt, at(8, 0), now)).isEqualTo(RoomStatus.CANCELED)
        }
    }

    private fun room() = InterviewRoom("인성면접 A룸", RoomType.PERSONALITY, startsAt, at(8, 0), 2, 2, at(8, 0))

    @Test
    fun `일찍 끝낸 정규방은 실제 종료 시각부터 FINISHED이고 예정 종료 시각은 그대로다`() {
        val room = room()
        room.finish(at(20, 40), at(20, 40))

        assertThat(room.status(at(20, 39, 59))).isEqualTo(RoomStatus.IN_PROGRESS)
        assertThat(room.status(at(20, 40))).isEqualTo(RoomStatus.FINISHED)
        assertThat(room.status(at(20, 50))).isEqualTo(RoomStatus.FINISHED)
        assertThat(room.scheduledEndsAt).isEqualTo(at(20, 50))
    }

    @Test
    fun `종료 알림이 있어도 취소된 방은 CANCELED다`() {
        val room = room()
        room.finish(at(20, 40), at(20, 40))
        room.cancel(RoomCancelReason.OPERATOR, at(20, 41))

        assertThat(room.status(at(20, 42))).isEqualTo(RoomStatus.CANCELED)
    }
}
