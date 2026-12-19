package com.depromeet.core.resume

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.resume.storage.LocalPortfolioBucketInitializer
import com.depromeet.core.resume.storage.PortfolioStorageProperties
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
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.post
import software.amazon.awssdk.services.s3.S3Client
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse

/**
 * 시작 → 브라우저 업로드 → 완료까지를 실제 SeaweedFS로 확인한다 (ADR-0044). 설계: docs/design/resume.md 「테스트」.
 * 잠금 경합은 PortfolioServiceLockTest가 본다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class PortfolioApiTest {
    @Autowired lateinit var mockMvc: MockMvc

    @Autowired lateinit var jdbc: JdbcTemplate

    @Autowired lateinit var s3: S3Client

    private val http = HttpClient.newHttpClient()
    private lateinit var token: String
    private lateinit var otherToken: String

    @BeforeEach
    fun setUp() {
        prepareBucket()
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        token = signup("user@example.com")
        otherToken = signup("other@example.com")
    }

    /** 컨테이너가 S3 요청을 받을 때까지 기다린 뒤 버킷을 한 번만 만든다 */
    private fun prepareBucket() {
        if (bucketReady) return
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
        LocalPortfolioBucketInitializer(s3, PortfolioStorageProperties(bucket = BUCKET)).ensure()
        bucketReady = true
    }

    private fun pdf(size: Int) = "%PDF-".toByteArray() + ByteArray(size - 5) { (it % 251).toByte() }

    // 인증

    @Test
    fun `토큰 없이 부르면 5개 API 모두 401`() {
        listOf(
            mockMvc.get(BASE),
            mockMvc.post(BASE) { json(startBody()) },
            mockMvc.post("$BASE/1/complete"),
            mockMvc.get("$BASE/1/file"),
            mockMvc.delete("$BASE/1"),
        ).forEach { it.andExpect { status { isUnauthorized() } } }
    }

    @Test
    fun `탈퇴한 회원의 토큰은 모두 401 INVALID_TOKEN`() {
        val id = startId(token)
        mockMvc.delete("/api/v1/members/me") { bearer(token) }.andExpect { status { isNoContent() } }

        listOf(list(token), start(token, startBody()), complete(token, id), file(token, id), remove(token, id)).forEach {
            it.andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("INVALID_TOKEN") }
            }
        }
    }

    // 정상 흐름

    @Test
    fun `시작 → 업로드 → 완료 → 목록 → 읽기 링크로 내려받기 → 삭제`() {
        val started =
            start(token, startBody("내 포트폴리오.pdf", 5000))
                .andExpect {
                    status { isCreated() }
                    jsonPath("$.fileName") { value("내 포트폴리오.pdf") }
                    jsonPath("$.sizeBytes") { value(5000) }
                    jsonPath("$.upload.method") { value("PUT") }
                    jsonPath("$.upload.headers['Content-Type']") { value("application/pdf") }
                    jsonPath("$.upload.expiresAt") { exists() }
                }.andReturn()
                .response.contentAsString
        val id = Regex("\"id\":(\\d+)").find(started)!!.groupValues[1].toLong()
        val uploadUrl = Regex("\"url\":\"([^\"]+)\"").find(started)!!.groupValues[1]

        // 시작만 한 상태: 목록에 안 나오고 읽기 링크도 없다
        list(token).andExpect { jsonPath("$.items.length()") { value(0) } }
        file(token, id).andExpect { status { isNotFound() } }

        assertThat(putToStorage(uploadUrl, pdf(5000))).isEqualTo(200)
        complete(token, id).andExpect {
            status { isOk() }
            jsonPath("$.id") { value(id) }
            jsonPath("$.fileName") { value("내 포트폴리오.pdf") }
            jsonPath("$.sizeBytes") { value(5000) }
            jsonPath("$.uploadedAt") { exists() }
            jsonPath("$.upload") { doesNotExist() }
        }
        list(token).andExpect {
            jsonPath("$.items.length()") { value(1) }
            jsonPath("$.items[0].id") { value(id) }
        }

        val link =
            file(token, id)
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        val downloadUrl = Regex("\"url\":\"([^\"]+)\"").find(link)!!.groupValues[1]
        val downloaded = http.send(HttpRequest.newBuilder(URI.create(downloadUrl)).GET().build(), HttpResponse.BodyHandlers.ofByteArray())
        assertThat(downloaded.statusCode()).isEqualTo(200)
        assertThat(downloaded.body()).isEqualTo(pdf(5000))
        val disposition = downloaded.headers().firstValue("Content-Disposition").orElseThrow()
        assertThat(URLDecoder.decode(disposition.substringAfter("UTF-8''"), Charsets.UTF_8)).isEqualTo("내 포트폴리오.pdf")

        val key = jdbc.queryForObject("SELECT object_key FROM portfolio WHERE id = ?", String::class.java, id)!!
        remove(token, id).andExpect { status { isNoContent() } }
        assertThat(count()).isZero()
        assertThat(objectExists(key)).isFalse()
    }

    @Test
    fun `응답에 객체 키와 버킷 주소가 나오지 않는다`() {
        val body = start(token, startBody()).andReturn().response.contentAsString
        // 업로드 URL 경로에는 키가 들어 있지만 별도 필드로는 노출하지 않는다
        assertThat(body).doesNotContain("object_key", "objectKey", "bucket")
    }

    // 시작 검사

    @Test
    fun `PDF가 아닌 이름은 400 INVALID_FILE_TYPE`() {
        start(token, startBody("a.docx")).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_FILE_TYPE") }
        }
        assertThat(count()).isZero()
    }

    @Test
    fun `크기가 상한을 넘으면 413`() {
        start(token, startBody(size = 20L * 1024 * 1024 + 1)).andExpect {
            status { isPayloadTooLarge() }
            jsonPath("$.code") { value("PORTFOLIO_TOO_LARGE") }
        }
        start(token, startBody(size = 20L * 1024 * 1024)).andExpect { status { isCreated() } }
    }

    @Test
    fun `잘못된 본문은 400 INVALID_REQUEST`() {
        listOf(
            """{}""",
            """{"fileName":"a.pdf"}""",
            """{"sizeBytes":100}""",
            """{"fileName":null,"sizeBytes":100}""",
            """{"fileName":"a.pdf","sizeBytes":0}""",
            """{"fileName":"a.pdf","sizeBytes":-1}""",
            """{"fileName":"  ","sizeBytes":100}""",
            """{"fileName":"a\nb.pdf","sizeBytes":100}""",
            """{"fileName":"a.pdf","sizeBytes":"abc"}""",
        ).forEach { body ->
            start(token, body).andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("INVALID_REQUEST") }
            }
        }
        assertThat(count()).isZero()
    }

    @Test
    fun `상한까지만 시작하고 지우면 다시 된다`() {
        val first = startId(token)
        startId(token)
        start(token, startBody()).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PORTFOLIO_LIMIT_REACHED") }
        }
        remove(token, first).andExpect { status { isNoContent() } }
        start(token, startBody()).andExpect { status { isCreated() } }
    }

    @Test
    fun `만료된 업로드는 상한에 세지 않고 다음 시작이 행과 객체를 정리한다`() {
        val oldId = startId(token)
        val oldKey = jdbc.queryForObject("SELECT object_key FROM portfolio WHERE id = ?", String::class.java, oldId)!!
        s3.putObject(
            { it.bucket(BUCKET).key(oldKey) },
            software.amazon.awssdk.core.sync.RequestBody
                .fromBytes(pdf(100)),
        )
        startId(token)
        jdbc.update("UPDATE portfolio SET expires_at = now() - interval '1 minute' WHERE id = ?", oldId)

        start(token, startBody()).andExpect { status { isCreated() } }

        assertThat(count()).isEqualTo(2)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM portfolio WHERE id = ?", Int::class.java, oldId)).isZero()
        assertThat(objectExists(oldKey)).isFalse()
    }

    // 완료 검사

    @Test
    fun `올리기 전에 완료하면 409이고 올린 뒤 다시 완료하면 된다`() {
        val started = start(token, startBody(size = 1000)).andReturn().response.contentAsString
        val id = Regex("\"id\":(\\d+)").find(started)!!.groupValues[1].toLong()
        val uploadUrl = Regex("\"url\":\"([^\"]+)\"").find(started)!!.groupValues[1]

        complete(token, id).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("PORTFOLIO_UPLOAD_INCOMPLETE") }
        }
        assertThat(status(id)).isEqualTo("PENDING")

        putToStorage(uploadUrl, pdf(1000))
        complete(token, id).andExpect { status { isOk() } }
        assertThat(status(id)).isEqualTo("COMPLETE")
        complete(token, id).andExpect { status { isOk() } }
    }

    @Test
    fun `저장소가 선언과 다른 크기를 거절하므로 크기를 속인 업로드는 올라가지 않는다`() {
        val started = start(token, startBody(size = 1000)).andReturn().response.contentAsString
        val uploadUrl = Regex("\"url\":\"([^\"]+)\"").find(started)!!.groupValues[1]

        assertThat(putToStorage(uploadUrl, pdf(1001))).isEqualTo(403)
        assertThat(putToStorage(uploadUrl, pdf(999))).isEqualTo(403)
    }

    @Test
    fun `PDF가 아닌 내용을 올렸으면 완료가 400이고 행과 객체가 사라진다`() {
        val started = start(token, startBody("fake.pdf", 1000)).andReturn().response.contentAsString
        val id = Regex("\"id\":(\\d+)").find(started)!!.groupValues[1].toLong()
        val uploadUrl = Regex("\"url\":\"([^\"]+)\"").find(started)!!.groupValues[1]
        val key = jdbc.queryForObject("SELECT object_key FROM portfolio WHERE id = ?", String::class.java, id)!!
        putToStorage(uploadUrl, "<html>".toByteArray() + ByteArray(994))

        complete(token, id).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_FILE_TYPE") }
        }
        assertThat(count()).isZero()
        assertThat(objectExists(key)).isFalse()
    }

    // 소유

    @Test
    fun `남의 포트폴리오는 완료·읽기·삭제 모두 404이고 그대로 남는다`() {
        val id = startId(token)

        complete(otherToken, id).andExpect { status { isNotFound() } }
        file(otherToken, id).andExpect { status { isNotFound() } }
        remove(otherToken, id).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        list(otherToken).andExpect { jsonPath("$.items.length()") { value(0) } }
        assertThat(count()).isOne()
    }

    @Test
    fun `없는 ID는 404`() {
        complete(token, 9999).andExpect { status { isNotFound() } }
        file(token, 9999).andExpect { status { isNotFound() } }
        remove(token, 9999).andExpect { status { isNotFound() } }
    }

    // 탈퇴

    @Test
    fun `탈퇴하면 업로드 중인 것까지 행과 객체가 모두 지워진다`() {
        val done = completedId(token)
        val pendingId = startId(token)
        val keys = jdbc.queryForList("SELECT object_key FROM portfolio", String::class.java).filterNotNull()
        s3.putObject(
            { it.bucket(BUCKET).key(keys.first()) },
            software.amazon.awssdk.core.sync.RequestBody
                .fromBytes(pdf(100)),
        )
        assertThat(done).isNotEqualTo(pendingId)

        mockMvc.delete("/api/v1/members/me") { bearer(token) }.andExpect { status { isNoContent() } }

        assertThat(count()).isZero()
        keys.forEach { key -> assertThat(objectExists(key)).describedAs("객체 %s", key).isFalse() }
    }

    // 도구

    private fun completedId(token: String): Long {
        val started = start(token, startBody(size = 2000)).andReturn().response.contentAsString
        val id = Regex("\"id\":(\\d+)").find(started)!!.groupValues[1].toLong()
        putToStorage(Regex("\"url\":\"([^\"]+)\"").find(started)!!.groupValues[1], pdf(2000))
        complete(token, id).andExpect { status { isOk() } }
        return id
    }

    private fun startId(token: String): Long {
        val response =
            start(token, startBody())
                .andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        return Regex("\"id\":(\\d+)").find(response)!!.groupValues[1].toLong()
    }

    private fun putToStorage(
        url: String,
        body: ByteArray,
    ): Int =
        http
            .send(
                HttpRequest
                    .newBuilder(URI.create(url.replace("\\u0026", "&")))
                    .header("Content-Type", "application/pdf")
                    .PUT(HttpRequest.BodyPublishers.ofByteArray(body))
                    .build(),
                HttpResponse.BodyHandlers.discarding(),
            ).statusCode()

    private fun objectExists(key: String): Boolean =
        try {
            s3.headObject { it.bucket(BUCKET).key(key) }
            true
        } catch (e: software.amazon.awssdk.services.s3.model.NoSuchKeyException) {
            false
        }

    private fun status(id: Long): String = jdbc.queryForObject("SELECT status FROM portfolio WHERE id = ?", String::class.java, id)!!

    private fun count(): Int = jdbc.queryForObject("SELECT count(*) FROM portfolio", Int::class.java)!!

    private fun list(token: String): ResultActionsDsl = mockMvc.get(BASE) { bearer(token) }

    private fun start(
        token: String,
        body: String,
    ): ResultActionsDsl =
        mockMvc.post(BASE) {
            bearer(token)
            json(body)
        }

    private fun complete(
        token: String,
        id: Long,
    ): ResultActionsDsl = mockMvc.post("$BASE/$id/complete") { bearer(token) }

    private fun file(
        token: String,
        id: Long,
    ): ResultActionsDsl = mockMvc.get("$BASE/$id/file") { bearer(token) }

    private fun remove(
        token: String,
        id: Long,
    ): ResultActionsDsl = mockMvc.delete("$BASE/$id") { bearer(token) }

    private fun signup(email: String): String {
        val body =
            mockMvc
                .post("/api/v1/auth/signup") { json(mockMvc.signupBody(email)) }
                .andReturn()
                .response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun MockHttpServletRequestDsl.json(body: String) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    companion object {
        private const val BASE = "/api/v1/members/me/portfolios"
        private const val BUCKET = "portfolio-api-test"

        private val seaweedfs = SeaweedFsContainer()

        @Volatile private var bucketReady = false

        fun startBody(
            fileName: String = "이력서.pdf",
            size: Long = 1000,
        ): String = """{"fileName":"$fileName","sizeBytes":$size}"""

        @JvmStatic
        @DynamicPropertySource
        fun storageProperties(registry: DynamicPropertyRegistry) {
            seaweedfs.start()
            val endpoint = "http://localhost:${seaweedfs.s3Port}"
            registry.add("portfolio.storage.bucket") { BUCKET }
            registry.add("portfolio.storage.region") { "us-east-1" }
            registry.add("portfolio.storage.endpoint") { endpoint }
            registry.add("portfolio.storage.public-endpoint") { "http://127.0.0.1:${seaweedfs.s3Port}" }
            registry.add("portfolio.storage.path-style") { "true" }
            registry.add("portfolio.storage.access-key") { SeaweedFsContainer.ACCESS_KEY }
            registry.add("portfolio.storage.secret-key") { SeaweedFsContainer.SECRET_KEY }
        }
    }
}
