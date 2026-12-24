package com.depromeet.core.reservation.repository

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.RoomCancelReason
import com.depromeet.core.reservation.domain.RoomType
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.transaction.support.TransactionTemplate
import java.time.Duration
import java.time.Instant

@Import(TestcontainersConfiguration::class)
@SpringBootTest
class InterviewRoomRepositoryTest {
    @Autowired
    lateinit var repository: InterviewRoomRepository

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var tx: TransactionTemplate

    private val now = Instant.parse("2026-12-03T00:00:00Z")
    private val dayStart = Instant.parse("2026-12-03T05:00:00Z")
    private val dayEnd = dayStart.plus(Duration.ofDays(1))

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
    }

    private fun room(
        startsAt: Instant,
        opensAt: Instant = now,
    ) = repository.save(InterviewRoom("방", RoomType.PERSONALITY, startsAt, opensAt, 2, 1, now))

    private fun member(email: String): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                "VALUES ('$email', '{bcrypt}h', 'MEMBER', 'ACTIVE', now(), now()) RETURNING id",
            Long::class.java,
        )!!

    private fun reserve(
        roomId: Long,
        memberId: Long,
        role: String,
        status: String = "RESERVED",
    ) = jdbc.update(
        "INSERT INTO reservation (room_id, member_id, role, status, cancel_reason, created_at, updated_at) " +
            "VALUES (?, ?, ?, ?, ?, now(), now())",
        roomId,
        memberId,
        role,
        status,
        if (status == "CANCELED") "ROOM_CANCELED" else null,
    )

    private fun listed() = repository.findListed(dayStart, dayEnd, now).map { it.id }

    @Test
    fun `하루 범위 안의 방만 시작 시각 순으로 찾고 같으면 id 순이다`() {
        val late = room(dayStart.plus(Duration.ofHours(12)))
        val earlyA = room(dayStart.plus(Duration.ofHours(3)))
        val earlyB = room(dayStart.plus(Duration.ofHours(3)))
        room(dayStart.minusSeconds(1)) // 전날
        room(dayEnd) // 다음 날 00:00은 다음 날이다

        assertThat(listed()).containsExactly(earlyA.id, earlyB.id, late.id)
    }

    @Test
    fun `공개 전과 취소된 방은 목록에서 빠진다`() {
        val visible = room(dayStart.plus(Duration.ofHours(5)))
        room(dayStart.plus(Duration.ofHours(5)), opensAt = now.plusSeconds(1)) // 공개 전
        val canceled = room(dayStart.plus(Duration.ofHours(5)))
        tx.executeWithoutResult { repository.findByIdForUpdate(canceled.id!!)!!.cancel(RoomCancelReason.OPERATOR, now) }

        assertThat(listed()).containsExactly(visible.id)
    }

    @Test
    fun `예약 마감이 지난 방과 이미 시작한 방도 목록에 나온다`() {
        val queryNow = dayStart.plus(Duration.ofHours(1))
        val past = room(queryNow.minus(Duration.ofMinutes(30))) // 이미 시작
        val locked = room(queryNow.plus(Duration.ofHours(1))) // 정확히 1시간 뒤 시작 = LOCKED
        val open = room(queryNow.plus(Duration.ofHours(1)).plusSeconds(1))

        val ids = repository.findListed(dayStart, dayEnd, queryNow).map { it.id }

        assertThat(ids).containsExactly(past.id, locked.id, open.id)
    }

    @Test
    fun `공개 시각이 지금이면 보인다`() {
        val r = room(dayStart.plus(Duration.ofHours(5)), opensAt = now)
        assertThat(listed()).containsExactly(r.id)
    }

    @Test
    fun `자리 수는 취소되지 않은 예약만 방과 역할별로 센다`() {
        val a = room(dayStart.plus(Duration.ofHours(5)))
        val b = room(dayStart.plus(Duration.ofHours(6)))
        val m1 = member("1@e.com")
        val m2 = member("2@e.com")
        val m3 = member("3@e.com")
        reserve(a.id!!, m1, "INTERVIEWEE")
        reserve(a.id!!, m2, "INTERVIEWEE", "NO_SHOW") // 노쇼도 자리를 차지한다
        reserve(a.id!!, m3, "INTERVIEWER")
        reserve(b.id!!, m1, "INTERVIEWEE", "CANCELED")

        val counts = repository.seatCounts(listOf(a.id!!, b.id!!)).associate { (it.roomId to it.role) to it.taken }

        assertThat(counts).containsExactlyInAnyOrderEntriesOf(
            mapOf((a.id!! to "INTERVIEWEE") to 2L, (a.id!! to "INTERVIEWER") to 1L),
        )
    }

    @Test
    fun `탈퇴한 회원의 예약은 자리 수에서 빠진다`() {
        val a = room(dayStart.plus(Duration.ofHours(5)))
        val stays = member("stay@e.com")
        val leaves = member("leave@e.com")
        reserve(a.id!!, stays, "INTERVIEWEE")
        reserve(a.id!!, leaves, "INTERVIEWEE")
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL WHERE id = ?", leaves)

        val counts = repository.seatCounts(listOf(a.id!!)).associate { (it.roomId to it.role) to it.taken }

        assertThat(counts).containsExactlyEntriesOf(mapOf((a.id!! to "INTERVIEWEE") to 1L))
    }

    @Test
    fun `취소는 처음 시각을 유지하고 저장 후 다시 읽힌다`() {
        val r = room(dayStart.plus(Duration.ofHours(5)))
        tx.executeWithoutResult { repository.findByIdForUpdate(r.id!!)!!.cancel(RoomCancelReason.OPERATOR, now) }
        tx.executeWithoutResult { repository.findByIdForUpdate(r.id!!)!!.cancel(RoomCancelReason.OPERATOR, now.plusSeconds(60)) }

        val reloaded = repository.findById(r.id!!).get()
        assertThat(reloaded.canceledAt).isEqualTo(now)
        assertThat(reloaded.intervieweeSeats.toInt()).isEqualTo(2)
        assertThat(reloaded.startsAt).isEqualTo(dayStart.plus(Duration.ofHours(5)))
    }
}
