package com.depromeet.core.reservation.service

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.AuthService
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.reservation.storage.FakeRecordingStorage
import com.depromeet.core.reservation.storage.FakeRecordingStorageConfig
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 완료는 저장소 호출을 잠금 밖에서 한다. 그 사이 끼어든 탈퇴나 재시작이 객체를 남기지 않는지 본다 */
@Import(TestcontainersConfiguration::class, FakeRecordingStorageConfig::class)
@SpringBootTest
class AnswerRecordingServiceRaceTest {
    @Autowired lateinit var service: AnswerRecordingService

    @Autowired lateinit var authService: AuthService

    @Autowired lateinit var storage: FakeRecordingStorage

    @Autowired lateinit var jdbc: JdbcTemplate

    private var member = 0L
    private var reservation = 0L
    private var question = 0L

    @BeforeEach
    fun setUp() {
        storage.reset()
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        member = insertMember("me@example.com")
        val interviewer = insertMember("i@example.com")
        val startsAt = Timestamp.from(Instant.now().minus(Duration.ofMinutes(30)))
        val room =
            jdbc.queryForObject(
                "INSERT INTO interview_room " +
                    "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                    "VALUES ('방', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
                Long::class.java,
                startsAt,
                Timestamp.from(startsAt.toInstant().minus(Duration.ofDays(2))),
            )!!
        reservation = insertReservation(member, room, "INTERVIEWEE")
        val interviewerReservation = insertReservation(interviewer, room, "INTERVIEWER")
        question =
            jdbc.queryForObject(
                "INSERT INTO asked_question " +
                    "(interviewer_reservation_id, interviewee_reservation_id, text, asked_at, request_id, created_at) " +
                    "VALUES (?, ?, '질문', now(), ?, now()) RETURNING id",
                Long::class.java,
                interviewerReservation,
                reservation,
                UUID.randomUUID(),
            )!!
    }

    @Test
    fun `검사와 복사 사이에 탈퇴하면 객체가 남지 않는다`() {
        upload()
        // 복사가 끝난 직후, 완료 트랜잭션 전에 탈퇴한다
        storage.afterCopy = { authService.withdraw(member) }

        assertThatThrownBy { service.complete(member, reservation, question) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ErrorCode.INVALID_TOKEN) }

        assertThat(storage.objects).isEmpty()
        assertThat(count()).isZero()
    }

    @Test
    fun `복사하는 사이 다시 시작하면 앞 업로드의 객체를 지우고 404`() {
        upload()
        storage.afterCopy = {
            storage.afterCopy = null
            service.start(member, reservation, question, "audio/webm", 12, 10)
        }

        assertThatThrownBy { service.complete(member, reservation, question) }
            .isInstanceOfSatisfying(BusinessException::class.java) { assertThat(it.errorCode).isEqualTo(ErrorCode.NOT_FOUND) }

        assertThat(storage.objects).isEmpty()
        assertThat(count()).isEqualTo(1)
    }

    private fun upload() {
        service.start(member, reservation, question, "audio/webm", 12, 10)
        val key = jdbc.queryForObject("SELECT object_key FROM answer_recording", String::class.java)!!
        storage.objects[key.replace("recordings/", "recording-uploads/")] =
            byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(8)
    }

    private fun count(): Int = jdbc.queryForObject("SELECT count(*) FROM answer_recording", Int::class.java)!!

    private fun insertMember(email: String): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                "VALUES (?, 'x', 'MEMBER', 'ACTIVE', now(), now()) RETURNING id",
            Long::class.java,
            email,
        )!!

    private fun insertReservation(
        memberId: Long,
        roomId: Long,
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
}
