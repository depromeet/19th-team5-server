package com.depromeet.core.notification

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.notification.service.NotificationService
import com.depromeet.core.notification.web.NotificationResponse
import com.depromeet.core.reservation.service.InterviewLifecycleService
import com.depromeet.core.reservation.service.InterviewRoomService
import com.depromeet.core.reservation.service.RoomCapacityService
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
import java.time.Duration
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** 설계: docs/design/notification.md 「방 취소: 취소와 같은 트랜잭션」. 정책 NTF-02 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class RoomCanceledNotificationTest {
    @Autowired lateinit var roomService: InterviewRoomService

    @Autowired lateinit var capacityService: RoomCapacityService

    @Autowired lateinit var lifecycleService: InterviewLifecycleService

    @Autowired lateinit var notificationService: NotificationService

    @Autowired lateinit var memberService: MemberService

    @Autowired lateinit var memberRepository: MemberRepository

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @Autowired lateinit var jdbc: JdbcTemplate

    private var sequence = 0

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
    }

    @Test
    fun `운영자 취소는 예약자 전원에게 알린다`() {
        val room = room(startsIn = Duration.ofDays(1))
        val interviewee = member().also { reserve(room, it, INTERVIEWEE) }
        val interviewer = member().also { reserve(room, it, INTERVIEWER) }

        roomService.cancel(member(), room)

        assertThat(rows())
            .containsExactlyInAnyOrder(Row(interviewee, "OPERATOR", true), Row(interviewer, "OPERATOR", null))
    }

    @Test
    fun `예약 마감 인원 미달도 알린다`() {
        val room = room(startsIn = Duration.ofMinutes(59))
        val interviewee = member().also { reserve(room, it, INTERVIEWEE) }

        capacityService.check(room)

        assertThat(rows()).containsExactly(Row(interviewee, "UNDERSTAFFED", true))
    }

    @Test
    fun `노쇼 확정 인원 미달은 노쇼자에게도 알린다`() {
        val room = room(startsIn = Duration.ofMinutes(-12))
        val attended = member().also { reserve(room, it, INTERVIEWEE, "ATTENDED") }
        val absentInterviewee = member().also { reserve(room, it, INTERVIEWEE) }
        val absentInterviewer = member().also { reserve(room, it, INTERVIEWER) }

        lifecycleService.closeRoom(room)

        assertThat(rows()).containsExactlyInAnyOrder(
            Row(attended, "UNDERSTAFFED", true),
            Row(absentInterviewee, "UNDERSTAFFED", false),
            Row(absentInterviewer, "UNDERSTAFFED", null),
        )
    }

    @Test
    fun `realtime 취소 보고도 알린다`() {
        val room = room(startsIn = Duration.ofMinutes(-30))
        val attended = member().also { reserve(room, it, INTERVIEWEE, "ATTENDED") }
        val droppedOut = member().also { reserve(room, it, INTERVIEWEE, "NO_SHOW") }
        val notArrived = member().also { reserve(room, it, INTERVIEWEE) }

        lifecycleService.cancel(room, Instant.now())

        val expected =
            arrayOf(
                Row(attended, "UNDERSTAFFED", true),
                Row(droppedOut, "UNDERSTAFFED", false),
                Row(notArrived, "UNDERSTAFFED", false),
            )
        assertThat(rows()).containsExactlyInAnyOrder(*expected)
        lifecycleService.closeRoom(room)
        assertThat(rows()).containsExactlyInAnyOrder(*expected)
    }

    @Test
    fun `취소 뒤에 온 이탈 보고는 환불 표시를 거둔다`() {
        val room = room(startsIn = Duration.ofMinutes(-30))
        val member = member().also { reserve(room, it, INTERVIEWEE, "ATTENDED") }
        lifecycleService.cancel(room, Instant.now())

        lifecycleService.reportDropout(room, member, Instant.now())

        assertThat(rows()).containsExactly(Row(member, "UNDERSTAFFED", false))
    }

    @Test
    fun `노쇼 확정 뒤에 온 이탈 보고도 환불 표시를 거둔다`() {
        val room = room(startsIn = Duration.ofMinutes(-12))
        val member = member().also { reserve(room, it, INTERVIEWEE, "ATTENDED") }
        lifecycleService.closeRoom(room)

        lifecycleService.reportDropout(room, member, Instant.now())

        assertThat(rows()).containsExactly(Row(member, "UNDERSTAFFED", false))
    }

    @Test
    fun `취소를 다시 보고해도 늘지 않는다`() {
        val room = room(startsIn = Duration.ofDays(1))
        val interviewee = member().also { reserve(room, it, INTERVIEWEE, "RESERVED") }
        val interviewer = member().also { reserve(room, it, INTERVIEWER, "RESERVED") }

        roomService.cancel(member(), room)
        lifecycleService.cancel(room, Instant.now())
        lifecycleService.closeRoom(room)

        assertThat(rows())
            .containsExactlyInAnyOrder(Row(interviewee, "OPERATOR", true), Row(interviewer, "OPERATOR", null))
    }

    @Test
    fun `탈퇴 변경이 DB에 나간 뒤의 취소는 기다렸다가 탈퇴 회원을 뺀다`() {
        val room = room(startsIn = Duration.ofDays(1))
        val member = member().also { reserve(room, it, INTERVIEWEE) }
        val admin = member()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val cancel =
                TransactionTemplate(transactionManager).execute {
                    memberService.lockForWithdrawal(member).withdraw(Instant.now())
                    // 이메일(unique)을 지우는 UPDATE가 나가면 행 잠금이 FOR UPDATE로 올라간다
                    memberRepository.flush()
                    val future = executor.submit { roomService.cancel(admin, room) }
                    awaitLockWait()
                    future
                }!!
            cancel.get(10, TimeUnit.SECONDS)
        } finally {
            executor.shutdownNow()
        }

        assertThat(notificationCount()).isZero()
    }

    @Test
    fun `탈퇴 변경이 DB에 나가기 전의 취소가 만든 알림은 탈퇴가 지운다`() {
        val room = room(startsIn = Duration.ofDays(1))
        val member = member().also { reserve(room, it, INTERVIEWEE) }
        val admin = member()
        val executor = Executors.newSingleThreadExecutor()
        try {
            TransactionTemplate(transactionManager).execute {
                memberService.lockForWithdrawal(member).withdraw(Instant.now())
                // 탈퇴 잠금만으로는 취소가 기다리지 않는다
                executor.submit { roomService.cancel(admin, room) }.get(10, TimeUnit.SECONDS)
                assertThat(notificationCount()).isOne()
                // AuthService.withdraw처럼 마지막에 알림을 지운다
                notificationService.deleteAllOf(member)
            }
        } finally {
            executor.shutdownNow()
        }

        assertThat(notificationCount()).isZero()
    }

    private fun notificationCount(): Long = jdbc.queryForObject("SELECT count(*) FROM notification", Long::class.java)!!

    @Test
    fun `방 취소 알림은 사유가 있어야 한다`() {
        val room = room(startsIn = Duration.ofDays(1))
        val member = member()
        val reservation = reserve(room, member, INTERVIEWEE)

        assertThatThrownBy {
            jdbc.update(
                "INSERT INTO notification (member_id, type, room_id, reservation_id, created_at) " +
                    "VALUES (?, 'ROOM_CANCELED', ?, ?, now())",
                member,
                room,
                reservation,
            )
        }.hasStackTraceContaining("ck_notification_cancel_reason")
    }

    private fun awaitLockWait() {
        val deadline = System.nanoTime() + Duration.ofSeconds(10).toNanos()
        // 다른 연결이 잠금을 기다릴 때까지
        while (jdbc.queryForObject("SELECT count(*) FROM pg_locks WHERE NOT granted", Long::class.java)!! == 0L) {
            check(System.nanoTime() < deadline) { "잠금 대기가 생기지 않았다" }
            Thread.sleep(20)
        }
    }

    @Test
    fun `본인이 취소한 사람과 탈퇴한 회원은 뺀다`() {
        val room = room(startsIn = Duration.ofDays(1))
        reserve(room, member(), INTERVIEWEE, "CANCELED", "MEMBER")
        reserve(room, member("WITHDRAWN"), INTERVIEWEE)

        roomService.cancel(member(), room)

        assertThat(rows()).isEmpty()
    }

    @Test
    fun `취소 후 다시 예약한 회원은 새 예약으로 한 번 받는다`() {
        val room = room(startsIn = Duration.ofDays(1))
        val member = member()
        reserve(room, member, INTERVIEWEE, "CANCELED", "MEMBER")
        val again = reserve(room, member, INTERVIEWEE)

        roomService.cancel(member(), room)

        assertThat(jdbc.queryForList("SELECT reservation_id FROM notification", Long::class.java)).containsExactly(again)
    }

    @Test
    fun `진행하는 방은 알림이 없다`() {
        val locked = room(startsIn = Duration.ofMinutes(59))
        repeat(2) { reserve(locked, member(), INTERVIEWEE) }
        reserve(locked, member(), INTERVIEWER)
        val started = room(startsIn = Duration.ofMinutes(-12))
        repeat(2) { reserve(started, member(), INTERVIEWEE, "ATTENDED") }
        reserve(started, member(), INTERVIEWER, "ATTENDED")

        capacityService.check(locked)
        lifecycleService.closeRoom(started)

        assertThat(rows()).isEmpty()
    }

    @Test
    fun `알림 저장이 실패하면 취소도 롤백한다`() {
        val room = room(startsIn = Duration.ofDays(1))
        reserve(room, member(), INTERVIEWEE)
        val admin = member()
        jdbc.execute(
            "CREATE FUNCTION fail_notification() RETURNS trigger LANGUAGE plpgsql AS " +
                "'BEGIN RAISE EXCEPTION ''notification blocked''; END'",
        )
        jdbc.execute("CREATE TRIGGER fail_notification BEFORE INSERT ON notification FOR EACH ROW EXECUTE FUNCTION fail_notification()")
        try {
            assertThatThrownBy { roomService.cancel(admin, room) }.hasStackTraceContaining("notification blocked")
        } finally {
            jdbc.execute("DROP TRIGGER fail_notification ON notification")
            jdbc.execute("DROP FUNCTION fail_notification()")
        }

        assertThat(jdbc.queryForObject("SELECT canceled_at FROM interview_room WHERE id = ?", Timestamp::class.java, room)).isNull()
        assertThat(jdbc.queryForList("SELECT status FROM reservation", String::class.java)).containsExactly("RESERVED")
    }

    private data class Row(
        val memberId: Long,
        val cancelReason: String,
        val ticketRefunded: Boolean?,
    )

    private fun rows(): List<Row> =
        jdbc
            .queryForList("SELECT member_id FROM notification", Long::class.java)
            .filterNotNull()
            .distinct()
            .flatMap { memberId ->
                notificationService.list(memberId, setOf(MemberRole.MEMBER)).items.map {
                    val response = NotificationResponse.from(it)
                    Row(memberId, response.cancelReason!!.name, response.ticketRefunded)
                }
            }

    private fun room(startsIn: Duration): Long {
        val startsAt = Timestamp.from(Instant.now().plus(startsIn))
        return jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('알림 방', 'PERSONALITY', ?, ?::timestamptz - interval '2 days', 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            startsAt,
            startsAt,
        )!!
    }

    private fun member(status: String = "ACTIVE"): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', ?, now(), now()) RETURNING id",
            Long::class.java,
            "m${sequence++}@example.com",
            status,
        )!!

    private fun reserve(
        room: Long,
        member: Long,
        role: String,
        status: String = "RESERVED",
        cancelReason: String? = null,
    ): Long =
        jdbc.queryForObject(
            // 출석한 예약은 attended_at이 있어야 인원 검사에 센다
            "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, attended_at, created_at, updated_at) " +
                "VALUES (?, ?, ?, ?, ?, CASE WHEN ? = 'ATTENDED' THEN now() END, now(), now()) RETURNING id",
            Long::class.java,
            room,
            member,
            role,
            status,
            cancelReason,
            status,
        )!!

    private companion object {
        const val INTERVIEWEE = "INTERVIEWEE"
        const val INTERVIEWER = "INTERVIEWER"
    }
}
