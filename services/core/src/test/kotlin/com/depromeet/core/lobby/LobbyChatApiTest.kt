package com.depromeet.core.lobby

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.lobby.service.LobbyChatService
import com.depromeet.core.signupBody
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 설계: docs/design/lobby.md (LOB-04, LOB-06, LOB-07, MEM-13).
 * 월드 채팅 최근 50건 조회 REST API, 탈퇴 익명화, 30일 보관 만료 배치를 검증한다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class LobbyChatApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var lobbyChatService: LobbyChatService

    @BeforeEach
    fun setUp() {
        jdbc.execute(
            "TRUNCATE lobby_chat_message, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE",
        )
    }

    @Test
    fun `토큰 없이 부르거나 탈퇴 회원 토큰이면 401이다`() {
        mockMvc.get("/api/v1/lobby/chat-messages").andExpect { status { isUnauthorized() } }

        val token = signup("bye@example.com")
        mockMvc.delete("/api/v1/members/me") { bearer(token) }.andExpect { status { isNoContent() } }
        mockMvc.get("/api/v1/lobby/chat-messages") { bearer(token) }.andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `이력이 없으면 빈 배열을 돌려주고 이용 제한 회원도 조회할 수 있다`() {
        val token = signup("restricted@example.com")
        jdbc.update(
            "UPDATE member SET restricted_until = ? WHERE email = 'restricted@example.com'",
            Timestamp.from(Instant.now().plus(Duration.ofDays(7))),
        )

        mockMvc.get("/api/v1/lobby/chat-messages") { bearer(token) }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(0) }
        }
    }

    @Test
    fun `최근 50건만 시간 오름차순으로 돌려주고 30일 만료 메시지와 답장 원본을 숨긴다`() {
        val token = signup("alice@example.com")
        val aliceId = memberId("alice@example.com")
        jdbc.update("UPDATE member SET nickname = '앨리스', avatar_id = 1 WHERE id = ?", aliceId)

        val now = Instant.now()
        // 31일 전 만료 메시지 (배치 실행 전)
        val expiredId = insertMessage(aliceId, "만료된 원본", null, now.minus(Duration.ofDays(31)))
        // 55건 저장 (첫 건은 만료된 원본에 답장)
        val base = now.minus(Duration.ofMinutes(60))
        val recentIds = mutableListOf<Long>()
        for (i in 1..55) {
            val replyTo = if (i == 55) expiredId else null
            recentIds.add(insertMessage(aliceId, "msg-$i", replyTo, base.plusSeconds(i.toLong())))
        }

        mockMvc.get("/api/v1/lobby/chat-messages") { bearer(token) }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(50) }
            // 최근 50건(6..55)을 오래된 순(6 → 55)으로 돌려준다
            jsonPath("$.items[0].messageId") { value(recentIds[5].toString()) }
            jsonPath("$.items[0].text") { value("msg-6") }
            jsonPath("$.items[49].messageId") { value(recentIds[54].toString()) }
            jsonPath("$.items[49].text") { value("msg-55") }
            // 만료된 원본은 배치 실행 전에도 replyTarget: null
            jsonPath("$.items[49].replyTarget") { value(nullValue()) }
        }

        // 만료 배치 실행 시 만료 행이 삭제되고 답장 행의 reply_target_message_id가 NULL로 정리된다
        val deleted = lobbyChatService.deleteExpired()
        assertThat(deleted).isEqualTo(1)
        val replyTargetAfterCleanup =
            jdbc.queryForObject(
                "SELECT reply_target_message_id FROM lobby_chat_message WHERE id = ?",
                Long::class.java,
                recentIds[54],
            )
        assertThat(replyTargetAfterCleanup).isNull()
    }

    @Test
    fun `회원 탈퇴 시 기존 메시지와 답장 원본 발신자가 탈퇴한 사용자로 익명화된다`() {
        val aliceToken = signup("alice@example.com")
        val bobToken = signup("bob@example.com")
        val aliceId = memberId("alice@example.com")
        val bobId = memberId("bob@example.com")
        jdbc.update("UPDATE member SET nickname = '앨리스', avatar_id = 1 WHERE id = ?", aliceId)
        jdbc.update("UPDATE member SET nickname = '밥', avatar_id = 2 WHERE id = ?", bobId)

        val now = Instant.now()
        val aliceMsgId = insertMessage(aliceId, "안녕하세요", null, now.minusSeconds(10))
        val bobReplyId = insertMessage(bobId, "반갑습니다", aliceMsgId, now.minusSeconds(5))

        // 앨리스 탈퇴
        mockMvc.delete("/api/v1/members/me") { bearer(aliceToken) }.andExpect { status { isNoContent() } }

        mockMvc.get("/api/v1/lobby/chat-messages") { bearer(bobToken) }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(2) }
            jsonPath("$.items[0].messageId") { value(aliceMsgId.toString()) }
            jsonPath("$.items[0].senderNickname") { value("탈퇴한 사용자") }
            jsonPath("$.items[0].senderAvatarId") { value(nullValue()) }
            jsonPath("$.items[0].text") { value("안녕하세요") }
            jsonPath("$.items[1].messageId") { value(bobReplyId.toString()) }
            jsonPath("$.items[1].senderNickname") { value("밥") }
            jsonPath("$.items[1].senderAvatarId") { value(2) }
            jsonPath("$.items[1].replyTarget.messageId") { value(aliceMsgId.toString()) }
            jsonPath("$.items[1].replyTarget.senderNickname") { value("탈퇴한 사용자") }
            jsonPath("$.items[1].replyTarget.text") { value("안녕하세요") }
        }
    }

    @Test
    fun `mine은 조회한 회원이 보낸 메시지만 true다`() {
        val aliceToken = signup("alice@example.com")
        val bobToken = signup("bob@example.com")
        val aliceId = memberId("alice@example.com")
        val bobId = memberId("bob@example.com")
        jdbc.update("UPDATE member SET nickname = '앨리스', avatar_id = 1 WHERE id = ?", aliceId)
        jdbc.update("UPDATE member SET nickname = '밥', avatar_id = 2 WHERE id = ?", bobId)

        val now = Instant.now()
        insertMessage(aliceId, "안녕하세요", null, now.minusSeconds(10))
        insertMessage(bobId, "반갑습니다", null, now.minusSeconds(5))

        mockMvc.get("/api/v1/lobby/chat-messages") { bearer(aliceToken) }.andExpect {
            status { isOk() }
            jsonPath("$.items[0].mine") { value(true) }
            jsonPath("$.items[1].mine") { value(false) }
        }
        mockMvc.get("/api/v1/lobby/chat-messages") { bearer(bobToken) }.andExpect {
            status { isOk() }
            jsonPath("$.items[0].mine") { value(false) }
            jsonPath("$.items[1].mine") { value(true) }
        }
    }

    private fun insertMessage(
        senderId: Long,
        text: String,
        replyTargetId: Long?,
        createdAt: Instant,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO lobby_chat_message (sender_member_id, text, reply_target_message_id, request_id, created_at) " +
                "VALUES (?, ?, ?, ?, ?) RETURNING id",
            Long::class.java,
            senderId,
            text,
            replyTargetId,
            UUID.randomUUID(),
            Timestamp.from(createdAt),
        )!!

    private fun signup(email: String): String {
        val body =
            mockMvc
                .post("/api/v1/auth/signup") {
                    contentType = MediaType.APPLICATION_JSON
                    content = mockMvc.signupBody(email)
                }.andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        return Regex("\"accessToken\"\\s*:\\s*\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun memberId(email: String): Long = jdbc.queryForObject("SELECT id FROM member WHERE email = ?", Long::class.java, email)!!

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }
}
