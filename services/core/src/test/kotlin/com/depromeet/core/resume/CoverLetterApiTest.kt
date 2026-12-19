package com.depromeet.core.resume

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.signupBody
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.MethodSource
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

/** 설계: docs/design/resume.md 「테스트 · API」. 잠금 경합은 CoverLetterServiceLockTest가 본다 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class CoverLetterApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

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
            mockMvc.patch("$BASE/1") { json("""{"content":"t"}""") },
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
            change(token, id, """{"content":"새 본문"}"""),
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
    fun `자소서가 없으면 빈 목록`() {
        list(token).andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(0) }
        }
    }

    @Test
    fun `등록한 순서대로 나온다`() {
        create(token, body(content = "A"))
        create(token, body(content = "B"))
        create(token, body(content = "C"))

        val response =
            list(token)
                .andExpect { status { isOk() } }
                .andReturn()
                .response.contentAsString
        assertThat(Regex("\"content\":\"([^\"]+)\"").findAll(response).map { it.groupValues[1] }.toList())
            .containsExactly("A", "B", "C")
    }

    @Test
    fun `다른 회원의 자소서는 목록에 보이지 않는다`() {
        create(signup("other@example.com"), body(content = "남의 것"))

        list(token).andExpect { jsonPath("$.items.length()") { value(0) } }
    }

    // 등록

    @Test
    fun `등록하면 201과 만든 자소서를 주고 DB에 저장한다`() {
        create(token, body(content = "첫 줄\n둘째 줄")).andExpect {
            status { isCreated() }
            header { doesNotExist(HttpHeaders.LOCATION) }
            jsonPath("$.id") { isNumber() }
            jsonPath("$.title") { doesNotExist() }
            jsonPath("$.content") { value("첫 줄\n둘째 줄") }
            jsonPath("$.createdAt") { exists() }
            jsonPath("$.updatedAt") { exists() }
        }
        assertThat(jdbc.queryForObject("SELECT content FROM cover_letter", String::class.java)).isEqualTo("첫 줄\n둘째 줄")
    }

    @Test
    fun `한 회원이 여러 개를 등록할 수 있다`() {
        repeat(5) { createId(token, body(content = "자소서 $it")) }

        assertThat(count()).isEqualTo(5)
        list(token).andExpect { jsonPath("$.items.length()") { value(5) } }
    }

    @Test
    fun `본문은 2000글자까지 되고 결합 문자도 한 글자로 센다`() {
        create(token, body(content = "é".repeat(2000))).andExpect { status { isCreated() } }
        create(token, body(content = "é".repeat(2001))).andExpect { status { isBadRequest() } }
    }

    @Test
    fun `본문에 그림 이모지는 400이고 글자 모양 기호는 201`() {
        create(token, body(content = "본문🦦")).andExpect { status { isBadRequest() } }
        create(token, body(content = "본문❤️")).andExpect { status { isBadRequest() } }
        create(token, body(content = "본문★")).andExpect { status { isCreated() } }
    }

    @Test
    fun `앞뒤 공백은 지우지 않고 그대로 저장한다`() {
        create(token, body(content = " 본문 ")).andExpect { status { isCreated() } }

        assertThat(jdbc.queryForObject("SELECT content FROM cover_letter", String::class.java)).isEqualTo(" 본문 ")
    }

    @ParameterizedTest
    @MethodSource("invalidCreateBodies")
    fun `잘못된 등록 요청은 400 INVALID_REQUEST이고 저장되지 않는다`(body: String) {
        create(token, body).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        assertThat(count()).isZero()
    }

    // 수정

    @Test
    fun `본문을 보내면 본문이 바뀌고 수정 시각이 갱신된다`() {
        val id = createId(token, body(content = "옛 본문"))
        val before = jdbc.queryForObject("SELECT updated_at FROM cover_letter WHERE id = ?", java.sql.Timestamp::class.java, id)!!

        Thread.sleep(5)
        change(token, id, """{"content":"새 본문"}""").andExpect {
            status { isOk() }
            jsonPath("$.content") { value("새 본문") }
        }
        val after = jdbc.queryForObject("SELECT updated_at FROM cover_letter WHERE id = ?", java.sql.Timestamp::class.java, id)!!
        assertThat(after).isAfter(before)
    }

    @ParameterizedTest
    @MethodSource("invalidPatches")
    fun `잘못된 수정 요청은 400이고 DB는 그대로다`(patch: String) {
        val id = createId(token, body(content = "본문"))

        change(token, id, patch).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        assertThat(jdbc.queryForObject("SELECT content FROM cover_letter", String::class.java)).isEqualTo("본문")
    }

    @Test
    fun `남의 자소서와 없는 자소서는 수정·삭제 모두 같은 404`() {
        val others = createId(signup("other@example.com"), body(content = "남의 것"))

        val mine = listOf(change(token, others, """{"content":"가로채기"}"""), remove(token, others))
        val missing = listOf(change(token, 9999, """{"content":"x"}"""), remove(token, 9999))
        val bodies =
            (mine + missing).map {
                it
                    .andExpect { status { isNotFound() } }
                    .andReturn()
                    .response.contentAsString
            }

        assertThat(bodies.map { Regex("\"code\":\"([^\"]+)\"").find(it)!!.groupValues[1] }.toSet()).containsExactly("NOT_FOUND")
        assertThat(jdbc.queryForObject("SELECT content FROM cover_letter WHERE id = ?", String::class.java, others)).isEqualTo("남의 것")
    }

    // 삭제와 탈퇴

    @Test
    fun `삭제하면 204이고 행이 없다`() {
        val id = createId(token)

        remove(token, id).andExpect { status { isNoContent() } }

        assertThat(count()).isZero()
    }

    @Test
    fun `하나를 지워도 나머지는 남는다`() {
        val first = createId(token, body(content = "A"))
        createId(token, body(content = "B"))

        remove(token, first).andExpect { status { isNoContent() } }

        assertThat(count()).isOne()
        assertThat(jdbc.queryForObject("SELECT content FROM cover_letter", String::class.java)).isEqualTo("B")
    }

    @Test
    fun `탈퇴하면 그 회원의 자소서가 모두 지워지고 다른 회원 것은 남는다`() {
        createId(token)
        createId(token)
        createId(signup("other@example.com"))

        mockMvc.delete("/api/v1/members/me") { bearer(token) }.andExpect { status { isNoContent() } }

        assertThat(count()).isOne()
    }

    private fun signup(email: String): String {
        val body =
            mockMvc
                .post("/api/v1/auth/signup") { json(mockMvc.signupBody(email)) }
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

    private fun count(): Int = jdbc.queryForObject("SELECT count(*) FROM cover_letter", Int::class.java)!!

    private fun org.springframework.test.web.servlet.MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun org.springframework.test.web.servlet.MockHttpServletRequestDsl.json(body: String) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    companion object {
        private const val BASE = "/api/v1/members/me/cover-letters"

        fun body(content: String = "자유롭게 쓴 자기소개서"): String = """{"content":${q(content)}}"""

        private fun q(s: String): String = "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\""

        @JvmStatic
        fun invalidCreateBodies(): List<String> =
            listOf(
                """{"title":"제목"}""",
                """{"content":null}""",
                """{}""",
                body(content = "   "),
                body(content = "a\tb"),
                body(content = "가".repeat(2001)),
            )

        @JvmStatic
        fun invalidPatches(): List<String> =
            listOf(
                "{}",
                """{"content":null}""",
                """{"content":123}""",
                """{"title":"새 제목"}""",
                """{"unknown":"x"}""",
                """{"content":"새 본문","unknown":"x"}""",
                """{"content":"   "}""",
                """{"content":"${"가".repeat(2001)}"}""",
            )
    }
}
