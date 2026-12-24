package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.AuthService
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.insertReserveTicket
import com.depromeet.core.insertSignupTickets
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.service.InterviewRoomService
import com.depromeet.core.reservation.service.ReservationService
import com.depromeet.core.resume.service.CoverLetterService
import com.depromeet.core.resume.service.ExperienceService
import com.depromeet.core.resume.service.PortfolioService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.sql.SQLException
import java.sql.Timestamp
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.temporal.ChronoUnit
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/**
 * 예약의 잠금 순서(회원 행 → 방 행, ADR-0036)와 면접권 내역(ADR-0063)이 동시 요청에서도 맞는지 실제 DB로 확인한다.
 * 설계: docs/design/reservation.md 「예약과 면접권 · 테스트 · 동시성」. 교착(40P01), 정원 초과, 음수 잔액이 0건이어야 한다.
 * 스레드를 한꺼번에 풀어 요청을 겹친다. 겹침이 얼마나 일어났는지와 무관하게 끝 상태는 같아야 한다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class ReservationConcurrencyTest {
    @Autowired lateinit var service: ReservationService

    @Autowired lateinit var roomService: InterviewRoomService

    @Autowired lateinit var authService: AuthService

    @Autowired lateinit var memberRepository: MemberRepository

    @Autowired lateinit var reservationRepository: ReservationRepository

    @Autowired lateinit var roomRepository: InterviewRoomRepository

    @Autowired lateinit var memberService: MemberService

    @Autowired lateinit var experienceService: ExperienceService

    @Autowired lateinit var coverLetterService: CoverLetterService

    @Autowired lateinit var portfolioService: PortfolioService

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var dataSource: DataSource

    private var adminId = 0L
    private var seq = 0

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE reservation, interview_room, experience, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        adminId = insertMember(role = "ADMIN", withExperience = false)
    }

    @Test
    fun `마지막 자리에 여럿이 동시에 오면 하나만 되고 나머지는 ROOM_FULL`() {
        repeat(3) {
            val room = insertRoom(interviewee = 2)
            val taken = insertMember()
            insertReservation(room, taken, "INTERVIEWEE")
            val contenders = List(8) { insertMember() }

            val results = race(contenders.map { id -> { service.create(id, room, ReservationRole.INTERVIEWEE) } })

            assertThat(results.count { it.isSuccess }).isEqualTo(1)
            assertThat(results.filter { it.isFailure }.map { codeOf(it) }).containsOnly(ErrorCode.ROOM_FULL)
            assertThat(activeCount(room, "INTERVIEWEE")).isEqualTo(2)
        }
    }

    @Test
    fun `면접권 1장으로 두 방에 동시에 면접자 예약하면 하나만 되고 잔액은 0이다`() {
        val member = insertMember()
        insertReservation(insertRoom(daysLater(2)), member, "INTERVIEWEE", status = "ATTENDED") // 이미 1장 씀 → 잔액 1
        val roomA = insertRoom(daysLater(3))
        val roomB = insertRoom(daysLater(4))
        assertThat(balance(member)).isEqualTo(1)

        val results =
            race(
                listOf(
                    { service.create(member, roomA, ReservationRole.INTERVIEWEE) },
                    { service.create(member, roomB, ReservationRole.INTERVIEWEE) },
                ),
            )

        assertThat(results.count { it.isSuccess }).isEqualTo(1)
        assertThat(results.filter { it.isFailure }.map { codeOf(it) }).containsExactly(ErrorCode.NOT_ENOUGH_TICKETS)
        assertThat(balance(member)).isZero()
    }

    @Test
    fun `같은 회원이 시간이 겹치는 두 방에 동시에 예약하면 하나만 되고 ALREADY_RESERVED`() {
        val member = insertMember()
        val start = daysLater(3)
        val roomA = insertRoom(start)
        val roomB = insertRoom(start.plus(Duration.ofMinutes(15)))

        val results =
            race(
                listOf(
                    { service.create(member, roomA, ReservationRole.INTERVIEWEE) },
                    { service.create(member, roomB, ReservationRole.INTERVIEWEE) },
                ),
            )

        assertThat(results.count { it.isSuccess }).isEqualTo(1)
        assertThat(results.filter { it.isFailure }.map { codeOf(it) }).containsExactly(ErrorCode.ALREADY_RESERVED)
        assertThat(balance(member)).isEqualTo(1)
    }

    @Test
    fun `본인 취소와 방 취소가 같은 예약에 동시에 와도 둘 다 성공하고 환불은 한 번이다`() {
        repeat(10) {
            val member = insertMember()
            val room = insertRoom()
            val id = service.create(member, room, ReservationRole.INTERVIEWEE).reservation.id!!
            assertThat(balance(member)).isEqualTo(1)

            val results =
                race(
                    listOf(
                        { service.cancel(member, id) },
                        { roomService.cancel(adminId, room, "점검") },
                    ),
                )

            assertThat(results.filter { it.isFailure }).isEmpty()
            assertThat(statusOf(id)).isEqualTo("CANCELED")
            assertThat(balance(member)).isEqualTo(2)
        }
    }

    @Test
    fun `같은 회원의 예약과 운영자 방 취소가 겹쳐도 교착이 없고 예약은 409다`() {
        repeat(10) {
            val member = insertMember()
            val room = insertRoom()
            service.create(member, room, ReservationRole.INTERVIEWEE) // 이미 예약한 방을 다시 누르는 중복 클릭

            val results =
                race(
                    listOf(
                        { service.create(member, room, ReservationRole.INTERVIEWEE) },
                        { roomService.cancel(adminId, room, "점검") },
                    ),
                )

            assertNoDeadlock(results)
            assertThat(codeOf(results[0])).isIn(ErrorCode.ALREADY_RESERVED, ErrorCode.RESERVATION_LOCKED)
            assertThat(results[1].isSuccess).isTrue()
            assertThat(balance(member)).isEqualTo(2)
        }
    }

    @Test
    fun `예약과 방 취소가 겹치면 취소된 방에 RESERVED 예약이 남지 않고 면접권은 정확하다`() {
        repeat(10) {
            val member = insertMember()
            val room = insertRoom()

            val results =
                race(
                    listOf(
                        { service.create(member, room, ReservationRole.INTERVIEWEE) },
                        { roomService.cancel(adminId, room, "점검") },
                    ),
                )

            assertNoDeadlock(results)
            assertThat(results[1].isSuccess).isTrue()
            // 예약이 먼저면 방 취소가 그 예약을 CANCELED로 바꾼다. 방 취소가 먼저면 예약은 409다
            if (results[0].isFailure) assertThat(codeOf(results[0])).isEqualTo(ErrorCode.RESERVATION_LOCKED)
            assertThat(
                jdbc.queryForObject("SELECT count(*) FROM reservation WHERE room_id = $room AND status = 'RESERVED'", Int::class.java),
            ).isZero()
            assertThat(balance(member)).isEqualTo(2)
        }
    }

    @Test
    fun `같은 회원의 예약과 탈퇴가 겹쳐도 교착이 없다 - 탈퇴가 먼저면 401, 예약이 먼저면 예약 행이 남는다`() {
        repeat(10) {
            val member = insertMember()
            val room = insertRoom()

            val results =
                race(
                    listOf(
                        { service.create(member, room, ReservationRole.INTERVIEWEE) },
                        { authService.withdraw(member) },
                    ),
                )

            assertNoDeadlock(results)
            assertThat(results[1].isSuccess).isTrue()
            if (results[0].isFailure) assertThat(codeOf(results[0])).isEqualTo(ErrorCode.INVALID_TOKEN)
            assertThat(jdbc.queryForObject("SELECT status FROM member WHERE id = $member", String::class.java)).isEqualTo("WITHDRAWN")
            val kept = jdbc.queryForObject("SELECT count(*) FROM reservation WHERE room_id = $room", Int::class.java)
            assertThat(kept).isEqualTo(if (results[0].isSuccess) 1 else 0)
            // 탈퇴한 회원의 예약은 자리를 차지하지 않는다 (ACC-13)
            assertThat(activeCount(room, "INTERVIEWEE")).isZero()
        }
    }

    // ---- 잠금 모드 ----

    @Test
    fun `예약이 잡는 회원 행 잠금은 FOR NO KEY UPDATE다 - KEY SHARE는 함께 잡히고 SHARE와 같은 잠금은 기다린다`() {
        val member = insertMember()
        TransactionTemplate(transactionManager).executeWithoutResult {
            checkNotNull(memberRepository.findByIdForReservation(member))

            assertThat(canLock(member, "FOR KEY SHARE")).describedAs("방 취소의 FK 확인(KEY SHARE)과 함께 잡혀야 한다").isTrue()
            assertThat(canLock(member, "FOR SHARE")).describedAs("서류 쓰기(SHARE)는 기다려야 한다").isFalse()
            assertThat(canLock(member, "FOR NO KEY UPDATE")).describedAs("다른 예약은 기다려야 한다").isFalse()
            assertThat(canLock(member, "FOR UPDATE")).describedAs("탈퇴(UPDATE)는 기다려야 한다").isFalse()
        }
    }

    @Test
    fun `운영자 방 취소는 회원 행이 FOR NO KEY UPDATE로 잠겨 있어도 기다리지 않는다`() {
        val member = insertMember()
        val room = insertRoom()
        val id = service.create(member, room, ReservationRole.INTERVIEWEE).reservation.id!!
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.execute("SELECT id FROM member WHERE id = $member FOR NO KEY UPDATE") }
                // 방 취소가 회원 행을 FOR UPDATE나 UPDATE로 건드렸다면 여기서 rollback 전까지 끝나지 않는다
                pool.submit(Callable { roomService.cancel(adminId, room, "점검") }).get(5, TimeUnit.SECONDS)
                conn.rollback()
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(statusOf(id)).isEqualTo("CANCELED")
    }

    @Test
    fun `취소 요청은 회원 행이 FOR NO KEY UPDATE로 잠겨 있어도 기다리지 않는다`() {
        val member = insertMember()
        val room = insertRoom()
        val id = service.create(member, room, ReservationRole.INTERVIEWEE).reservation.id!!
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.execute("SELECT id FROM member WHERE id = $member FOR NO KEY UPDATE") }
                pool.submit(Callable { service.cancel(member, id) }).get(5, TimeUnit.SECONDS)
                conn.rollback()
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(statusOf(id)).isEqualTo("CANCELED")
    }

    @Test
    fun `취소 요청은 방 행을 FOR UPDATE로 잠근 뒤 판단한다 - 방 행이 잠긴 동안 기다린다`() {
        // 마감 뒤 인원 검사(RoomCapacityService)와 같은 잠금이다 (ADR-0049)
        val member = insertMember()
        val room = insertRoom()
        val id = service.create(member, room, ReservationRole.INTERVIEWEE).reservation.id!!
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.execute("SELECT id FROM interview_room WHERE id = $room FOR UPDATE") }
                val future = pool.submit(Callable { service.cancel(member, id) })
                awaitLockWaiter()
                assertThat(future.isDone).describedAs("취소가 방 행 잠금에서 기다려야 한다").isFalse()
                conn.commit()
                future.get(10, TimeUnit.SECONDS)
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(statusOf(id)).isEqualTo("CANCELED")
    }

    @Test
    fun `예약은 방 행을 FOR UPDATE로 잠근 뒤 판단한다 - 방 행이 잠긴 동안 기다린다`() {
        val member = insertMember()
        val room = insertRoom()
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.execute("SELECT id FROM interview_room WHERE id = $room FOR UPDATE") }
                val future = pool.submit(Callable { runCatching { service.create(member, room, ReservationRole.INTERVIEWER) } })
                awaitLockWaiter()
                assertThat(future.isDone).describedAs("예약이 방 행 잠금에서 기다려야 한다").isFalse()
                // 방을 취소해 커밋한다. 기다리던 예약은 취소된 방을 읽고 409여야 한다
                conn.createStatement().use {
                    it.executeUpdate("UPDATE interview_room SET canceled_at = now(), cancel_reason = 'OPERATOR' WHERE id = $room")
                }
                conn.commit()
                assertThat(codeOf(future.get(10, TimeUnit.SECONDS))).isEqualTo(ErrorCode.RESERVATION_LOCKED)
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation", Int::class.java)).isZero()
    }

    @Test
    fun `탈퇴가 회원 행을 잡은 사이 예약이 오면 기다렸다가 401이고 예약 행이 없다`() {
        val member = insertMember()
        val room = insertRoom()
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.execute("SELECT id FROM member WHERE id = $member FOR UPDATE") }
                val future = pool.submit(Callable { runCatching { service.create(member, room, ReservationRole.INTERVIEWER) } })
                awaitLockWaiter()
                assertThat(future.isDone).describedAs("예약이 회원 행 잠금에서 기다려야 한다").isFalse()
                conn.createStatement().use {
                    it.executeUpdate("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = $member")
                }
                conn.commit()
                assertThat(codeOf(future.get(10, TimeUnit.SECONDS))).isEqualTo(ErrorCode.INVALID_TOKEN)
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation", Int::class.java)).isZero()
    }

    @Test
    fun `예약 서비스는 잠금을 잡은 뒤의 시각으로 마감을 판단한다 - 대기 중에 마감 시각이 지나면 409`() {
        // 방 시작은 그대로 두고 시계만 움직인다. 잠금 앞에서 시각을 읽는 구현은 예약을 허용하고, 잠금 뒤에 읽는 구현만 거절한다
        // DB는 마이크로초까지 저장한다. 더 정밀한 시각은 반올림돼 마감 경계가 어긋날 수 있다
        val startsAt = Instant.now().truncatedTo(ChronoUnit.MICROS).plus(Duration.ofMinutes(90))
        val clock = SettableClock(startsAt.minus(Duration.ofMinutes(80)))
        val clocked =
            ReservationService(
                reservationRepository,
                roomRepository,
                memberRepository,
                memberService,
                experienceService,
                coverLetterService,
                portfolioService,
                clock,
                transactionManager,
            )
        val member = insertMember()
        val room = insertRoom(startsAt = startsAt)
        val pool = Executors.newSingleThreadExecutor()
        try {
            dataSource.connection.use { conn ->
                conn.autoCommit = false
                conn.createStatement().use { it.execute("SELECT id FROM interview_room WHERE id = $room FOR UPDATE") }
                val future = pool.submit(Callable { runCatching { clocked.create(member, room, ReservationRole.INTERVIEWER) } })
                awaitLockWaiter()
                assertThat(future.isDone).describedAs("예약이 방 행 잠금에서 기다려야 한다").isFalse()
                // 요청이 기다리는 동안 마감 시각(시작 1시간 전 정각)이 됐다
                clock.now = startsAt.minus(RoomStatus.LOCK_BEFORE_START)
                conn.commit()
                assertThat(codeOf(future.get(10, TimeUnit.SECONDS))).isEqualTo(ErrorCode.RESERVATION_LOCKED)
            }
        } finally {
            pool.shutdownNow()
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM reservation", Int::class.java)).isZero()
    }

    // ---- 도우미 ----

    /** 테스트가 중간에 시각을 옮길 수 있는 시계 */
    private class SettableClock(
        @Volatile var now: Instant,
    ) : Clock() {
        override fun getZone(): ZoneId = ZoneOffset.UTC

        override fun withZone(zone: ZoneId): Clock = this

        override fun instant(): Instant = now
    }

    /** 스레드를 모두 세워 놓고 한꺼번에 풀어 요청을 겹친다. 결과는 [tasks] 순서와 같다 */
    private fun <T> race(tasks: List<() -> T>): List<Result<T>> {
        val pool = Executors.newFixedThreadPool(tasks.size)
        val ready = CountDownLatch(tasks.size)
        val go = CountDownLatch(1)
        try {
            val futures =
                tasks.map { task ->
                    pool.submit(
                        Callable {
                            ready.countDown()
                            go.await()
                            runCatching(task)
                        },
                    )
                }
            check(ready.await(10, TimeUnit.SECONDS))
            go.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun codeOf(result: Result<*>): ErrorCode {
        val e = result.exceptionOrNull()
        check(e is BusinessException) { "BusinessException이 아닌 실패: $e" }
        return e.errorCode
    }

    /** 교착(40P01)이나 DB 오류가 섞이면 실패한다. 업무 오류(BusinessException)만 허용한다 */
    private fun assertNoDeadlock(results: List<Result<*>>) {
        for (e in results.mapNotNull { it.exceptionOrNull() }) {
            val chain = generateSequence(e) { it.cause }.toList()
            assertThat(chain.filterIsInstance<SQLException>().map { it.sqlState }).doesNotContain("40P01")
            assertThat(e).describedAs("업무 오류가 아닌 실패: $e").isInstanceOf(BusinessException::class.java)
        }
    }

    private fun canLock(
        memberId: Long,
        mode: String,
    ): Boolean =
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            try {
                conn.createStatement().use {
                    it.execute("SET LOCAL lock_timeout = '300ms'")
                    it.execute("SELECT id FROM member WHERE id = $memberId $mode")
                }
                true
            } catch (e: SQLException) {
                assertThat(e.sqlState).describedAs("잠금 시간 초과여야 한다").isEqualTo("55P03")
                false
            } finally {
                conn.rollback()
            }
        }

    private fun awaitLockWaiter() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Int::class.java)!! == 0) {
            check(System.nanoTime() < deadline) { "요청이 10초 안에 잠금에 닿지 않았다" }
            Thread.sleep(20)
        }
    }

    private fun insertMember(
        role: String = "MEMBER",
        withExperience: Boolean = true,
    ): Long {
        val n = ++seq
        val id =
            jdbc.queryForObject(
                "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                    "VALUES ('m$n@example.com', '{bcrypt}h', '$role', 'ACTIVE', '회원$n', 1, 'UNDER_1Y', now(), now()) RETURNING id",
                Long::class.java,
            )!!
        jdbc.insertSignupTickets(id)
        if (withExperience) {
            jdbc.update(
                "INSERT INTO experience (member_id, title, role, description, start_month, created_at, updated_at) " +
                    "VALUES (?, 't', 'r', 'd', DATE '2024-03-01', now(), now())",
                id,
            )
        }
        return id
    }

    private fun insertRoom(
        startsAt: Instant = daysLater(3),
        interviewee: Int = 2,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('방', 'PERSONALITY', ?, now() - interval '2 days', ?, 2, now(), now()) RETURNING id",
            Long::class.java,
            Timestamp.from(startsAt),
            interviewee,
        )!!

    private fun insertReservation(
        roomId: Long,
        memberId: Long,
        role: String,
        status: String = "RESERVED",
    ) = jdbc
        .queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) VALUES (?, ?, ?, ?, now(), now()) RETURNING id",
            Long::class.java,
            roomId,
            memberId,
            role,
            status,
        )!!
        .also(jdbc::insertReserveTicket)

    private fun balance(memberId: Long): Int = service.ticketBalance(memberId)

    private fun statusOf(id: Long): String = jdbc.queryForObject("SELECT status FROM reservation WHERE id = $id", String::class.java)!!

    /** 자리를 차지하는 예약 수(취소·탈퇴 제외). 서비스의 자리 셈과 같다 */
    private fun activeCount(
        roomId: Long,
        role: String,
    ): Int =
        jdbc.queryForObject(
            "SELECT count(*) FROM reservation v JOIN member m ON m.id = v.member_id " +
                "WHERE v.room_id = ? AND v.role = ? AND v.status <> 'CANCELED' AND m.status <> 'WITHDRAWN'",
            Int::class.java,
            roomId,
            role,
        )!!

    private fun daysLater(days: Long): Instant = Instant.now().plus(Duration.ofDays(days)).truncatedTo(java.time.temporal.ChronoUnit.MICROS)
}
