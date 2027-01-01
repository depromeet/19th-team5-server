package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.reservation.domain.EvaluationKeyword
import com.depromeet.core.reservation.service.EvaluationInput
import com.depromeet.core.reservation.service.EvaluationService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.Duration
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 같은 면접관의 제출이 겹쳐도 평가표와 면접권 지급이 어긋나지 않는지 본다 (ADR-0040).
 * 제출 구간에 들어가려고 방이 32분 전에 시작한 것으로 둔다(마감까지 3분 남음).
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class EvaluationConcurrencyTest {
    @Autowired lateinit var service: EvaluationService

    @Autowired lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE evaluation_keyword, evaluation, reservation, interview_room, refresh_token, refresh_token_family, member " +
                "RESTART IDENTITY CASCADE",
        )
    }

    @Test
    fun `같은 면접관이 두 면접자를 동시에 내도 면접권은 정확히 한 번 받는다`() {
        repeat(TRIALS) { trial ->
            val scene = scene(trial, intervieweeCount = 2)

            val results = race(scene.targets.map { target -> { submit(scene, target) } })

            assertThat(results.filterIsInstance<Result.Ok>()).hasSize(2)
            assertThat(evaluationCount(scene.interviewerReservation)).isEqualTo(2)
            assertThat(rewardGrants(results)).withFailMessage { "시도 $trial: 지급 횟수 ${rewardGrants(results)}" }.isEqualTo(1)
            assertThat(rewardedAt(scene.interviewerReservation)).isNotNull()
        }
    }

    @Test
    fun `같은 면접자에게 동시에 두 번 내면 하나만 저장되고 나머지는 ALREADY_EVALUATED`() {
        repeat(TRIALS) { trial ->
            val scene = scene(trial, intervieweeCount = 1)
            val target = scene.targets.single()

            val results = race(listOf({ submit(scene, target) }, { submit(scene, target) }))

            assertThat(results.filterIsInstance<Result.Ok>()).hasSize(1)
            val failures = results.filterIsInstance<Result.Failed>()
            assertThat(failures).hasSize(1)
            assertThat(failures.single().code).isEqualTo(ErrorCode.ALREADY_EVALUATED)
            assertThat(evaluationCount(scene.interviewerReservation)).isEqualTo(1)
            assertThat(rewardGrants(results)).isEqualTo(1)
        }
    }

    @Test
    fun `다른 면접관의 제출은 서로 기다리지 않고 각자 받는다`() {
        val scene = scene(0, intervieweeCount = 1)
        val other = insertMember("other@example.com")
        val otherReservation = insertReservation(scene.room, other, "INTERVIEWER")
        val target = scene.targets.single()

        val results =
            race(
                listOf(
                    { submit(scene, target) },
                    { service.submit(other, MEMBER, scene.room, input(target)).let { Result.Ok(it.ticketGranted) } },
                ),
            )

        assertThat(results.filterIsInstance<Result.Ok>()).hasSize(2)
        assertThat(rewardGrants(results)).isEqualTo(2)
        assertThat(rewardedAt(scene.interviewerReservation)).isNotNull()
        assertThat(rewardedAt(otherReservation)).isNotNull()
    }

    private fun submit(
        scene: Scene,
        target: Long,
    ): Result =
        try {
            Result.Ok(service.submit(scene.interviewer, MEMBER, scene.room, input(target)).ticketGranted)
        } catch (e: BusinessException) {
            Result.Failed(e.errorCode)
        }

    private fun input(target: Long) =
        EvaluationInput(target, listOf(EvaluationKeyword.SPECIFIC_EXAMPLE), listOf(EvaluationKeyword.LACKS_EVIDENCE), null)

    /** 모든 작업을 같은 시점에 풀어 동시에 실행하고 결과를 모은다 */
    private fun race(tasks: List<() -> Result>): List<Result> {
        val pool = Executors.newFixedThreadPool(tasks.size)
        try {
            val ready = CountDownLatch(tasks.size)
            val go = CountDownLatch(1)
            val futures =
                tasks.map { task ->
                    pool.submit<Result> {
                        ready.countDown()
                        go.await()
                        task()
                    }
                }
            assertThat(ready.await(10, TimeUnit.SECONDS)).isTrue()
            go.countDown()
            return futures.map { it.get(30, TimeUnit.SECONDS) }
        } finally {
            pool.shutdownNow()
        }
    }

    private fun rewardGrants(results: List<Result>): Int = results.filterIsInstance<Result.Ok>().sumOf { it.ticketGranted }

    private fun evaluationCount(interviewerReservation: Long): Int =
        jdbc.queryForObject(
            "SELECT count(*) FROM evaluation WHERE interviewer_reservation_id = ?",
            Int::class.java,
            interviewerReservation,
        )!!

    private fun rewardedAt(reservationId: Long): Any? =
        jdbc.queryForList("SELECT rewarded_at FROM reservation WHERE id = ?", reservationId).single()["rewarded_at"]

    /** 면접관 한 명과 면접자 [intervieweeCount]명이 있는 제출 가능한 방 */
    private fun scene(
        trial: Int,
        intervieweeCount: Int,
    ): Scene {
        val interviewer = insertMember("interviewer$trial-$intervieweeCount@example.com")
        val startsAt = EvaluationTestTimes.startOfRoomEndedToday()
        val room =
            jdbc.queryForObject(
                "INSERT INTO interview_room " +
                    "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                    "VALUES ('방', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
                Long::class.java,
                Timestamp.from(startsAt),
                Timestamp.from(startsAt.minus(Duration.ofDays(2))),
            )!!
        val interviewerReservation = insertReservation(room, interviewer, "INTERVIEWER")
        val targets =
            (1..intervieweeCount).map { n ->
                insertReservation(room, insertMember("t$trial-$intervieweeCount-$n@example.com"), "INTERVIEWEE")
            }
        return Scene(interviewer, room, interviewerReservation, targets)
    }

    private fun insertMember(email: String): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', ?, 1, 'UNDER_1Y', now(), now()) RETURNING id",
            Long::class.java,
            email,
            email.substringBefore('@'),
        )!!

    private fun insertReservation(
        roomId: Long,
        memberId: Long,
        role: String,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) " +
                "VALUES (?, ?, ?, 'RESERVED', now(), now()) RETURNING id",
            Long::class.java,
            roomId,
            memberId,
            role,
        )!!

    private class Scene(
        val interviewer: Long,
        val room: Long,
        val interviewerReservation: Long,
        val targets: List<Long>,
    )

    private sealed interface Result {
        data class Ok(
            val ticketGranted: Int,
        ) : Result

        data class Failed(
            val code: ErrorCode,
        ) : Result
    }

    private companion object {
        const val TRIALS = 15
        val MEMBER = setOf(MemberRole.MEMBER)
    }
}
