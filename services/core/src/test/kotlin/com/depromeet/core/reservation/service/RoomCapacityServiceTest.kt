package com.depromeet.core.reservation.service

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.insertReserveTicket
import com.depromeet.core.insertSignupTickets
import com.depromeet.core.notification.service.NotificationService
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * 설계: docs/design/reservation.md 「인원 미달 자동 취소」. 정책 INT-04, TKT-02.
 * 시각은 지금 기준 상대값이다. 마감(시작 1시간 전) 정각 경계는 고정 시계로 확인한다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class RoomCapacityServiceTest {
    @Autowired
    lateinit var service: RoomCapacityService

    @Autowired
    lateinit var reservationService: ReservationService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var roomRepository: InterviewRoomRepository

    @Autowired
    lateinit var reservationRepository: ReservationRepository

    @Autowired
    lateinit var notificationService: NotificationService

    @Autowired
    lateinit var transactionManager: PlatformTransactionManager

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
    }

    @Test
    fun `면접자만 있거나 면접관만 있는 방은 취소하고 예약을 모두 ROOM_CANCELED로 바꾼다`() {
        val onlyInterviewees = lockedRoom()
        val onlyInterviewers = lockedRoom()
        val interviewees = listOf(reserve(onlyInterviewees, "INTERVIEWEE"), reserve(onlyInterviewees, "INTERVIEWEE"))
        val interviewers = listOf(reserve(onlyInterviewers, "INTERVIEWER"), reserve(onlyInterviewers, "INTERVIEWER"))

        assertThat(service.checkDueRooms()).isEqualTo(2)

        for (room in listOf(onlyInterviewees, onlyInterviewers)) {
            assertThat(canceledAt(room)).isNotNull()
            assertThat(reservations(room)).allMatch { it == "CANCELED/ROOM_CANCELED" }
        }
        // 면접자 예약이 취소되었으므로 면접권 2장이 그대로다 (환불)
        interviewees.forEach { assertThat(reservationService.ticketBalance(it)).isEqualTo(2) }
        interviewers.forEach { assertThat(reservationService.ticketBalance(it)).isEqualTo(2) }
    }

    @Test
    fun `1대1은 취소하고 면접자 면접권을 돌려준다`() {
        val room = lockedRoom()
        val interviewee = reserve(room, "INTERVIEWEE")
        reserve(room, "INTERVIEWER")
        assertThat(reservationService.ticketBalance(interviewee)).isEqualTo(1)

        assertThat(service.check(room)).isEqualTo(CapacityCheckResult.CANCELED)

        assertThat(reservationService.ticketBalance(interviewee)).isEqualTo(2)
        assertThat(capacityCheckedAt(room)).isNotNull()
    }

    @Test
    fun `예약이 하나도 없는 방도 취소한다`() {
        val room = lockedRoom()

        assertThat(service.check(room)).isEqualTo(CapacityCheckResult.CANCELED)
        assertThat(canceledAt(room)).isNotNull()
    }

    @Test
    fun `1대2, 2대1, 2대2는 진행하고 예약을 건드리지 않는다`() {
        val rooms =
            listOf(1 to 2, 2 to 1, 2 to 2).map { (interviewees, interviewers) ->
                lockedRoom().also { room ->
                    repeat(interviewees) { reserve(room, "INTERVIEWEE") }
                    repeat(interviewers) { reserve(room, "INTERVIEWER") }
                }
            }

        assertThat(service.checkDueRooms()).isZero()

        rooms.forEach { room ->
            assertThat(canceledAt(room)).isNull()
            assertThat(capacityCheckedAt(room)).isNotNull()
            assertThat(reservations(room)).allMatch { it == "RESERVED/null" }
        }
    }

    @Test
    fun `탈퇴한 회원은 인원에 세지 않는다`() {
        val room = lockedRoom()
        reserve(room, "INTERVIEWEE")
        reserve(room, "INTERVIEWER")
        reserve(room, "INTERVIEWER", memberStatus = "WITHDRAWN") // 2명처럼 보이지만 탈퇴자는 뺀다 → 1대1

        assertThat(service.check(room)).isEqualTo(CapacityCheckResult.CANCELED)
    }

    @Test
    fun `이미 취소된 예약은 인원에 세지 않는다`() {
        val room = lockedRoom()
        reserve(room, "INTERVIEWEE")
        reserve(room, "INTERVIEWER")
        reserve(room, "INTERVIEWER", status = "CANCELED")

        assertThat(service.check(room)).isEqualTo(CapacityCheckResult.CANCELED)
    }

    @Test
    fun `노쇼와 입장 확정 예약도 인원에 센다 - 마감 시점 인원 기준이다`() {
        val room = lockedRoom()
        reserve(room, "INTERVIEWEE", status = "ATTENDED")
        reserve(room, "INTERVIEWER", status = "ATTENDED")
        reserve(room, "INTERVIEWER", status = "NO_SHOW")

        assertThat(service.check(room)).isEqualTo(CapacityCheckResult.RUNNABLE)
    }

    @Test
    fun `마감 전인 방은 건드리지 않는다`() {
        val beforeLock = insertRoom(Instant.now().plus(Duration.ofMinutes(61)))

        assertThat(service.checkDueRooms()).isZero()

        assertThat(service.check(beforeLock)).isEqualTo(CapacityCheckResult.SKIPPED)
        assertThat(canceledAt(beforeLock)).isNull()
        assertThat(capacityCheckedAt(beforeLock)).isNull()
    }

    @Test
    fun `마감 정각부터 검사하고 마감 1초 전에는 검사하지 않는다`() {
        val now = Instant.parse("2026-12-10T10:00:00Z")
        val fixed =
            RoomCapacityService(
                roomRepository,
                reservationRepository,
                notificationService,
                Clock.fixed(now, ZoneOffset.UTC),
                transactionManager,
            )
        val atLock = insertRoom(now.plus(Duration.ofHours(1)))
        val secondBefore = insertRoom(now.plus(Duration.ofHours(1)).plusSeconds(1))

        assertThat(fixed.check(secondBefore)).isEqualTo(CapacityCheckResult.SKIPPED)
        assertThat(fixed.check(atLock)).isEqualTo(CapacityCheckResult.CANCELED)
        assertThat(canceledAt(secondBefore)).isNull()
    }

    @Test
    fun `앞선 방의 검사가 계속 실패해도 뒤쪽 방은 검사한다`() {
        val failing = lockedRoom()
        val second = lockedRoom()
        val third = lockedRoom()
        // 한 번에 한 방씩 읽고 맨 앞 방은 늘 실패한다
        val flaky =
            object : RoomCapacityService(
                roomRepository,
                reservationRepository,
                notificationService,
                Clock.systemUTC(),
                transactionManager,
            ) {
                override val batchSize: Int get() = 1

                override fun check(roomId: Long): CapacityCheckResult = if (roomId == failing) error("검사 실패") else super.check(roomId)
            }

        assertThat(flaky.checkDueRooms()).isEqualTo(2)

        assertThat(capacityCheckedAt(failing)).isNull()
        assertThat(canceledAt(second)).isNotNull()
        assertThat(canceledAt(third)).isNotNull()
    }

    @Test
    fun `방 잠금을 기다리다 마감이 지난 본인 취소는 409이고 예약이 유지된다`() {
        // 마감까지 2초 남은 방. 잠금을 쥔 동안 마감이 지나면, 취소는 잠금을 얻은 뒤 시각으로 판단해 거절된다
        val room = insertRoom(Instant.now().plus(Duration.ofHours(1)).plusSeconds(2))
        val member = reserve(room, "INTERVIEWEE")
        val reservation = jdbc.queryForObject("SELECT id FROM reservation WHERE member_id = ?", Long::class.java, member)!!
        val pool = Executors.newSingleThreadExecutor()
        try {
            val canceling =
                TransactionTemplate(transactionManager).execute {
                    roomRepository.findByIdForUpdate(room)
                    val future =
                        pool.submit(
                            Callable<Throwable?> { runCatching { reservationService.cancel(member, reservation) }.exceptionOrNull() },
                        )
                    Thread.sleep(3_000)
                    future
                }!!

            val error = canceling.get()
            assertThat(error).isInstanceOf(BusinessException::class.java)
            assertThat((error as BusinessException).errorCode).isEqualTo(ErrorCode.RESERVATION_LOCKED)
            assertThat(reservations(room)).containsExactly("RESERVED/null")
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `이미 검사했거나 취소된 방과 없는 방은 건너뛴다`() {
        val checked = lockedRoom()
        service.check(checked)
        val operatorCanceled = lockedRoom()
        jdbc.update("UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE id = ?", operatorCanceled)
        val canceledAtBefore = canceledAt(checked)

        assertThat(service.check(checked)).isEqualTo(CapacityCheckResult.SKIPPED)
        assertThat(service.check(operatorCanceled)).isEqualTo(CapacityCheckResult.SKIPPED)
        assertThat(service.check(999_999)).isEqualTo(CapacityCheckResult.SKIPPED)
        assertThat(canceledAt(checked)).isEqualTo(canceledAtBefore)
        assertThat(service.checkDueRooms()).isZero()
    }

    @Test
    fun `같은 방을 동시에 검사해도 한 번만 취소한다`() {
        val room = lockedRoom()
        reserve(room, "INTERVIEWEE")
        val pool = Executors.newFixedThreadPool(8)
        try {
            val results = (1..8).map { pool.submit<CapacityCheckResult> { service.check(room) } }.map { it.get() }

            assertThat(results.count { it == CapacityCheckResult.CANCELED }).isOne()
            assertThat(results.count { it == CapacityCheckResult.SKIPPED }).isEqualTo(7)
        } finally {
            pool.shutdown()
        }
    }

    @Test
    fun `마이그레이션 시점에 이미 마감된 방은 검사한 것으로 본다`() {
        // V15는 마감이 지난 방의 capacity_checked_at을 채운다. 같은 조건으로 확인한다
        val room = lockedRoom()
        jdbc.update(
            "UPDATE interview_room SET capacity_checked_at = starts_at - interval '1 hour' " +
                "WHERE starts_at - interval '1 hour' <= now()",
        )

        assertThat(service.checkDueRooms()).isZero()
        assertThat(canceledAt(room)).isNull()
    }

    // 도우미

    /** 마감이 1분 전에 지난 방 (시작은 59분 뒤) */
    private fun lockedRoom(): Long = insertRoom(Instant.now().plus(Duration.ofMinutes(59)))

    private fun insertRoom(startsAt: Instant): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('인원 검사 방', 'PERSONALITY', ?, ?::timestamptz - interval '2 days', 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            Timestamp.from(startsAt),
            Timestamp.from(startsAt),
        )!!

    private var memberSeq = 0

    /** 새 회원을 만들어 예약 하나를 넣는다. 회원 ID를 준다 */
    private fun reserve(
        room: Long,
        role: String,
        status: String = "RESERVED",
        memberStatus: String = "ACTIVE",
    ): Long {
        val member =
            jdbc.queryForObject(
                "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                    "VALUES ('m${memberSeq++}@example.com', '{bcrypt}h', 'MEMBER', '$memberStatus', now(), now()) RETURNING id",
                Long::class.java,
            )!!
        jdbc.insertSignupTickets(member)
        val reservation =
            jdbc.queryForObject(
                "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, ?, now(), now()) RETURNING id",
                Long::class.java,
                room,
                member,
                role,
                status,
                if (status == "CANCELED") "MEMBER" else null,
            )!!
        jdbc.insertReserveTicket(reservation)
        return member
    }

    private fun reservations(room: Long): List<String> =
        jdbc
            .queryForList(
                "SELECT status || '/' || coalesce(cancel_reason, 'null') FROM reservation WHERE room_id = ?",
                String::class.java,
                room,
            ).map {
                it
                    ?: ""
            }

    private fun canceledAt(room: Long): Timestamp? =
        jdbc.queryForObject("SELECT canceled_at FROM interview_room WHERE id = ?", Timestamp::class.java, room)

    private fun capacityCheckedAt(room: Long): Timestamp? =
        jdbc.queryForObject("SELECT capacity_checked_at FROM interview_room WHERE id = ?", Timestamp::class.java, room)
}
