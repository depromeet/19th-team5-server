package com.depromeet.core.resume

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.resume.domain.ExperiencePolicy
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.time.Clock
import java.time.YearMonth

/** 설계: docs/design/resume.md 「테스트 · API」. 잠금 경합은 ExperienceServiceLockTest가 본다 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ExperienceApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var clock: Clock

    private lateinit var token: String

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        token = signup("user@example.com")
    }

    // 인증

    @Test
    fun `토큰 없이 부르면 4개 API 모두 401`() {
        listOf(
            mockMvc.get(BASE),
            mockMvc.post(BASE) { json(body()) },
            mockMvc.patch("$BASE/1") { json("""{"title":"t"}""") },
            mockMvc.delete("$BASE/1"),
        ).forEach { it.andExpect { status { isUnauthorized() } } }
    }

    @Test
    fun `탈퇴한 회원의 토큰은 4개 API 모두 401 INVALID_TOKEN`() {
        val id = createId(token)
        mockMvc.delete("/api/v1/members/me") { bearer(token) }.andExpect { status { isNoContent() } }

        listOf(
            list(token),
            create(token, body()),
            change(token, id, """{"title":"새 제목"}"""),
            remove(token, id),
        ).forEach {
            it.andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("INVALID_TOKEN") }
            }
        }
    }

    // 목록

    @Test
    fun `서류가 없으면 빈 목록`() {
        list(token).andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(0) }
        }
    }

    @Test
    fun `시작 월이 최근인 것 먼저, 같은 달이면 나중에 등록한 것 먼저`() {
        create(token, body(title = "A", start = "2022-01", end = "2022-05"))
        create(token, body(title = "B", start = "2024-03"))
        create(token, body(title = "C", start = "2023-07", end = "2023-08"))
        create(token, body(title = "D", start = "2024-03", end = "2024-04"))

        val body =
            list(token)
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        assertThat(Regex("\"title\":\"([^\"]+)\"").findAll(body).map { it.groupValues[1] }.toList())
            .containsExactly("D", "B", "C", "A")
    }

    @Test
    fun `다른 회원의 경험은 목록에 보이지 않는다`() {
        create(signup("other@example.com"), body(title = "남의 것"))

        list(token).andExpect { jsonPath("$.items.length()") { value(0) } }
    }

    // 등록

    @Test
    fun `등록하면 201과 만든 경험을 주고 DB에 저장한다`() {
        create(token, body(start = "2024-03", end = null)).andExpect {
            status { isCreated() }
            header { doesNotExist(HttpHeaders.LOCATION) }
            jsonPath("$.id") { isNumber() }
            jsonPath("$.title") { value("서비스 개선") }
            jsonPath("$.role") { value("기획·개발") }
            jsonPath("$.description") { value("온보딩을 개선했다") }
            jsonPath("$.startMonth") { value("2024-03") }
            jsonPath("$.endMonth") { value(null) }
            jsonPath("$.createdAt") { exists() }
            jsonPath("$.updatedAt") { exists() }
        }
        assertThat(jdbc.queryForObject("SELECT start_month::text FROM experience", String::class.java)).isEqualTo("2024-03-01")
        assertThat(jdbc.queryForObject("SELECT end_month FROM experience", String::class.java)).isNull()
    }

    @Test
    fun `내용은 결합 문자를 포함해 700글자까지 된다`() {
        create(token, body(description = "é".repeat(700))).andExpect { status { isCreated() } }
        create(token, body(description = "é".repeat(701))).andExpect { status { isBadRequest() } }
    }

    @ParameterizedTest
    @ValueSource(strings = ["수달🦦", "좋아❤️", "엄지👍🏽", "국기🇰🇷"])
    fun `제목에 그림 이모지가 있으면 400`(title: String) {
        create(token, body(title = title)).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["★ 수상", "▶ 리드", "✔ 완료"])
    fun `글자 모양 기호는 된다`(title: String) {
        create(token, body(title = title)).andExpect { status { isCreated() } }
    }

    @Test
    fun `내용의 줄바꿈은 그대로 저장한다`() {
        create(token, body(description = "첫 줄\n둘째 줄")).andExpect { status { isCreated() } }

        assertThat(jdbc.queryForObject("SELECT description FROM experience", String::class.java)).isEqualTo("첫 줄\n둘째 줄")
    }

    @ParameterizedTest
    @MethodSource("invalidCreateBodies")
    fun `규칙에 맞지 않는 등록은 400 INVALID_REQUEST이고 저장하지 않는다`(body: String) {
        create(token, body).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        assertThat(experienceCount()).isZero()
    }

    // 수정

    @Test
    fun `endMonth에 null을 보내면 재직 중으로 바꾸고 다른 필드는 그대로`() {
        val id = createId(token, body(start = "2024-03", end = "2024-05"))

        change(token, id, """{"endMonth":null}""").andExpect {
            status { isOk() }
            jsonPath("$.endMonth") { value(null) }
            jsonPath("$.title") { value("서비스 개선") }
            jsonPath("$.startMonth") { value("2024-03") }
        }
    }

    @Test
    fun `제목만 보내면 종료 월은 그대로`() {
        val id = createId(token, body(start = "2024-03", end = "2024-05"))

        change(token, id, """{"title":"새 제목"}""").andExpect {
            status { isOk() }
            jsonPath("$.title") { value("새 제목") }
            jsonPath("$.endMonth") { value("2024-05") }
        }
    }

    @Test
    fun `application json으로 보내도 된다`() {
        val id = createId(token)

        mockMvc
            .patch("$BASE/$id") {
                bearer(token)
                contentType = MediaType.APPLICATION_JSON
                content = """{"role":"리드"}"""
            }.andExpect { status { isOk() } }
    }

    @Test
    fun `시작 월만 바꿔도 기존 종료 월과 비교해 뒤면 400이고 DB는 그대로`() {
        val id = createId(token, body(start = "2024-03", end = "2024-05"))

        change(token, id, """{"startMonth":"2024-06"}""").andExpect { status { isBadRequest() } }

        assertThat(jdbc.queryForObject("SELECT start_month::text FROM experience", String::class.java)).isEqualTo("2024-03-01")
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            "{}",
            """{"nickname":"노을"}""",
            """{"title":null}""",
            """{"role":null}""",
            """{"description":null}""",
            """{"startMonth":null}""",
            """{"title":3}""",
            """{"endMonth":202405}""",
            """{"endMonth":"2024-5"}""",
            """{"title":"  "}""",
        ],
    )
    fun `규칙에 맞지 않는 수정은 400`(patch: String) {
        val id = createId(token)

        change(token, id, patch).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
    }

    // 남의 것과 없는 것

    @Test
    fun `남의 경험과 없는 경험은 수정·삭제 모두 같은 404`() {
        val others = createId(signup("other@example.com"))
        val missing = others + 1000

        val responses =
            listOf(
                change(token, others, """{"title":"가로채기"}"""),
                change(token, missing, """{"title":"가로채기"}"""),
                remove(token, others),
                remove(token, missing),
            ).map {
                it.andExpect {
                    status { isNotFound() }
                    jsonPath("$.code") { value("NOT_FOUND") }
                }
                it.andReturn().response.contentAsString
            }

        assertThat(responses.toSet()).hasSize(1)
        assertThat(jdbc.queryForObject("SELECT title FROM experience WHERE id = ?", String::class.java, others)).isEqualTo("서비스 개선")
    }

    // 삭제와 탈퇴

    @Test
    fun `삭제하면 204이고 행이 없다`() {
        val id = createId(token)

        remove(token, id).andExpect { status { isNoContent() } }

        assertThat(experienceCount()).isZero()
    }

    @Test
    fun `탈퇴하면 그 회원의 경험이 모두 지워지고 다른 회원 것은 남는다`() {
        createId(token)
        createId(token)
        createId(signup("other@example.com"))

        mockMvc.delete("/api/v1/members/me") { bearer(token) }.andExpect { status { isNoContent() } }

        assertThat(experienceCount()).isOne()
    }

    private fun signup(email: String): String {
        val body =
            mockMvc
                .post("/api/v1/auth/signup") { json("""{"email":"$email","password":"abcd1234!"}""") }
                .andReturn()
                .response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun list(token: String): ResultActionsDsl = mockMvc.get(BASE) { bearer(token) }

    private fun create(
        token: String,
        body: String,
    ): ResultActionsDsl =
        mockMvc.post(BASE) {
            bearer(token)
            json(body)
        }

    private fun createId(
        token: String,
        body: String = body(),
    ): Long {
        val response =
            create(token, body)
                .andExpect { status { isCreated() } }
                .andReturn()
                .response.contentAsString
        return Regex("\"id\":(\\d+)").find(response)!!.groupValues[1].toLong()
    }

    private fun change(
        token: String,
        id: Long,
        patch: String,
    ): ResultActionsDsl =
        mockMvc.patch("$BASE/$id") {
            bearer(token)
            contentType = MediaType.parseMediaType("application/merge-patch+json")
            content = patch
        }

    private fun remove(
        token: String,
        id: Long,
    ): ResultActionsDsl = mockMvc.delete("$BASE/$id") { bearer(token) }

    private fun experienceCount(): Int = jdbc.queryForObject("SELECT count(*) FROM experience", Int::class.java)!!

    private fun org.springframework.test.web.servlet.MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun org.springframework.test.web.servlet.MockHttpServletRequestDsl.json(body: String) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    companion object {
        private const val BASE = "/api/v1/members/me/experiences"

        fun body(
            title: String = "서비스 개선",
            role: String = "기획·개발",
            description: String = "온보딩을 개선했다",
            start: String = "2024-03",
            end: String? = null,
        ): String =
            """{"title":${q(
                title,
            )},"role":${q(role)},"description":${q(description)},"startMonth":"$start","endMonth":${end?.let { "\"$it\"" } ?: "null"}}"""

        private fun q(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

        @JvmStatic
        fun invalidCreateBodies(): List<String> {
            val nextMonth = ExperiencePolicy.thisMonth(Clock.systemUTC()).plusMonths(1).toString()
            return listOf(
                """{"role":"r","description":"d","startMonth":"2024-03"}""",
                """{"title":"t","description":"d","startMonth":"2024-03"}""",
                """{"title":"t","role":"r","startMonth":"2024-03"}""",
                """{"title":"t","role":"r","description":"d"}""",
                body(start = "2024-3"),
                body(start = "2024-13"),
                body(start = nextMonth),
                body(start = "2024-03", end = nextMonth),
                body(start = "2024-03", end = "2024-02"),
                body(title = "   "),
                body(role = "a\tb"),
                body(title = "가".repeat(51)),
                body(role = "가".repeat(31)),
            )
        }
    }
}
