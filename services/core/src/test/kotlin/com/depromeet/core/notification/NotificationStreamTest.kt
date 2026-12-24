package com.depromeet.core.notification

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.jwt.AccessTokenIssuer
import com.depromeet.core.auth.jwt.JwtProperties
import com.depromeet.core.auth.jwt.SigningKeys
import com.depromeet.core.notification.domain.RoomCancelReason
import com.depromeet.core.notification.service.NotificationService
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.extension.ExtendWith
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.test.system.CapturedOutput
import org.springframework.boot.test.system.OutputCaptureExtension
import org.springframework.boot.test.web.server.LocalServerPort
import org.springframework.context.annotation.Import
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.security.oauth2.jwt.JwtEncoder
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 설계: docs/design/notification.md 「실시간 전달 (SSE)」. 비동기 응답이라 실제 서버로 확인한다 */
@ExtendWith(OutputCaptureExtension::class)
@Import(TestcontainersConfiguration::class)
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = ["notification.stream.heartbeat=PT0.2S"])
class NotificationStreamTest {
    @LocalServerPort var port: Int = 0

    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var notificationService: NotificationService

    @Autowired lateinit var transactionManager: PlatformTransactionManager

    @Autowired lateinit var encoder: JwtEncoder

    @Autowired lateinit var keys: SigningKeys

    @Autowired lateinit var properties: JwtProperties

    @Autowired lateinit var clock: Clock

    private val opened = mutableListOf<SseClient>()
    private var sequence = 0

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
    }

    @AfterEach
    fun tearDown() {
        opened.forEach { it.close() }
        opened.clear()
    }

    @Test
    fun `토큰이 없으면 401이다`() {
        assertThat(connect(null).status).isEqualTo(401)
    }

    @Test
    fun `탈퇴한 회원은 연결하지 못한다`() {
        val member = member("WITHDRAWN")

        val response = connect(token(member))

        assertThat(response.status).isEqualTo(401)
        assertThat(response.body()).contains("INVALID_TOKEN")
    }

    @Test
    fun `내 알림이 생기면 내 연결에만 신호가 온다`() {
        val mine = member()
        val other = member()
        val first = stream(mine)
        val second = stream(mine)
        val others = stream(other)

        cancelRoomOf(mine)

        assertThat(first.awaits(SseClient.NOTIFICATION)).isTrue()
        assertThat(second.awaits(SseClient.NOTIFICATION)).isTrue()
        assertThat(others.awaits(SseClient.NOTIFICATION, seconds = 1.0)).isFalse()
    }

    @Test
    fun `연결을 열어 두면 heartbeat가 온다`() {
        assertThat(stream(member()).awaits(":heartbeat")).isTrue()
    }

    @Test
    fun `여섯 번째 연결은 가장 오래된 연결을 닫고 오류를 남기지 않는다`(output: CapturedOutput) {
        val member = member()
        val streams = (1..6).map { stream(member) }

        assertThat(streams.first().awaits(SseClient.CLOSED)).isTrue()
        cancelRoomOf(member)
        streams.drop(1).forEach { assertThat(it.awaits(SseClient.NOTIFICATION)).isTrue() }
        assertThat(output.all).doesNotContain(" ERROR ")
    }

    @Test
    fun `끊긴 연결은 개수에서 빠지고 오류를 남기지 않는다`(output: CapturedOutput) {
        val member = member()
        val streams = (1..5).map { stream(member) }
        streams.last().close()
        Thread.sleep(2_000) // heartbeat 전송이 실패해 목록에서 빠진다

        val added = stream(member)

        cancelRoomOf(member)
        assertThat(streams.first().awaits(SseClient.NOTIFICATION)).isTrue()
        assertThat(added.awaits(SseClient.NOTIFICATION)).isTrue()
        assertThat(output.all).doesNotContain(" ERROR ")
    }

    @Test
    fun `액세스 토큰이 만료되는 시각에 닫고 오류를 남기지 않는다`(output: CapturedOutput) {
        val member = member()
        val stream = connect(token(member, Duration.ofSeconds(3)))
        assertThat(stream.status).isEqualTo(200)

        assertThat(stream.awaits(SseClient.CLOSED, seconds = 8.0)).isTrue()

        Thread.sleep(500)
        assertThat(output.all).doesNotContain(" ERROR ", "AccessDeniedException", "AuthorizationDeniedException")
    }

    @Test
    fun `DB 커넥션 수보다 많이 연결해도 API가 응답한다`() {
        val members = (1..3).map { member() }
        members.forEach { member -> repeat(5) { stream(member) } }
        val request =
            HttpRequest
                .newBuilder(URI("http://localhost:$port/api/v1/notifications"))
                .header("Authorization", "Bearer ${token(members.first())}")
                .timeout(Duration.ofSeconds(5))
                .build()

        val response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString())

        assertThat(response.statusCode()).isEqualTo(200)
    }

    private fun connect(token: String?): SseClient = SseClient(port, token).also { opened += it }

    private fun stream(member: Long): SseClient =
        connect(token(member)).also {
            assertThat(it.status).isEqualTo(200)
            assertThat(it.awaits(":connected")).isTrue()
        }

    /** 남은 수명이 [lifetime]인 액세스 토큰 */
    private fun token(
        member: Long,
        lifetime: Duration = properties.accessTokenTtl,
    ): String {
        val issuedAt = Clock.offset(clock, lifetime - properties.accessTokenTtl)
        return AccessTokenIssuer(encoder, keys, properties, issuedAt).issue(member, listOf("MEMBER")).value
    }

    private fun cancelRoomOf(member: Long) {
        val startsAt = java.sql.Timestamp.from(Instant.now().plus(Duration.ofHours(3)))
        val room =
            jdbc.queryForObject(
                "INSERT INTO interview_room " +
                    "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                    "VALUES ('알림 방', 'PERSONALITY', ?, ?::timestamptz - interval '2 days', 2, 2, now(), now()) RETURNING id",
                Long::class.java,
                startsAt,
                startsAt,
            )!!
        jdbc.update(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) " +
                "VALUES (?, ?, 'INTERVIEWEE', 'RESERVED', now(), now())",
            room,
            member,
        )
        TransactionTemplate(transactionManager).executeWithoutResult {
            notificationService.notifyRoomCanceled(room, RoomCancelReason.OPERATOR, Instant.now())
        }
    }

    private fun member(status: String = "ACTIVE"): Long =
        jdbc.queryForObject(
            "INSERT INTO member (email, password_hash, role, status, created_at, updated_at) " +
                "VALUES (?, '{bcrypt}h', 'MEMBER', ?, now(), now()) RETURNING id",
            Long::class.java,
            "s${sequence++}@example.com",
            status,
        )!!
}
