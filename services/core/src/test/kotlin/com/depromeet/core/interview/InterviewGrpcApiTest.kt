package com.depromeet.core.interview

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.interview.grpc.v1.CancelInterviewRequest
import com.depromeet.core.interview.grpc.v1.CreateInterviewQuestionRequest
import com.depromeet.core.interview.grpc.v1.FinishInterviewRequest
import com.depromeet.core.interview.grpc.v1.GetInterviewRequest
import com.depromeet.core.interview.grpc.v1.Interview
import com.depromeet.core.interview.grpc.v1.InterviewQuestion
import com.depromeet.core.interview.grpc.v1.InterviewServiceGrpc
import com.depromeet.core.interview.grpc.v1.Participant
import com.depromeet.core.interview.grpc.v1.RecordAttendanceRequest
import com.depromeet.core.interview.grpc.v1.ReportDropoutRequest
import io.grpc.ManagedChannel
import io.grpc.Metadata
import io.grpc.Status
import io.grpc.StatusRuntimeException
import io.grpc.inprocess.InProcessChannelBuilder
import io.grpc.stub.MetadataUtils
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatThrownBy
import org.junit.jupiter.api.AfterEach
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
import com.google.protobuf.Timestamp as Timestamp2

/**
 * 설계: docs/design/core-grpc.md. realtime이 부르는 InterviewService/GetInterview.
 * 서버는 실제 gRPC 서버(in-process)이고 DB는 Testcontainers다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest(
    properties = [
        "auth.grpc.tokens=new-token,old-token",
        "spring.grpc.server.inprocess.name=interview-grpc-test",
        "spring.grpc.server.port=0",
    ],
)
class InterviewGrpcApiTest {
    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE interview_question, evaluation_keyword, evaluation, reservation, interview_room, refresh_token, " +
                "refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        channel = InProcessChannelBuilder.forName("interview-grpc-test").directExecutor().build()
    }

    @AfterEach
    fun tearDown() {
        channel.shutdownNow()
    }

    private fun stub(token: String? = "new-token"): InterviewServiceGrpc.InterviewServiceBlockingStub {
        val headers = Metadata()
        if (token != null) {
            headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer $token")
        }
        return InterviewServiceGrpc
            .newBlockingStub(channel)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
    }

    private fun get(
        name: String,
        token: String? = "new-token",
    ): Interview = stub(token).getInterview(GetInterviewRequest.newBuilder().setName(name).build())

    private fun codeOf(block: () -> Unit): Status.Code {
        val e = assertThatThrownBy { block() }.actual() as StatusRuntimeException
        return e.status.code
    }

    // ---------- 인증 ----------

    @Test
    fun `토큰이 없으면 UNAUTHENTICATED이다`() {
        val room = insertRoom()
        assertThat(codeOf { get("interviews/$room", token = null) }).isEqualTo(Status.Code.UNAUTHENTICATED)
    }

    @Test
    fun `틀린 토큰이면 UNAUTHENTICATED이다`() {
        val room = insertRoom()
        assertThat(codeOf { get("interviews/$room", token = "wrong") }).isEqualTo(Status.Code.UNAUTHENTICATED)
    }

    @Test
    fun `교체 중에는 새 토큰과 옛 토큰이 모두 통과한다`() {
        val room = insertRoom()
        assertThat(get("interviews/$room", token = "new-token").name).isEqualTo("interviews/$room")
        assertThat(get("interviews/$room", token = "old-token").name).isEqualTo("interviews/$room")
    }

    // ---------- 이름 ----------

    @Test
    fun `형식이 틀린 이름은 INVALID_ARGUMENT이다`() {
        listOf("31", "interviews/", "interviews/0", "interviews/01", "interviews/3/1", "interviews/abc", "interviews/${"1".repeat(20)}")
            .forEach { name ->
                assertThat(codeOf { get(name) }).describedAs(name).isEqualTo(Status.Code.INVALID_ARGUMENT)
            }
    }

    @Test
    fun `형식은 맞지만 Long을 넘는 ID는 NOT_FOUND이다`() {
        assertThat(codeOf { get("interviews/9223372036854775808") }).isEqualTo(Status.Code.NOT_FOUND)
    }

    // ---------- 방 ----------

    @Test
    fun `없는 방은 NOT_FOUND이다`() {
        assertThat(codeOf { get("interviews/999") }).isEqualTo(Status.Code.NOT_FOUND)
    }

    @Test
    fun `공개 전 방은 NOT_FOUND이다`() {
        val room = insertRoom(opensAt = Instant.now().plus(Duration.ofDays(1)))
        assertThat(codeOf { get("interviews/$room") }).isEqualTo(Status.Code.NOT_FOUND)
    }

    @Test
    fun `취소된 방은 FAILED_PRECONDITION이다`() {
        val room = insertRoom()
        jdbc.update("UPDATE interview_room SET canceled_at = now() WHERE id = ?", room)
        assertThat(codeOf { get("interviews/$room") }).isEqualTo(Status.Code.FAILED_PRECONDITION)
    }

    // ---------- 응답 ----------

    @Test
    fun `면접 시작 시각(예약 시각 + 20분)과 30분 길이와 참가자를 예약 순서로 준다`() {
        val startsAt = Instant.parse("2026-12-20T05:00:00Z")
        val room = insertRoom(startsAt = startsAt, opensAt = Instant.now().minus(Duration.ofDays(1)))
        val interviewer = insertMember("iv@example.com", "면접관", 2)
        val first = insertMember("a@example.com", "첫째", 1)
        val second = insertMember("b@example.com", "둘째", 2)
        insertReservation(room, first, "INTERVIEWEE")
        insertReservation(room, interviewer, "INTERVIEWER")
        insertReservation(room, second, "INTERVIEWEE")

        val interview = get("interviews/$room")

        assertThat(interview.name).isEqualTo("interviews/$room")
        assertThat(interview.waitingRoomOpenTime.seconds).isEqualTo(startsAt.epochSecond)
        assertThat(interview.startTime.seconds).isEqualTo(startsAt.plusSeconds(20 * 60).epochSecond)
        assertThat(interview.duration.seconds).isEqualTo(30 * 60L)
        assertThat(interview.participantsList.map { it.memberId }).containsExactly("$first", "$interviewer", "$second")
        assertThat(interview.participantsList.map { it.role })
            .containsExactly(Participant.Role.INTERVIEWEE, Participant.Role.INTERVIEWER, Participant.Role.INTERVIEWEE)
        assertThat(interview.participantsList.map { it.nickname }).containsExactly("첫째", "면접관", "둘째")
        assertThat(interview.participantsList.map { it.avatarId }).containsExactly(1, 2, 2)
    }

    @Test
    fun `취소된 예약과 탈퇴한 회원은 참가자에서 빠진다`() {
        val room = insertRoom()
        val kept = insertMember("kept@example.com", "남는 사람", 1)
        val canceled = insertMember("canceled@example.com", "취소한 사람", 1)
        val withdrawn = insertMember("gone@example.com", "탈퇴할 사람", 1)
        insertReservation(room, kept, "INTERVIEWEE")
        val canceledReservation = insertReservation(room, canceled, "INTERVIEWEE")
        insertReservation(room, withdrawn, "INTERVIEWEE")
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", canceledReservation)
        jdbc.update(
            "UPDATE member SET status = 'WITHDRAWN', nickname = NULL, avatar_id = NULL, career_level = NULL WHERE id = ?",
            withdrawn,
        )

        val interview = get("interviews/$room")

        assertThat(interview.participantsList.map { it.memberId }).containsExactly("$kept")
    }

    @Test
    fun `취소한 뒤 다시 예약한 회원은 한 번만 나온다`() {
        val room = insertRoom()
        val member = insertMember("again@example.com", "다시", 1)
        val old = insertReservation(room, member, "INTERVIEWEE")
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", old)
        insertReservation(room, member, "INTERVIEWEE")

        assertThat(get("interviews/$room").participantsList.map { it.memberId }).containsExactly("$member")
    }

    @Test
    fun `시작 전이든 진행 중이든 끝난 방이든 정상으로 답한다`() {
        val before = insertRoom(startsAt = Instant.now().plus(Duration.ofHours(3)), opensAt = Instant.now().minus(Duration.ofDays(1)))
        val running = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(10)))
        val finished = insertRoom(startsAt = Instant.now().minus(Duration.ofDays(1)))

        listOf(before, running, finished).forEach { room ->
            assertThat(get("interviews/$room").name).isEqualTo("interviews/$room")
        }
    }

    @Test
    fun `예약이 없는 방은 참가자가 빈 목록이다`() {
        val room = insertRoom()
        assertThat(get("interviews/$room").participantsList).isEmpty()
    }

    // ---------- 쓰기 RPC ----------

    @Test
    fun `출석, 중도 이탈, 종료, 취소를 예약과 방에 남긴다`() {
        val room = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(5)))
        val member = insertMember("a@example.com", "첫째", 1)
        insertReservation(room, member, "INTERVIEWEE")
        val name = "interviews/$room"

        record(name, "$member")
        assertThat(column("SELECT status FROM reservation")).isEqualTo("ATTENDED")
        stub().reportDropout(
            ReportDropoutRequest
                .newBuilder()
                .setName(name)
                .setMemberId("$member")
                .setDropoutTime(timestamp())
                .build(),
        )
        assertThat(column("SELECT status FROM reservation")).isEqualTo("NO_SHOW")
        stub().finishInterview(
            FinishInterviewRequest
                .newBuilder()
                .setName(name)
                .setFinishTime(timestamp())
                .build(),
        )
        assertThat(column("SELECT finished_at::text FROM interview_room")).isNotNull()
        stub().cancelInterview(cancelRequest(name, CancelInterviewRequest.Reason.ROLE_EMPTY))
        assertThat(column("SELECT canceled_at::text FROM interview_room")).isNotNull()
    }

    @Test
    fun `쓰기 요청의 형식 오류는 INVALID_ARGUMENT이다`() {
        val room = insertRoom()
        val name = "interviews/$room"

        assertThat(codeOf { record(name, "abc") }).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(codeOf { record(name, "1", time = null) }).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(codeOf { stub().cancelInterview(cancelRequest(name, CancelInterviewRequest.Reason.REASON_UNSPECIFIED)) })
            .isEqualTo(Status.Code.INVALID_ARGUMENT)
    }

    @Test
    fun `예약이 없으면 NOT_FOUND, 취소된 방이면 FAILED_PRECONDITION이다`() {
        val room = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(5)))
        val member = insertMember("a@example.com", "첫째", 1)

        assertThat(codeOf { record("interviews/$room", "$member") }).isEqualTo(Status.Code.NOT_FOUND)
        jdbc.update("UPDATE interview_room SET canceled_at = now() WHERE id = ?", room)
        assertThat(codeOf { record("interviews/$room", "$member") }).isEqualTo(Status.Code.FAILED_PRECONDITION)
    }

    // ---------- 실시간 질문 저장 ----------

    @Test
    fun `실시간 질문을 저장하고 같은 request_id 재호출은 방이 끝난 뒤에도 같은 응답을 돌려준다`() {
        val room = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(5)))
        val interviewer = insertMember("interviewer@example.com", "면접관", 1)
        val interviewee = insertMember("interviewee@example.com", "면접자", 2)
        insertReservation(room, interviewer, "INTERVIEWER")
        insertReservation(room, interviewee, "INTERVIEWEE")
        val askTime = Instant.parse("2026-12-19T10:25:00Z")
        val requestId = UUID.randomUUID().toString()

        val first = createQuestion("interviews/$room", "$interviewer", "$interviewee", "가장 어려웠던 장애는 무엇인가요?", askTime, requestId)

        assertThat(first.questionId).matches("[1-9][0-9]*")
        assertThat(first.name).isEqualTo("interviews/$room/questions/${first.questionId}")
        assertThat(first.interviewerMemberId).isEqualTo("$interviewer")
        assertThat(first.targetMemberId).isEqualTo("$interviewee")
        assertThat(first.text).isEqualTo("가장 어려웠던 장애는 무엇인가요?")
        assertThat(first.askTime.seconds).isEqualTo(askTime.epochSecond)

        // 방이 끝난 뒤 같은 request_id로 재시도해도 새 행을 만들지 않고 같은 응답을 돌려준다 (AIP-155)
        jdbc.update("UPDATE interview_room SET finished_at = now() WHERE id = ?", room)
        val retry = createQuestion("interviews/$room", "$interviewer", "$interviewee", "가장 어려웠던 장애는 무엇인가요?", askTime, requestId)

        assertThat(retry).isEqualTo(first)
        assertThat(column("SELECT count(*) FROM asked_question")).isEqualTo("1")
    }

    @Test
    fun `실시간 질문 본문은 확장 자소 200자까지 허용하고 201자·공백·제어 문자는 INVALID_ARGUMENT이다`() {
        val room = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(5)))
        val interviewer = insertMember("i@example.com", "면접관", 1)
        val interviewee = insertMember("e@example.com", "면접자", 2)
        insertReservation(room, interviewer, "INTERVIEWER")
        insertReservation(room, interviewee, "INTERVIEWEE")
        val parent = "interviews/$room"
        val emoji = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67\u200D\uD83D\uDC66" // 가족 이모지 1글자

        val saved = createQuestion(parent, "$interviewer", "$interviewee", emoji.repeat(200))
        assertThat(saved.questionId).isNotBlank()

        listOf(
            "",
            "   \t ",
            "첫 줄\n둘째 줄",
            "제어\u0007문자",
            emoji.repeat(201),
        ).forEach { invalidText ->
            assertThat(codeOf { createQuestion(parent, "$interviewer", "$interviewee", invalidText) })
                .describedAs("text length=${invalidText.length}")
                .isEqualTo(Status.Code.INVALID_ARGUMENT)
        }
    }

    @Test
    fun `실시간 질문 요청의 형식 오류는 INVALID_ARGUMENT이다`() {
        val room = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(5)))
        val parent = "interviews/$room"

        // interview_question 누락
        assertThat(
            codeOf {
                stub().createInterviewQuestion(
                    CreateInterviewQuestionRequest
                        .newBuilder()
                        .setParent(parent)
                        .setRequestId(UUID.randomUUID().toString())
                        .build(),
                )
            },
        ).isEqualTo(Status.Code.INVALID_ARGUMENT)
        // 잘못된 parent
        assertThat(codeOf { createQuestion("31", "1", "2", "질문") }).isEqualTo(Status.Code.INVALID_ARGUMENT)
        // 잘못된 회원 ID
        assertThat(codeOf { createQuestion(parent, "0", "2", "질문") }).isEqualTo(Status.Code.INVALID_ARGUMENT)
        assertThat(codeOf { createQuestion(parent, "1", "abc", "질문") }).isEqualTo(Status.Code.INVALID_ARGUMENT)
        // 면접관과 면접자 동일
        assertThat(codeOf { createQuestion(parent, "1", "1", "질문") }).isEqualTo(Status.Code.INVALID_ARGUMENT)
        // ask_time 누락
        assertThat(codeOf { createQuestion(parent, "1", "2", "질문", askTime = null) }).isEqualTo(Status.Code.INVALID_ARGUMENT)
        // request_id 형식 오류 (Java UUID.fromString은 통과하는 짧은 형식도 거절)
        listOf("", "not-a-uuid", "1-1-1-1-1").forEach { badUuid ->
            assertThat(codeOf { createQuestion(parent, "1", "2", "질문", requestId = badUuid) })
                .describedAs(badUuid)
                .isEqualTo(Status.Code.INVALID_ARGUMENT)
        }
    }

    @Test
    fun `실시간 질문의 방·예약 상태 오류는 NOT_FOUND 또는 FAILED_PRECONDITION이다`() {
        val room = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(5)))
        val otherRoom = insertRoom(startsAt = Instant.now().minus(Duration.ofMinutes(5)))
        val unopened = insertRoom(startsAt = Instant.now().plus(Duration.ofDays(5)), opensAt = Instant.now().plus(Duration.ofDays(1)))
        val interviewer = insertMember("i@example.com", "면접관", 1)
        val interviewee = insertMember("e@example.com", "면접자", 2)
        val outsider = insertMember("o@example.com", "외부인", 1)
        insertReservation(room, interviewer, "INTERVIEWER")
        insertReservation(room, interviewee, "INTERVIEWEE")
        insertReservation(otherRoom, interviewer, "INTERVIEWER")
        insertReservation(otherRoom, interviewee, "INTERVIEWEE")

        // 없는 방, 공개 전 방, 예약 없음, 역할 뒤바뀜 → NOT_FOUND
        assertThat(codeOf { createQuestion("interviews/999999", "$interviewer", "$interviewee", "질문") })
            .isEqualTo(Status.Code.NOT_FOUND)
        assertThat(codeOf { createQuestion("interviews/$unopened", "$interviewer", "$interviewee", "질문") })
            .isEqualTo(Status.Code.NOT_FOUND)
        assertThat(codeOf { createQuestion("interviews/$room", "$outsider", "$interviewee", "질문") })
            .isEqualTo(Status.Code.NOT_FOUND)
        assertThat(codeOf { createQuestion("interviews/$room", "$interviewee", "$interviewer", "질문") })
            .isEqualTo(Status.Code.NOT_FOUND)

        // 다른 방에서 같은 request_id 재사용 → FAILED_PRECONDITION
        val sharedRequestId = UUID.randomUUID().toString()
        createQuestion("interviews/$room", "$interviewer", "$interviewee", "질문", requestId = sharedRequestId)
        assertThat(codeOf { createQuestion("interviews/$otherRoom", "$interviewer", "$interviewee", "질문", requestId = sharedRequestId) })
            .isEqualTo(Status.Code.FAILED_PRECONDITION)

        // 노쇼 참가자 → FAILED_PRECONDITION
        jdbc.update("UPDATE reservation SET status = 'NO_SHOW' WHERE room_id = ? AND member_id = ?", room, interviewee)
        assertThat(codeOf { createQuestion("interviews/$room", "$interviewer", "$interviewee", "질문") })
            .isEqualTo(Status.Code.FAILED_PRECONDITION)

        // 취소된 방 → FAILED_PRECONDITION
        jdbc.update("UPDATE interview_room SET canceled_at = now() WHERE id = ?", otherRoom)
        assertThat(codeOf { createQuestion("interviews/$otherRoom", "$interviewer", "$interviewee", "질문") })
            .isEqualTo(Status.Code.FAILED_PRECONDITION)
    }

    // ---------- 헬퍼 ----------

    private fun timestamp(): Timestamp2 = Timestamp2.newBuilder().setSeconds(Instant.now().epochSecond).build()

    private fun record(
        name: String,
        memberId: String,
        time: Timestamp2? = timestamp(),
    ) {
        val request = RecordAttendanceRequest.newBuilder().setName(name).setMemberId(memberId)
        time?.let { request.setAttendTime(it) }
        stub().recordAttendance(request.build())
    }

    private fun cancelRequest(
        name: String,
        reason: CancelInterviewRequest.Reason,
    ): CancelInterviewRequest =
        CancelInterviewRequest
            .newBuilder()
            .setName(name)
            .setReason(reason)
            .setCancelTime(timestamp())
            .build()

    private fun createQuestion(
        parent: String,
        interviewerMemberId: String,
        targetMemberId: String,
        text: String,
        askTime: Instant? = Instant.now(),
        requestId: String = UUID.randomUUID().toString(),
    ): InterviewQuestion {
        val question =
            InterviewQuestion
                .newBuilder()
                .setInterviewerMemberId(interviewerMemberId)
                .setTargetMemberId(targetMemberId)
                .setText(text)
        askTime?.let {
            question.setAskTime(Timestamp2.newBuilder().setSeconds(it.epochSecond).setNanos(it.nano))
        }
        return stub().createInterviewQuestion(
            CreateInterviewQuestionRequest
                .newBuilder()
                .setParent(parent)
                .setInterviewQuestion(question)
                .setRequestId(requestId)
                .build(),
        )
    }

    private fun column(sql: String): String? = jdbc.queryForObject(sql, String::class.java)

    private fun insertMember(
        email: String,
        nickname: String,
        avatarId: Int,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', 'ACTIVE', ?, ?, 'Y1_TO_3', now(), now()) RETURNING id",
            Long::class.java,
            email,
            nickname,
            avatarId,
        )!!

    private fun insertRoom(
        startsAt: Instant = Instant.now().plus(Duration.ofDays(1)),
        opensAt: Instant = startsAt.minus(Duration.ofDays(2)),
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('인성면접 A룸', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            Timestamp.from(startsAt),
            Timestamp.from(opensAt),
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
}
