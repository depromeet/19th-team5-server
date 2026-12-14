package com.depromeet.core.e2e

import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import tools.jackson.databind.JsonNode
import tools.jackson.databind.json.JsonMapper
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpRequest.BodyPublishers
import java.net.http.HttpResponse
import java.net.http.HttpResponse.BodyHandlers
import java.time.Duration
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * 떠 있는 서버를 밖에서 HTTP로만 부르는 블랙박스 확인 (이슈 #116).
 *
 * [PortfolioApiTest][com.depromeet.core.resume.PortfolioApiTest]는 프로세스 안에서 임시 SeaweedFS를 쓰는 통합 테스트라
 * 서버의 `.env`·compose 설정, 실제 S3의 서명, 버킷 CORS, IAM 키 권한은 보지 못한다. 이 테스트가 그 환경을 확인한다.
 * 분기와 실패 경로는 `PortfolioApiTest`가 맡으므로 정상 흐름 하나만 둔다.
 *
 * `E2E_CORE_URL`이 없으면 건너뛴다. 그래서 기본 `./gradlew test`에는 영향이 없다.
 *
 * | 변수 | 기본값 | 뜻 |
 * | --- | --- | --- |
 * | `E2E_CORE_URL` | (없으면 건너뜀) | core 주소. 예: `http://localhost:8080` |
 * | `E2E_SEED_PASSWORD` | `1234` | 시험 계정 비밀번호. 서버의 `DEV_SEED_PASSWORD`와 같은 값 |
 * | `E2E_EXPECT_UPLOAD_HOST` | (확인 안 함) | 업로드 URL의 호스트. 실제 S3를 쓰는지 확인한다 |
 * | `E2E_APP_ORIGIN` | (확인 안 함) | 브라우저의 Origin을 흉내 내 S3 응답의 CORS 헤더를 확인한다 |
 *
 * 토큰과 서명된 URL은 실패 메시지에 넣지 않는다.
 */
@EnabledIfEnvironmentVariable(named = "E2E_CORE_URL", matches = ".+")
class PortfolioE2eTest {
    private val baseUrl = requireNotNull(System.getenv("E2E_CORE_URL")).trimEnd('/')
    private val password = System.getenv("E2E_SEED_PASSWORD")?.takeIf { it.isNotEmpty() } ?: "1234"
    private val expectUploadHost = System.getenv("E2E_EXPECT_UPLOAD_HOST")?.takeIf { it.isNotEmpty() }
    private val appOrigin = System.getenv("E2E_APP_ORIGIN")?.takeIf { it.isNotEmpty() }

    private val http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(10)).build()
    private val json = JsonMapper.builder().build()

    @Test
    fun `시작 → S3 업로드 → 완료 → 내려받기 → 삭제가 배포된 서버에서 된다`() {
        val token = login()
        val pdf = tinyPdf()
        var portfolioId: Long? = null
        try {
            // 시작
            val start = api("POST", "/api/v1/members/me/portfolios", token, mapOf("fileName" to "e2e-test.pdf", "sizeBytes" to pdf.size))
            assertEquals(201, start.statusCode(), "업로드 시작: ${start.body().take(300)}")
            val startBody = json.readTree(start.body())
            portfolioId = startBody.path("id").asLong()
            val upload = startBody.path("upload")
            val uploadUrl = URI.create(upload.path("url").asString())
            expectUploadHost?.let { assertEquals(it, uploadUrl.host, "업로드 URL의 호스트가 기대와 다르다. 서버 .env의 S3_* 설정을 확인한다") }

            // S3로 직접 PUT. 서명된 헤더를 그대로 싣는다
            val put =
                HttpRequest
                    .newBuilder(uploadUrl)
                    .timeout(Duration.ofSeconds(30))
                    .method(upload.path("method").asString(), BodyPublishers.ofByteArray(pdf))
                    .apply {
                        upload.path("headers").properties().forEach { (name, value) -> header(name, value.asString()) }
                        appOrigin?.let { header("Origin", it) }
                    }.build()
                    .let { http.send(it, BodyHandlers.ofString()) }
            assertEquals(200, put.statusCode(), "S3 PUT: ${put.body().take(300)}")
            appOrigin?.let { origin ->
                assertEquals(origin, put.headers().firstValue("access-control-allow-origin").orElse(null), "버킷 CORS가 이 origin을 허용하지 않는다")
                val exposed = put.headers().firstValue("access-control-expose-headers").orElse("")
                assertTrue(exposed.contains("ETag", ignoreCase = true), "버킷 CORS가 ETag를 노출하지 않는다: $exposed")
            }

            // 완료
            val complete = api("POST", "/api/v1/members/me/portfolios/$portfolioId/complete", token)
            assertEquals(200, complete.statusCode(), "업로드 완료: ${complete.body().take(300)}")
            assertEquals(pdf.size.toLong(), json.readTree(complete.body()).path("sizeBytes").asLong())

            // 읽기 링크로 내려받아 올린 내용과 같은지 본다
            val file = api("GET", "/api/v1/members/me/portfolios/$portfolioId/file", token)
            assertEquals(200, file.statusCode(), "읽기 링크: ${file.body().take(300)}")
            val readRequest =
                HttpRequest
                    .newBuilder(URI.create(json.readTree(file.body()).path("url").asString()))
                    .timeout(Duration.ofSeconds(30))
                    .GET()
                    .build()
            val download = http.send(readRequest, BodyHandlers.ofByteArray())
            assertEquals(200, download.statusCode(), "내려받기")
            assertContentEquals(pdf, download.body(), "내려받은 내용이 올린 것과 다르다")

            // 삭제. 지웠으면 finally에서 다시 지우지 않는다
            val delete = api("DELETE", "/api/v1/members/me/portfolios/$portfolioId", token)
            assertEquals(204, delete.statusCode(), "삭제")
            portfolioId = null

            // 서버는 DB 행을 먼저 지우고 S3 삭제 오류는 경고로만 남겨 204를 준다.
            // IAM 키에 DeleteObject가 없어도 204이므로, 방금 쓴 읽기 링크가 더는 열리지 않는지 직접 본다.
            // 없는 객체는 ListBucket이 있어야 404이고, 없으면 403이다 (DEPLOY.md의 서버용 IAM 키 점검)
            val afterDelete = http.send(readRequest, BodyHandlers.ofString())
            assertEquals(404, afterDelete.statusCode(), "삭제 뒤에도 S3에 객체가 남아 있다. 서버용 IAM 키의 DeleteObject 권한을 확인한다")
        } finally {
            // 중간에 실패해도 시험 파일을 남기지 않는다
            portfolioId?.let { runCatching { api("DELETE", "/api/v1/members/me/portfolios/$it", token) } }
        }
    }

    private fun login(): String {
        val response = api("POST", "/api/v1/auth/login", null, mapOf("email" to EMAIL, "password" to password))
        assertEquals(200, response.statusCode(), "로그인 (시험 계정 $EMAIL, E2E_SEED_PASSWORD가 서버의 DEV_SEED_PASSWORD와 같은지 확인한다)")
        val token: JsonNode = json.readTree(response.body()).path("accessToken")
        return assertNotNull(token.asString().takeIf { it.isNotEmpty() }, "액세스 토큰이 없다")
    }

    private fun api(
        method: String,
        path: String,
        token: String?,
        body: Any? = null,
    ): HttpResponse<String> {
        val request =
            HttpRequest
                .newBuilder(URI.create("$baseUrl$path"))
                .timeout(Duration.ofSeconds(30))
                .method(method, if (body == null) BodyPublishers.noBody() else BodyPublishers.ofString(json.writeValueAsString(body)))
                .apply {
                    if (body != null) header("Content-Type", "application/json")
                    token?.let { header("Authorization", "Bearer $it") }
                }.build()
        return http.send(request, BodyHandlers.ofString())
    }

    /** 서버는 크기와 앞 5바이트(`%PDF-`)만 본다 */
    private fun tinyPdf(): ByteArray =
        (
            "%PDF-1.4\n1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n2 0 obj<</Type/Pages/Kids[3 0 R]/Count 1>>endobj\n" +
                "3 0 obj<</Type/Page/Parent 2 0 R/MediaBox[0 0 200 200]>>endobj\ntrailer<</Root 1 0 R>>\n%%EOF\n"
        ).toByteArray()

    private companion object {
        /** docs/design/dev-seed.md의 시험 회원. 경험 2개, 자기소개서 1개 */
        const val EMAIL = "user1@moing.test"
    }
}
