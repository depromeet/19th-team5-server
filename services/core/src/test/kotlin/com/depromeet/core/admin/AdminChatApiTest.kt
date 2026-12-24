package com.depromeet.core.admin

import com.depromeet.core.lobby.service.CreateChatMessageResult
import com.depromeet.core.lobby.service.LobbyChatService
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.contains
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.UUID

/** 설계: docs/design/admin.md 「월드 채팅」 (OPS-06, LOB-06, LOB-07) */
class AdminChatApiTest : AdminApiTestBase() {
    @Autowired
    lateinit var lobbyChatService: LobbyChatService

    @Test
    fun `기간과 작성자와 본문과 삭제 여부로 찾고 보관 기간이 지난 메시지는 뺀다`() {
        val alice = member("앨리스")
        val bob = member("밥")
        val hello = chatMessage(alice, "Hello")
        val reply = chatMessage(bob, "답장", replyTargetId = hello, age = Duration.ofSeconds(30))
        chatMessage(alice, "만료", age = Duration.ofDays(31))
        val old = chatMessage(alice, "열흘 전", age = Duration.ofDays(10))

        search("").andExpect {
            status { isOk() }
            jsonPath("$.items[*].messageId") { value(contains(reply.toInt(), hello.toInt())) }
            jsonPath("$.items[0].sender.nickname") { value("밥") }
            jsonPath("$.items[0].senderEmail") { exists() }
            jsonPath("$.items[0].replyTarget.sender.nickname") { value("앨리스") }
            jsonPath("$.items[0].replyTarget.text") { value("Hello") }
            jsonPath("$.items[1].replyTarget") { value(nullValue()) }
        }
        search("", from = TODAY.minusDays(40)).andExpect {
            jsonPath("$.items[*].messageId") { value(contains(reply.toInt(), hello.toInt(), old.toInt())) }
        }
        search(""","author":"앨리"""").andExpect { jsonPath("$.items[*].messageId") { value(contains(hello.toInt())) } }
        search(""","text":"hELL"""").andExpect { jsonPath("$.items[*].messageId") { value(contains(hello.toInt())) } }
        search("", from = TODAY.plusDays(1)).isBadRequest()

        delete(hello).isNoContent()
        search(""","deleted":true""").andExpect {
            jsonPath("$.items[*].messageId") { value(contains(hello.toInt())) }
            jsonPath("$.items[0].text") { value("Hello") }
        }
    }

    @Test
    fun `삭제하면 회원 이력에서 빠지고 인용문이 바뀌고 답장할 수 없다`() {
        val token = signup("alice@example.com")
        val alice = longOf("SELECT id FROM member WHERE email = 'alice@example.com'")
        jdbc.update("UPDATE member SET nickname = '앨리스', avatar_id = 1 WHERE id = ?", alice)
        val target = chatMessage(alice, "지울 말")
        val reply = chatMessage(alice, "답장", replyTargetId = target, age = Duration.ofSeconds(30))

        delete(target).isNoContent()
        delete(target).isConflict()

        mockMvc.get("/api/v1/lobby/chat-messages") { bearer(token) }.andExpect {
            jsonPath("$.items[*].messageId") { value(contains(reply.toString())) }
            jsonPath("$.items[0].replyTarget.text") { value("삭제된 메시지") }
            jsonPath("$.items[0].replyTarget.senderNickname") { value("앨리스") }
        }
        assertThat(lobbyChatService.create(alice, "또 답장", target, UUID.randomUUID()))
            .isEqualTo(CreateChatMessageResult.ReplyTargetNotFound)
        adminGet("/audit-logs").andExpect {
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].action") { value("CHAT_DELETE") }
            jsonPath("$.items[0].member.memberId") { value(alice) }
            jsonPath("$.items[0].chatMessage.id") { value(target) }
            jsonPath("$.items[0].reason") { value("욕설") }
        }
    }

    @Test
    fun `탈퇴한 작성자의 메시지는 사유 없이 지우고 사유가 와도 저장하지 않는다`() {
        val token = signup("bob@example.com")
        val bob = longOf("SELECT id FROM member WHERE email = 'bob@example.com'")
        val first = chatMessage(bob, "하나")
        val second = chatMessage(bob, "둘")
        delete(first, "{}").isBadRequest()
        mockMvc.delete("/api/v1/members/me") { bearer(token) }.andExpect { status { isNoContent() } }

        delete(first, "{}").isNoContent()
        delete(second).isNoContent()

        assertThat(longOf("SELECT count(*) FROM audit_log WHERE reason IS NULL")).isEqualTo(2)
        search("").andExpect {
            jsonPath("$.items[0].sender.nickname") { value("탈퇴한 사용자") }
            jsonPath("$.items[0].senderEmail") { value(nullValue()) }
        }
    }

    @Test
    fun `보관 기간이 지난 메시지는 지울 수 없다`() {
        delete(chatMessage(member("앨리스"), "만료", age = Duration.ofDays(31))).isNotFound()
    }

    private fun search(
        conditions: String,
        from: LocalDate = TODAY.minusDays(1),
    ) = adminPost("/chat-messages/search", """{"from":"$from","to":"$TODAY"$conditions}""")

    private fun delete(
        messageId: Long,
        body: String = """{"reason":"욕설"}""",
    ) = adminPost("/chat-messages/$messageId/delete", body)

    private companion object {
        val TODAY: LocalDate get() = LocalDate.now(ZoneId.of("Asia/Seoul"))
    }
}
