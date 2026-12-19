package com.depromeet.core.lobby

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.lobby.service.CreateChatMessageResult
import com.depromeet.core.lobby.service.LobbyChatService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors

/**
 * 같은 request_id로 동시에 여러 번 CreateChatMessage가 들어와도 한 건만 저장되고
 * 모든 호출이 같은 message_id를 받는다 (AIP-155).
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
class LobbyChatConcurrencyTest {
    @Autowired
    lateinit var lobbyChatService: LobbyChatService

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Test
    fun `같은 request_id의 동시 요청은 한 건만 저장되고 모두 같은 ID를 받는다`() {
        jdbc.execute(
            "TRUNCATE lobby_chat_message, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE",
        )
        val memberId =
            jdbc.queryForObject(
                "INSERT INTO member (email, password_hash, role, status, nickname, avatar_id, career_level, created_at, updated_at) " +
                    "VALUES ('chat@example.com', '{bcrypt}h', 'MEMBER', 'ACTIVE', '모잉', 1, 'Y1_TO_3', now(), now()) RETURNING id",
                Long::class.java,
            )!!

        val requestId = UUID.randomUUID()
        val threads = 8
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val results =
            (0 until threads)
                .map {
                    pool.submit<CreateChatMessageResult> {
                        ready.countDown()
                        start.await()
                        lobbyChatService.create(memberId, "동시 재시도 채팅", null, requestId)
                    }
                }.also {
                    ready.await()
                    start.countDown()
                }.map { it.get() }
        pool.shutdown()

        assertThat(results).allMatch { it is CreateChatMessageResult.Saved }
        val ids = results.map { (it as CreateChatMessageResult.Saved).message.messageId }.toSet()
        assertThat(ids).hasSize(1)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM lobby_chat_message", Long::class.java)).isEqualTo(1L)
    }
}
