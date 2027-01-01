package com.depromeet.core.reservation.service

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.insertReserveTicket
import com.depromeet.core.insertSignupTickets
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.notification.service.NotificationService
import com.depromeet.core.reservation.domain.EvaluationKeyword
import com.depromeet.core.reservation.domain.EvaluationKeywordGroup
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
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
import java.time.temporal.ChronoUnit
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 설계: docs/design/reservation.md 「면접 수명 주기」. 정책 INT-01, INT-04, INT-08, INT-11, MEM-11, TKT-02, EVL-01, DOC-05 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class InterviewLifecycleServiceTest {
    @Autowired lateinit var service: InterviewLifecycleService

    @Autowired lateinit var reservationService: ReservationService

    @Autowired lateinit var evaluationService: EvaluationService

    @Autowired lateinit var documentService: IntervieweeDocumentService

    @Autowired lateinit var participationService: ParticipationService

    @Autowired lateinit var memberRepository: MemberRepository

    @Autowired lateinit var roomRepository: InterviewRoomRepository

    @Autowired lateinit var reservationRepository: ReservationRepository

    @Autowired lateinit var notificationService: NotificationService

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @Autowired lateinit var jdbc: JdbcTemplate

    private var sequence = 0

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE evaluation_keyword, evaluation, reservation, interview_room, refresh_token, refresh_token_family, member " +
                "RESTART IDENTITY CASCADE",
        )
    }

    // ---------- 출석 ----------

    @Test
    fun `출석을 기록하고 다시 와도 처음 시각을 둔다`() {
        val room = room(startedAgo = 5)
        val member = member()
        reserve(room, member, INTERVIEWEE)
        val first = now().minusSeconds(60)

        assertThat(service.recordAttendance(room, member, first)).isEqualTo(LifecycleResult.OK)
        assertThat(service.recordAttendance(room, member, now())).isEqualTo(LifecycleResult.OK)

        assertThat(statusOf(room, member)).isEqualTo("ATTENDED")
        assertThat(column("reservation", "attended_at", member)).isEqualTo(Timestamp.from(first))
    }

    @Test
    fun `없는 방과 탈퇴한 회원의 출석은 NOT_FOUND다`() {
        val room = room(startedAgo = 5)
        val withdrawn = member()
        reserve(room, withdrawn, INTERVIEWEE)
        jdbc.update("UPDATE member SET status = 'WITHDRAWN' WHERE id = ?", withdrawn)

        assertThat(service.recordAttendance(999, withdrawn, now())).isEqualTo(LifecycleResult.NOT_FOUND)
        assertThat(service.recordAttendance(room, withdrawn, now())).isEqualTo(LifecycleResult.NOT_FOUND)
    }

    @Test
    fun `끝난 시각의 방과 노쇼로 확정된 예약의 출석은 CLOSED다`() {
        val ended = room(startedAgo = 50)
        val running = room(startedAgo = 20)
        val member = member()
        reserve(ended, member, INTERVIEWEE)
        reserve(running, member, INTERVIEWEE, status = "NO_SHOW")

        assertThat(service.recordAttendance(ended, member, now())).isEqualTo(LifecycleResult.CLOSED)
        assertThat(service.recordAttendance(running, member, now())).isEqualTo(LifecycleResult.CLOSED)
    }

    // ---------- 노쇼 확정 ----------

    @Test
    fun `진행할 수 있는 방은 미출석자만 노쇼로 바꾸고 경고를 쌓는다`() {
        val room = room(startedAgo = 12)
        val absent = member()
        val present = member()
        reserve(room, present, INTERVIEWEE, status = "ATTENDED")
        reserve(room, absent, INTERVIEWEE)
        reserve(room, member(), INTERVIEWER, status = "ATTENDED")
        reserve(room, member(), INTERVIEWER, status = "ATTENDED")

        assertThat(service.closeDueRooms()).isEqualTo(1)
        assertThat(service.closeDueRooms()).isZero()

        assertThat(statusOf(room, absent)).isEqualTo("NO_SHOW")
        assertThat(statusOf(room, present)).isEqualTo("ATTENDED")
        assertThat(canceledAt(room)).isNull()
        assertThat(warningCount(absent)).isEqualTo(1)
        assertThat(warningCount(present)).isZero()
        // 노쇼는 면접권을 돌려받지 않는다
        assertThat(reservationService.ticketBalance(absent)).isEqualTo(1)
    }

    @Test
    fun `인원이 모자라면 방을 취소하고 출석자만 돌려준다`() {
        val room = room(startedAgo = 12)
        val absent = member()
        val present = member()
        reserve(room, present, INTERVIEWEE, status = "ATTENDED")
        reserve(room, member(), INTERVIEWER, status = "ATTENDED")
        reserve(room, absent, INTERVIEWEE)

        service.closeDueRooms()

        assertThat(canceledAt(room)).isNotNull()
        assertThat(statusOf(room, present)).isEqualTo("CANCELED")
        assertThat(statusOf(room, absent)).isEqualTo("NO_SHOW")
        assertThat(reservationService.ticketBalance(present)).isEqualTo(2)
        assertThat(reservationService.ticketBalance(absent)).isEqualTo(1)
    }

    @Test
    fun `판정 시각 전이거나 마감 인원 검사를 하지 않은 방은 확정하지 않는다`() {
        val early = room(startedAgo = 10)
        val unchecked = room(startedAgo = 12, capacityChecked = false)
        val member = member()
        reserve(early, member, INTERVIEWEE)
        reserve(unchecked, member(), INTERVIEWEE)

        assertThat(service.closeDueRooms()).isZero()

        assertThat(statusOf(early, member)).isEqualTo("RESERVED")
    }

    @Test
    fun `앞선 방의 확정이 실패해도 뒤쪽 방은 확정한다`() {
        val failing = room(startedAgo = 30)
        val second = room(startedAgo = 20)
        val flaky =
            object : InterviewLifecycleService(
                roomRepository,
                reservationRepository,
                memberRepository,
                notificationService,
                Clock.systemUTC(),
                transactionManager,
            ) {
                override val batchSize: Int get() = 1

                override fun closeRoom(roomId: Long) = if (roomId == failing) error("확정 실패") else super.closeRoom(roomId)
            }

        assertThat(flaky.closeDueRooms()).isEqualTo(1)

        assertThat(canceledAt(second)).isNotNull()
        assertThat(canceledAt(failing)).isNull()
    }

    @Test
    fun `확정은 방 잠금을 쥔 출석 기록이 끝난 뒤의 상태로 판단한다`() {
        val room = room(startedAgo = 12)
        val member = member()
        reserve(room, member, INTERVIEWEE)
        val pool = Executors.newSingleThreadExecutor()
        try {
            val closing =
                TransactionTemplate(transactionManager).execute {
                    roomRepository.findByIdForUpdate(room)
                    val future = pool.submit(Callable { service.closeDueRooms() })
                    Thread.sleep(1_000)
                    jdbc.update("UPDATE reservation SET status = 'ATTENDED', attended_at = now() WHERE room_id = ?", room)
                    future
                }!!
            closing.get(10, TimeUnit.SECONDS)
        } finally {
            pool.shutdownNow()
        }

        assertThat(warningCount(member)).isZero()
    }

    @Test
    fun `경고 2회면 7일 제한하고 제한 중에는 늘리지 않으며 풀리면 1회부터 센다`() {
        val member = member()

        noShow(member)
        assertThat(statusAt(member)).isEqualTo(MemberStatus.ACTIVE)
        noShow(member)
        val until = column("member", "restricted_until", member, key = "id")!!
        assertThat(until.toInstant()).isBetween(now().plus(Duration.ofDays(6)), now().plus(Duration.ofDays(8)))
        assertThat(statusAt(member)).isEqualTo(MemberStatus.RESTRICTED)
        assertThatThrownBy { reservationService.create(member, room(startedAgo = -180), ReservationRole.INTERVIEWER) }
            .isInstanceOfSatisfying(BusinessException::class.java) {
                assertThat(it.errorCode).isEqualTo(ErrorCode.MEMBER_RESTRICTED)
            }
        noShow(member)
        assertThat(column("member", "restricted_until", member, key = "id")).isEqualTo(until)

        jdbc.update("UPDATE member SET restricted_until = now() - interval '1 second' WHERE id = ?", member)
        assertThat(statusAt(member)).isEqualTo(MemberStatus.ACTIVE)
        assertThat(memberRepository.findById(member).get().warningCountAt(now())).isZero()
        noShow(member)
        assertThat(warningCount(member)).isEqualTo(1)
        assertThat(column("member", "restricted_until", member, key = "id")).isNull()
    }

    // ---------- 중도 이탈 ----------

    @Test
    fun `중도 이탈은 노쇼로 바꾸고 경고를 한 번만 쌓는다`() {
        val room = room(startedAgo = 25)
        val member = member()
        reserve(room, member, INTERVIEWEE, status = "ATTENDED")

        assertThat(service.reportDropout(room, member, now())).isEqualTo(LifecycleResult.OK)
        assertThat(service.reportDropout(room, member, now())).isEqualTo(LifecycleResult.OK)

        assertThat(statusOf(room, member)).isEqualTo("NO_SHOW")
        assertThat(column("reservation", "dropped_out_at", member)).isNotNull()
        assertThat(warningCount(member)).isEqualTo(1)
    }

    @Test
    fun `방 취소가 먼저 온 이탈자는 환불을 되돌린다`() {
        val room = room(startedAgo = 25)
        val member = member()
        reserve(room, member, INTERVIEWEE, status = "ATTENDED")
        service.cancel(room, now())
        assertThat(reservationService.ticketBalance(member)).isEqualTo(2)

        assertThat(service.reportDropout(room, member, now())).isEqualTo(LifecycleResult.OK)

        assertThat(statusOf(room, member)).isEqualTo("NO_SHOW")
        assertThat(jdbc.queryForList("SELECT type FROM ticket_transaction WHERE member_id = ? ORDER BY id", String::class.java, member))
            .containsExactly("SIGNUP", "RESERVE", "REFUND", "REFUND_REVERSAL")
        assertThat(reservationService.ticketBalance(member)).isEqualTo(1)
    }

    @Test
    fun `예약이 없는 회원의 이탈은 NOT_FOUND다`() {
        assertThat(service.reportDropout(room(startedAgo = 25), member(), now())).isEqualTo(LifecycleResult.NOT_FOUND)
    }

    @Test
    fun `이탈한 면접자는 평가 대상에서 빠지고 이탈한 면접관은 서류를 계속 본다`() {
        val room = room(startedAgo = 25)
        val interviewee = member()
        val dropped = member()
        val interviewer = member()
        reserve(room, interviewee, INTERVIEWEE, status = "ATTENDED")
        reserve(room, dropped, INTERVIEWEE, status = "ATTENDED")
        reserve(room, interviewer, INTERVIEWER, status = "ATTENDED")

        service.reportDropout(room, dropped, now())
        service.reportDropout(room, interviewer, now())

        assertThat(documentService.list(interviewer, setOf(MemberRole.MEMBER), room)).hasSize(1)
        jdbc.update("UPDATE reservation SET status = 'ATTENDED', dropped_out_at = NULL WHERE member_id = ?", interviewer)
        assertThat(evaluationService.status(interviewer, setOf(MemberRole.MEMBER), room).interviewees).hasSize(1)
        assertThat(participationService.of(dropped).interviewee).isZero()
    }

    // ---------- 종료와 취소 ----------

    @Test
    fun `종료를 알리면 그때부터 평가표를 낼 수 있다`() {
        val room = room(startedAgo = 30)
        val interviewee = member()
        val interviewer = member()
        val intervieweeReservation = reserve(room, interviewee, INTERVIEWEE, status = "ATTENDED")
        reserve(room, interviewer, INTERVIEWER, status = "ATTENDED")
        val input =
            EvaluationInput(
                intervieweeReservation,
                listOf(EvaluationKeyword.entries.first { it.group == EvaluationKeywordGroup.GOOD }),
                listOf(EvaluationKeyword.entries.first { it.group == EvaluationKeywordGroup.IMPROVEMENT }),
                null,
            )
        val finished = now()

        assertThat(service.finish(room, finished)).isEqualTo(LifecycleResult.OK)
        assertThat(service.finish(room, finished.plusSeconds(60))).isEqualTo(LifecycleResult.OK)

        assertThat(jdbc.queryForObject("SELECT finished_at FROM interview_room WHERE id = ?", Timestamp::class.java, room))
            .isEqualTo(Timestamp.from(finished))
        assertThat(evaluationService.submit(interviewer, setOf(MemberRole.MEMBER), room, input).submittedCount).isEqualTo(1)
    }

    @Test
    fun `취소는 출석자만 돌려주고 미출석자는 노쇼 확정에 남긴다`() {
        val room = room(startedAgo = 12)
        val present = member()
        val absent = member()
        reserve(room, present, INTERVIEWEE, status = "ATTENDED")
        reserve(room, absent, INTERVIEWEE)

        assertThat(service.cancel(room, now())).isEqualTo(LifecycleResult.OK)
        assertThat(statusOf(room, absent)).isEqualTo("RESERVED")
        assertThat(service.finish(room, now())).isEqualTo(LifecycleResult.CLOSED)
        service.closeDueRooms()

        assertThat(statusOf(room, present)).isEqualTo("CANCELED")
        assertThat(statusOf(room, absent)).isEqualTo("NO_SHOW")
        assertThat(warningCount(absent)).isEqualTo(1)
    }

    // ---------- 헬퍼 ----------

    private fun now(): Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)

    /** 새 방 하나에서 [member]를 노쇼로 확정한다 */
    private fun noShow(member: Long) {
        val room = room(startedAgo = 12)
        reserve(room, member, INTERVIEWER)
        service.closeDueRooms()
    }

    /** [startedAgo]분 전에 시작한 방. 음수면 앞으로 시작한다 */
    private fun room(
        startedAgo: Long,
        capacityChecked: Boolean = true,
    ): Long {
        val startsAt = now().minus(Duration.ofMinutes(startedAgo))
        return jdbc.queryForObject(
            "INSERT INTO interview_room (title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, " +
                "capacity_checked_at, created_at, updated_at) VALUES ('방', 'PERSONALITY', ?, ?, 2, 2, ?, now(), now()) RETURNING id",
            Long::class.java,
            Timestamp.from(startsAt),
            Timestamp.from(startsAt.minus(Duration.ofDays(1))),
            if (capacityChecked && startedAgo > 0) Timestamp.from(startsAt) else null,
        )!!
    }

    private fun member(): Long =
        jdbc
            .queryForObject(
                "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, created_at, updated_at) " +
                    "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', ?, 1, now(), now()) RETURNING id",
                Long::class.java,
                "m${++sequence}@example.com",
                "회원$sequence",
            )!!
            .also(jdbc::insertSignupTickets)

    private fun reserve(
        room: Long,
        member: Long,
        role: String,
        status: String = "RESERVED",
    ): Long =
        jdbc
            .queryForObject(
                "INSERT INTO reservation (room_id, member_id, role, status, attended_at, created_at, updated_at) " +
                    "VALUES (?, ?, ?, ?, CASE WHEN ? = 'ATTENDED' THEN now() END, now(), now()) RETURNING id",
                Long::class.java,
                room,
                member,
                role,
                status,
                status,
            )!!
            .also(jdbc::insertReserveTicket)

    private fun statusOf(
        room: Long,
        member: Long,
    ): String? = jdbc.queryForObject("SELECT status FROM reservation WHERE room_id = ? AND member_id = ?", String::class.java, room, member)

    private fun column(
        table: String,
        column: String,
        id: Long,
        key: String = "member_id",
    ): Timestamp? = jdbc.queryForObject("SELECT $column FROM $table WHERE $key = ?", Timestamp::class.java, id)

    private fun canceledAt(room: Long): Timestamp? = column("interview_room", "canceled_at", room, key = "id")

    private fun warningCount(member: Long): Int =
        jdbc.queryForObject("SELECT warning_count FROM member WHERE id = ?", Int::class.java, member)!!

    private fun statusAt(member: Long): MemberStatus = memberRepository.findById(member).get().statusAt(now())

    private companion object {
        const val INTERVIEWEE = "INTERVIEWEE"
        const val INTERVIEWER = "INTERVIEWER"
    }
}
