package com.depromeet.core.reservation.service

import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.InterviewRoomPolicy
import com.depromeet.core.reservation.domain.RoomType
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Instant
import java.time.LocalDate

/**
 * 하루 9개 고정 방 자동 생성 (docs/design/reservation.md 「하루 방 자동 생성」, 정책 RSV-04, ADR-0050).
 *
 * - 오늘부터 [daysAhead]일 뒤까지, 아직 만들지 않은 날의 방을 만든다. 방은 한국 시각 정각 슬롯 9개이고 공개 시각은 그날 00:00이다
 * - 날짜는 `room_generation_day`에 먼저 넣는다(`ON CONFLICT DO NOTHING`). 넣은 쪽만 방을 만들어서 서버가 여러 대여도 같은 날이 두 번 만들어지지 않는다
 * - 방과 날짜 기록은 한 트랜잭션이다. 방 생성이 실패하면 날짜 기록도 취소되어 다음 주기에 다시 시도한다
 * - 이미 시작 시각이 지난 슬롯은 만들지 않는다(서버를 하루 중간에 처음 켠 경우)
 */
@Service
class DailyRoomGenerationService(
    private val roomRepository: InterviewRoomRepository,
    private val jdbc: JdbcTemplate,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    /** [now] 기준 오늘부터 [daysAhead]일 뒤까지 만든 방의 수를 준다 */
    fun ensureRooms(
        now: Instant,
        daysAhead: Int = DEFAULT_DAYS_AHEAD,
    ): Int {
        val today = InterviewRoomPolicy.today(now)
        return (0..daysAhead).sumOf { ensureDay(today.plusDays(it.toLong()), now) }
    }

    private fun ensureDay(
        day: LocalDate,
        now: Instant,
    ): Int =
        checkNotNull(
            transaction.execute {
                val inserted =
                    jdbc.update(
                        "INSERT INTO room_generation_day (day, generated_at) VALUES (?, ?) ON CONFLICT (day) DO NOTHING",
                        day,
                        java.sql.Timestamp.from(now),
                    )
                if (inserted == 0) return@execute 0

                val opensAt = day.atStartOfDay(InterviewRoomPolicy.ZONE).toInstant()
                val rooms =
                    InterviewRoomPolicy.SLOT_TIMES
                        .map { day.atTime(it).atZone(InterviewRoomPolicy.ZONE).toInstant() }
                        .filter { it > now }
                        .map {
                            InterviewRoom(
                                title = title(it),
                                roomType = RoomType.PERSONALITY,
                                startsAt = it,
                                opensAt = opensAt,
                                intervieweeSeats = InterviewRoomPolicy.SEATS_MAX,
                                interviewerSeats = InterviewRoomPolicy.SEATS_MAX,
                                now = now,
                            )
                        }
                roomRepository.saveAll(rooms)
                log.info("{} 방 {}개를 만들었다", day, rooms.size)
                rooms.size
            },
        )

    private fun title(startsAt: Instant): String = "인성 면접 %02d:00".format(startsAt.atZone(InterviewRoomPolicy.ZONE).hour)

    companion object {
        /** 오늘과 내일. 내일 방은 미리 만들어 두고 내일 00:00에 공개한다 */
        const val DEFAULT_DAYS_AHEAD = 1
        private val log = LoggerFactory.getLogger(DailyRoomGenerationService::class.java)
    }
}
