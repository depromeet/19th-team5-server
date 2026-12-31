package com.depromeet.core.lobby

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.lobby.grpc.v1.ChatMessage
import com.depromeet.core.lobby.grpc.v1.CreateChatMessageRequest
import com.depromeet.core.lobby.grpc.v1.GetMemberRequest
import com.depromeet.core.lobby.grpc.v1.LobbyServiceGrpc
import com.depromeet.core.lobby.grpc.v1.Member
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

/**
 * 설계: docs/design/lobby.md, docs/design/core-grpc.md.
 * realtime이 부르는 LobbyService(GetMember, CreateChatMessage)를 실제 in-process gRPC 서버와 Testcontainers DB로 검증한다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest(
    properties = [
        "auth.grpc.tokens=new-token,old-token",
        "spring.grpc.server.inprocess.name=lobby-grpc-test",
        "spring.grpc.server.port=0",
    ],
)
class LobbyGrpcApiTest {
    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var channel: ManagedChannel

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE lobby_chat_message, asked_question, interview_question, evaluation_keyword, evaluation, " +
                "reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        channel = InProcessChannelBuilder.forName("lobby-grpc-test").directExecutor().build()
    }

    @AfterEach
    fun tearDown() {
        channel.shutdownNow()
    }

    private fun stub(token: String? = "new-token"): LobbyServiceGrpc.LobbyServiceBlockingStub {
        val headers = Metadata()
        if (token != null) {
            headers.put(Metadata.Key.of("authorization", Metadata.ASCII_STRING_MARSHALLER), "Bearer $token")
        }
        return LobbyServiceGrpc
            .newBlockingStub(channel)
            .withInterceptors(MetadataUtils.newAttachHeadersInterceptor(headers))
    }

    private fun codeOf(block: () -> Unit): Status.Code {
        val e = assertThatThrownBy { block() }.actual() as StatusRuntimeException
        return e.status.code
    }

    // ---------- GetMember ----------

    @Test
    fun `GetMember는 토큰이 없거나 틀리면 UNAUTHENTICATED이다`() {
        val memberId = insertMember("a@example.com", "모잉", 1, "Y1_TO_3")
        assertThat(codeOf { stub(null).getMember(GetMemberRequest.newBuilder().setName("members/$memberId").build()) })
            .isEqualTo(Status.Code.UNAUTHENTICATED)
        assertThat(codeOf { stub("wrong").getMember(GetMemberRequest.newBuilder().setName("members/$memberId").build()) })
            .isEqualTo(Status.Code.UNAUTHENTICATED)
    }

    @Test
    fun `GetMember는 온보딩 완료 회원의 프로필과 면접 참여 횟수를 돌려준다`() {
        val memberId = insertMember("a@example.com", "모잉", 2, "Y1_TO_3")
        val noCareerId = insertMember("b@example.com", "신입", 1, null)
        // 끝난 출석 방 2건 (면접자 1, 면접관 1)
        val endedRoom1 = insertRoom(Instant.now().minus(Duration.ofHours(3)))
        val endedRoom2 = insertRoom(Instant.now().minus(Duration.ofHours(2)))
        insertReservation(endedRoom1, memberId, "INTERVIEWEE", "ATTENDED")
        insertReservation(endedRoom2, memberId, "INTERVIEWER", "ATTENDED")
        // 노쇼는 세지 않는다
        val endedRoom3 = insertRoom(Instant.now().minus(Duration.ofHours(4)))
        insertReservation(endedRoom3, memberId, "INTERVIEWEE", "NO_SHOW")

        val got = stub().getMember(GetMemberRequest.newBuilder().setName("members/$memberId").build())
        assertThat(got.name).isEqualTo("members/$memberId")
        assertThat(got.nickname).isEqualTo("모잉")
        assertThat(got.avatarId).isEqualTo(2)
        assertThat(got.careerLevel).isEqualTo(Member.CareerLevel.Y1_TO_3)
        assertThat(got.intervieweeCount).isEqualTo(1)
        assertThat(got.interviewerCount).isEqualTo(1)

        val gotNoCareer = stub("old-token").getMember(GetMemberRequest.newBuilder().setName("members/$noCareerId").build())
        assertThat(gotNoCareer.careerLevel).isEqualTo(Member.CareerLevel.CAREER_LEVEL_UNSPECIFIED)
        assertThat(gotNoCareer.intervieweeCount).isEqualTo(0)
        assertThat(gotNoCareer.interviewerCount).isEqualTo(0)
    }

    @Test
    fun `GetMember는 잘못된 형식·미존재·탈퇴·온보딩 전을 상태 코드로 구분한다`() {
        val preOnboarding = insertMember("pre@example.com", null, null, null)
        val withdrawn = insertMember("bye@example.com", null, null, null, status = "WITHDRAWN")

        for (bad in listOf("", "42", "members/", "members/0", "members/01", "members/1/2", "members/12345678901234567890")) {
            assertThat(codeOf { stub().getMember(GetMemberRequest.newBuilder().setName(bad).build()) })
                .describedAs("name=$bad")
                .isEqualTo(Status.Code.INVALID_ARGUMENT)
        }
        assertThat(codeOf { stub().getMember(GetMemberRequest.newBuilder().setName("members/9223372036854775808").build()) })
            .isEqualTo(Status.Code.NOT_FOUND)
        assertThat(codeOf { stub().getMember(GetMemberRequest.newBuilder().setName("members/999999").build()) })
            .isEqualTo(Status.Code.NOT_FOUND)
        assertThat(codeOf { stub().getMember(GetMemberRequest.newBuilder().setName("members/$withdrawn").build()) })
            .isEqualTo(Status.Code.NOT_FOUND)
        assertThat(codeOf { stub().getMember(GetMemberRequest.newBuilder().setName("members/$preOnboarding").build()) })
            .isEqualTo(Status.Code.FAILED_PRECONDITION)
    }

    // ---------- CreateChatMessage ----------

    @Test
    fun `CreateChatMessage는 일반 메시지와 탈퇴 원본 답장을 저장하고 멱등 재시도를 처리한다`() {
        val alice = insertMember("alice@example.com", "앨리스", 1, "UNDER_1Y")
        val bob = insertMember("bob@example.com", "밥", 2, "OVER_3Y")

        val reqId1 = UUID.randomUUID().toString()
        val first =
            stub().createChatMessage(
                CreateChatMessageRequest
                    .newBuilder()
                    .setChatMessage(ChatMessage.newBuilder().setMemberId(alice.toString()).setText("안녕하세요!"))
                    .setRequestId(reqId1)
                    .build(),
            )
        assertThat(first.name).isEqualTo("chatMessages/${first.messageId}")
        assertThat(first.senderNickname).isEqualTo("앨리스")
        assertThat(first.senderAvatarId).isEqualTo(1)
        assertThat(first.text).isEqualTo("안녕하세요!")
        assertThat(first.hasCreateTime()).isTrue()
        assertThat(first.hasReplyTarget()).isFalse()

        // 같은 request_id 재시도는 행을 늘리지 않고 같은 응답을 돌려준다
        val retried =
            stub().createChatMessage(
                CreateChatMessageRequest
                    .newBuilder()
                    .setChatMessage(ChatMessage.newBuilder().setMemberId(alice.toString()).setText("안녕하세요!"))
                    .setRequestId(reqId1)
                    .build(),
            )
        assertThat(retried.messageId).isEqualTo(first.messageId)
        assertThat(retried.senderAvatarId).isEqualTo(1)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM lobby_chat_message", Long::class.java)).isEqualTo(1L)

        // 다른 회원이 같은 request_id를 재사용하면 FAILED_PRECONDITION
        assertThat(
            codeOf {
                stub().createChatMessage(
                    CreateChatMessageRequest
                        .newBuilder()
                        .setChatMessage(ChatMessage.newBuilder().setMemberId(bob.toString()).setText("충돌"))
                        .setRequestId(reqId1)
                        .build(),
                )
            },
        ).isEqualTo(Status.Code.FAILED_PRECONDITION)

        // 앨리스 탈퇴 뒤 밥이 앨리스 메시지에 답장하면 원본 발신자가 "탈퇴한 사용자"로 채워진다
        jdbc.update("UPDATE member SET status = 'WITHDRAWN', nickname = NULL, avatar_id = NULL WHERE id = ?", alice)
        val reply =
            stub().createChatMessage(
                CreateChatMessageRequest
                    .newBuilder()
                    .setChatMessage(
                        ChatMessage
                            .newBuilder()
                            .setMemberId(bob.toString())
                            .setText("잘 가세요")
                            .setReplyTargetMessageId(first.messageId),
                    ).setRequestId(UUID.randomUUID().toString())
                    .build(),
            )
        assertThat(reply.hasReplyTarget()).isTrue()
        assertThat(reply.replyTarget.messageId).isEqualTo(first.messageId)
        assertThat(reply.replyTarget.senderNickname).isEqualTo("탈퇴한 사용자")
        assertThat(reply.replyTarget.text).isEqualTo("안녕하세요!")
    }

    @Test
    fun `CreateChatMessage는 입력 오류·답장 원본 미존재 및 만료·탈퇴 발신자를 상태 코드로 거절한다`() {
        val alice = insertMember("alice@example.com", "앨리스", 1, "UNDER_1Y")
        val withdrawn = insertMember("bye@example.com", null, null, null, status = "WITHDRAWN")
        val preOnboarding = insertMember("pre@example.com", null, null, null)

        // chat_message 누락
        assertThat(
            codeOf {
                stub().createChatMessage(
                    CreateChatMessageRequest.newBuilder().setRequestId(UUID.randomUUID().toString()).build(),
                )
            },
        ).isEqualTo(Status.Code.INVALID_ARGUMENT)

        // 이모지 200자 통과 / 201자 거절 (COM-02)
        val emoji200 = "👨‍👩‍👧‍👦".repeat(200)
        val ok200 =
            stub().createChatMessage(
                CreateChatMessageRequest
                    .newBuilder()
                    .setChatMessage(ChatMessage.newBuilder().setMemberId(alice.toString()).setText(emoji200))
                    .setRequestId(UUID.randomUUID().toString())
                    .build(),
            )
        assertThat(ok200.text).isEqualTo(emoji200)

        val invalidRequests =
            listOf(
                CreateChatMessageRequest
                    .newBuilder()
                    .setChatMessage(ChatMessage.newBuilder().setMemberId("0").setText("hi"))
                    .setRequestId(UUID.randomUUID().toString())
                    .build(),
                CreateChatMessageRequest
                    .newBuilder()
                    .setChatMessage(ChatMessage.newBuilder().setMemberId(alice.toString()).setText("   "))
                    .setRequestId(UUID.randomUUID().toString())
                    .build(),
                CreateChatMessageRequest
                    .newBuilder()
                    .setChatMessage(ChatMessage.newBuilder().setMemberId(alice.toString()).setText("줄\n바꿈"))
                    .setRequestId(UUID.randomUUID().toString())
                    .build(),
                CreateChatMessageRequest
                    .newBuilder()
                    .setChatMessage(ChatMessage.newBuilder().setMemberId(alice.toString()).setText("👨‍👩‍👧‍👦".repeat(201)))
                    .setRequestId(UUID.randomUUID().toString())
                    .build(),
                CreateChatMessageRequest
                    .newBuilder()
                    .setChatMessage(
                        ChatMessage
                            .newBuilder()
                            .setMemberId(alice.toString())
                            .setText("hi")
                            .setReplyTargetMessageId("01"),
                    ).setRequestId(UUID.randomUUID().toString())
                    .build(),
                CreateChatMessageRequest
                    .newBuilder()
                    .setChatMessage(ChatMessage.newBuilder().setMemberId(alice.toString()).setText("hi"))
                    .setRequestId("not-a-uuid")
                    .build(),
            )
        for (req in invalidRequests) {
            assertThat(codeOf { stub().createChatMessage(req) }).isEqualTo(Status.Code.INVALID_ARGUMENT)
        }

        // Long 범위 초과·미존재·30일 만료 답장 원본 → NOT_FOUND
        val expiredId =
            jdbc.queryForObject(
                "INSERT INTO lobby_chat_message (sender_member_id, text, request_id, created_at) " +
                    "VALUES (?, '오래된 글', ?, ?) RETURNING id",
                Long::class.java,
                alice,
                UUID.randomUUID(),
                Timestamp.from(Instant.now().minus(Duration.ofDays(31))),
            )!!
        for (missingTarget in listOf("9223372036854775808", "999999", expiredId.toString())) {
            assertThat(
                codeOf {
                    stub().createChatMessage(
                        CreateChatMessageRequest
                            .newBuilder()
                            .setChatMessage(
                                ChatMessage
                                    .newBuilder()
                                    .setMemberId(alice.toString())
                                    .setText("답장")
                                    .setReplyTargetMessageId(missingTarget),
                            ).setRequestId(UUID.randomUUID().toString())
                            .build(),
                    )
                },
            ).describedAs("replyTarget=$missingTarget").isEqualTo(Status.Code.NOT_FOUND)
        }

        // 탈퇴·온보딩 전 발신자 → PERMISSION_DENIED
        for (blocked in listOf(withdrawn, preOnboarding)) {
            assertThat(
                codeOf {
                    stub().createChatMessage(
                        CreateChatMessageRequest
                            .newBuilder()
                            .setChatMessage(ChatMessage.newBuilder().setMemberId(blocked.toString()).setText("안녕"))
                            .setRequestId(UUID.randomUUID().toString())
                            .build(),
                    )
                },
            ).isEqualTo(Status.Code.PERMISSION_DENIED)
        }
    }

    private fun insertMember(
        email: String,
        nickname: String?,
        avatarId: Int?,
        careerLevel: String?,
        status: String = "ACTIVE",
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', ?, ?, ?, ?, now(), now()) RETURNING id",
            Long::class.java,
            if (status == "WITHDRAWN") null else email,
            status,
            nickname,
            avatarId,
            careerLevel,
        )!!

    private fun insertRoom(startsAt: Instant): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('A룸', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            Timestamp.from(startsAt),
            Timestamp.from(startsAt.minus(Duration.ofDays(1))),
        )!!

    private fun insertReservation(
        roomId: Long,
        memberId: Long,
        role: String,
        status: String,
    ) {
        jdbc.update(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) VALUES (?, ?, ?, ?, now(), now())",
            roomId,
            memberId,
            role,
            status,
        )
    }
}
