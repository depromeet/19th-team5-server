package com.depromeet.core.reservation

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.global.storage.ensureBucket
import com.depromeet.core.resume.storage.SeaweedFsContainer
import com.depromeet.core.signupBody
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.DynamicPropertyRegistry
import org.springframework.test.context.DynamicPropertySource
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.post
import software.amazon.awssdk.services.s3.S3Client
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.sql.Timestamp
import java.time.Duration
import java.time.Instant
import java.util.UUID

/** 시작 → 업로드 → 완료를 실제 SeaweedFS로 확인한다 (ADR-0071). 설계: docs/design/answer-recording.md */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class AnswerRecordingApiTest {
    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var s3: S3Client

    private val http = HttpClient.newHttpClient()
    private lateinit var token: String
    private lateinit var otherToken: String
    private var room = 0L
    private var reservation = 0L
    private var otherReservation = 0L
    private var interviewer = 0L
    private var question = 0L
    private var otherQuestion = 0L

    @BeforeEach
    fun setUp() {
        prepareBucket()
        jdbc.execute("TRUNCATE reservation, interview_room, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        token = signup("me@example.com")
        otherToken = signup("other@example.com")
        room = insertRoom(Instant.now().minus(Duration.ofMinutes(30)))
        reservation = insertReservation(memberId("me@example.com"), "INTERVIEWEE")
        otherReservation = insertReservation(memberId("other@example.com"), "INTERVIEWEE")
        signup("interviewer@example.com")
        interviewer = insertReservation(memberId("interviewer@example.com"), "INTERVIEWER")
        question = insertQuestion(reservation)
        otherQuestion = insertQuestion(otherReservation)
    }

    @Test
    fun `토큰 없이 부르면 401`() {
        mockMvc.post(path()) { json(startBody()) }.andExpect { status { isUnauthorized() } }
        mockMvc.post("${path()}/complete").andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `시작 → 업로드 → 완료하면 COMPLETE 한 행과 완료 키 객체만 남는다`() {
        val url =
            uploadUrl(
                start(token).andExpect {
                    status { isCreated() }
                    jsonPath("$.questionId") { value(question.toString()) }
                    jsonPath("$.upload.method") { value("PUT") }
                    jsonPath("$.upload.headers['Content-Type']") { value("audio/webm") }
                    jsonPath("$.upload.expiresAt") { exists() }
                },
            )
        assertThat(put(url, webm(), "audio/webm")).isEqualTo(200)

        complete(token).andExpect {
            status { isOk() }
            jsonPath("$.questionId") { value(question.toString()) }
            jsonPath("$.durationSeconds") { value(95) }
            jsonPath("$.uploadedAt") { exists() }
        }
        // 다시 불러도 같은 200
        complete(token).andExpect { status { isOk() } }

        assertThat(status()).containsExactly("COMPLETE")
        val key = jdbc.queryForObject("SELECT object_key FROM answer_recording", String::class.java)!!
        assertThat(keys()).containsExactly(key)
    }

    @Test
    fun `완료한 녹음은 다시 올릴 수 없다`() {
        uploadAll()

        start(token).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("RECORDING_ALREADY_UPLOADED") }
        }
    }

    @Test
    fun `완료 전에 다시 시작하면 앞의 업로드를 버린다`() {
        val first = uploadUrl(start(token))
        assertThat(put(first, webm(), "audio/webm")).isEqualTo(200)

        start(token).andExpect { status { isCreated() } }

        assertThat(status()).containsExactly("PENDING")
        assertThat(keys()).isEmpty()
        complete(token).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("RECORDING_UPLOAD_INCOMPLETE") }
        }
    }

    @Test
    fun `내 면접자 예약의 내 질문이 아니면 모두 404`() {
        listOf(
            start(token, q = otherQuestion),
            start(token, r = otherReservation, q = otherQuestion),
            start(token, q = 999_999),
            start(token, r = 999_999),
            start(otherToken),
            complete(token, q = otherQuestion),
            complete(otherToken),
            complete(token),
        ).forEach { it.andExpect { status { isNotFound() } } }
    }

    @Test
    fun `취소한 예약은 404`() {
        jdbc.update("UPDATE reservation SET status = 'CANCELED', cancel_reason = 'MEMBER' WHERE id = ?", reservation)

        start(token).andExpect { status { isNotFound() } }
    }

    @Test
    fun `형식, 크기, 길이를 검사한다`() {
        start(token, body = startBody(contentType = "audio/mpeg")).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_RECORDING_TYPE") }
        }
        start(token, body = startBody(size = 30L * 1024 * 1024 + 1)).andExpect {
            status { isContentTooLarge() }
            jsonPath("$.code") { value("RECORDING_TOO_LARGE") }
        }
        listOf(startBody(size = 0), startBody(duration = 0), startBody(duration = 1801), "{}").forEach { body ->
            start(token, body = body).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("INVALID_REQUEST") }
            }
        }
        assertThat(status()).isEmpty()
    }

    @Test
    fun `내용이 선언한 형식이 아니면 완료에서 지우고 400`() {
        val url = uploadUrl(start(token))
        assertThat(put(url, ByteArray(SIZE) { 1 }, "audio/webm")).isEqualTo(200)

        complete(token).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_RECORDING_TYPE") }
        }

        assertThat(status()).isEmpty()
        assertThat(keys()).isEmpty()
    }

    @Test
    fun `면접 종료 24시간이 지나면 시작할 수 없다`() {
        jdbc.update("UPDATE interview_room SET starts_at = ? WHERE id = ?", Timestamp.from(Instant.now().minus(Duration.ofHours(26))), room)

        start(token).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("RECORDING_UPLOAD_CLOSED") }
        }
    }

    @Test
    fun `탈퇴하면 녹음 행과 객체를 지운다`() {
        uploadAll()

        mockMvc.delete("/api/v1/members/me") { bearer(token) }.andExpect { status { isNoContent() } }

        assertThat(status()).isEmpty()
        assertThat(keys()).isEmpty()
        start(token).andExpect { status { isUnauthorized() } }
        complete(token).andExpect { status { isUnauthorized() } }
    }

    private fun uploadAll() {
        assertThat(put(uploadUrl(start(token)), webm(), "audio/webm")).isEqualTo(200)
        complete(token).andExpect { status { isOk() } }
    }

    private fun path(
        r: Long = reservation,
        q: Long = question,
    ) = "/api/v1/reservations/$r/questions/$q/recording"

    private fun start(
        token: String,
        r: Long = reservation,
        q: Long = question,
        body: String = startBody(),
    ): ResultActionsDsl =
        mockMvc.post(path(r, q)) {
            bearer(token)
            json(body)
        }

    private fun complete(
        token: String,
        r: Long = reservation,
        q: Long = question,
    ): ResultActionsDsl = mockMvc.post("${path(r, q)}/complete") { bearer(token) }

    private fun org.springframework.test.web.servlet.MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun org.springframework.test.web.servlet.MockHttpServletRequestDsl.json(body: String) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    private fun uploadUrl(result: ResultActionsDsl): String =
        Regex("\"url\":\"([^\"]+)\"").find(result.andReturn().response.contentAsString)!!.groupValues[1]

    private fun put(
        url: String,
        bytes: ByteArray,
        contentType: String,
    ): Int =
        http
            .send(
                HttpRequest
                    .newBuilder(URI.create(url))
                    .header("Content-Type", contentType)
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(bytes))
                    .build(),
                HttpResponse.BodyHandlers.discarding(),
            ).statusCode()

    private fun webm() = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(SIZE - 4)

    private fun status(): List<String> = jdbc.queryForList("SELECT status FROM answer_recording", String::class.java).filterNotNull()

    private fun keys(): List<String> = s3.listObjectsV2 { it.bucket(BUCKET) }.contents().map { it.key() }

    private fun signup(email: String): String {
        val body =
            mockMvc
                .post("/api/v1/auth/signup") {
                    contentType = MediaType.APPLICATION_JSON
                    content = mockMvc.signupBody(email)
                }.andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun memberId(email: String): Long = jdbc.queryForObject("SELECT id FROM member WHERE email = ?", Long::class.java, email)!!

    private fun insertRoom(startsAt: Instant): Long =
        jdbc.queryForObject(
            "INSERT INTO interview_room " +
                "(title, room_type, starts_at, opens_at, interviewee_seats, interviewer_seats, created_at, updated_at) " +
                "VALUES ('인성면접 A룸', 'PERSONALITY', ?, ?, 2, 2, now(), now()) RETURNING id",
            Long::class.java,
            Timestamp.from(startsAt),
            Timestamp.from(startsAt.minus(Duration.ofDays(2))),
        )!!

    private fun insertReservation(
        memberId: Long,
        role: String,
    ): Long =
        jdbc.queryForObject(
            "INSERT INTO reservation (room_id, member_id, role, status, created_at, updated_at) " +
                "VALUES (?, ?, ?, 'RESERVED', now(), now()) RETURNING id",
            Long::class.java,
            room,
            memberId,
            role,
        )!!

    private fun insertQuestion(intervieweeReservation: Long): Long =
        jdbc.queryForObject(
            "INSERT INTO asked_question (interviewer_reservation_id, interviewee_reservation_id, text, asked_at, request_id, created_at) " +
                "VALUES (?, ?, '질문', now(), ?, now()) RETURNING id",
            Long::class.java,
            interviewer,
            intervieweeReservation,
            UUID.randomUUID(),
        )!!

    /** 컨테이너가 S3 요청을 받을 때까지 기다린 뒤 버킷을 한 번만 만든다 */
    private fun prepareBucket() {
        if (bucketReady) {
            s3.listObjectsV2 { it.bucket(BUCKET) }.contents().forEach { o -> s3.deleteObject { it.bucket(BUCKET).key(o.key()) } }
            return
        }
        val deadline = System.currentTimeMillis() + 60_000
        while (true) {
            try {
                s3.listBuckets()
                break
            } catch (e: Exception) {
                check(System.currentTimeMillis() < deadline) { "SeaweedFS가 60초 안에 준비되지 않았다: $e" }
                Thread.sleep(500)
            }
        }
        ensureBucket(s3, BUCKET, emptyList())
        bucketReady = true
    }

    companion object {
        private const val BUCKET = "recording-api-test"
        private const val SIZE = 2000

        private val seaweedfs = SeaweedFsContainer()

        @Volatile private var bucketReady = false

        fun startBody(
            contentType: String = "audio/webm;codecs=opus",
            size: Long = SIZE.toLong(),
            duration: Int = 95,
        ): String = """{"contentType":"$contentType","sizeBytes":$size,"durationSeconds":$duration}"""

        @JvmStatic
        @DynamicPropertySource
        fun storageProperties(registry: DynamicPropertyRegistry) {
            seaweedfs.start()
            registry.add("recording.bucket") { BUCKET }
            registry.add("portfolio.storage.region") { "us-east-1" }
            registry.add("portfolio.storage.endpoint") { seaweedfs.s3Endpoint }
            registry.add("portfolio.storage.public-endpoint") { seaweedfs.publicS3Endpoint }
            registry.add("portfolio.storage.path-style") { "true" }
            registry.add("portfolio.storage.access-key") { SeaweedFsContainer.ACCESS_KEY }
            registry.add("portfolio.storage.secret-key") { SeaweedFsContainer.SECRET_KEY }
            registry.add("portfolio.storage.init-bucket") { "false" }
        }
    }
}
