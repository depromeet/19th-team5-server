package com.depromeet.core.notice

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.loginBody
import com.depromeet.core.signupBody
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.nullValue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.junit.jupiter.params.ParameterizedTest
import org.junit.jupiter.params.provider.ValueSource
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockHttpServletRequestDsl
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Instant

/** 설계: docs/design/lobby.md 「공지」 (LOB-09). 배너 선택 규칙, 목록 순서, 권한, 입력 검증을 확인한다 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class NoticeApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    private lateinit var member: String
    private lateinit var admin: String

    @BeforeEach
    fun setUp() {
        jdbc.execute("TRUNCATE notice, refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
        member = signup("user@example.com")
        signup("admin@example.com")
        jdbc.update("UPDATE member SET role = 'ADMIN' WHERE email = 'admin@example.com'")
        admin = login("admin@example.com") // 역할은 토큰에 들어 있어서 바꾼 뒤 다시 로그인한다
    }

    // 배너

    @Test
    fun `공지가 하나도 없으면 배너는 200이고 notice가 null이다`() {
        mockMvc.get(BANNER).andExpect {
            status { isOk() }
            jsonPath("$.notice") { value(nullValue()) }
        }
    }

    @Test
    fun `고정된 공지가 없으면 최신 공지가 배너다`() {
        insert("오래된 공지", at = "2026-12-01T00:00:00Z")
        insert("최신 공지", at = "2026-12-03T00:00:00Z")
        insert("중간 공지", at = "2026-12-02T00:00:00Z")

        mockMvc.get(BANNER).andExpect {
            status { isOk() }
            jsonPath("$.notice.title") { value("최신 공지") }
            jsonPath("$.notice.pinned") { value(false) }
        }
    }

    @Test
    fun `고정된 공지가 있으면 더 최신 공지가 있어도 고정된 공지가 배너다`() {
        insert("고정 공지", pinned = true, at = "2026-12-01T00:00:00Z")
        insert("최신 공지", at = "2026-12-03T00:00:00Z")

        mockMvc.get(BANNER).andExpect { jsonPath("$.notice.title") { value("고정 공지") } }
    }

    @Test
    fun `고정된 공지가 여러 건이면 그중 최신이 배너다`() {
        insert("오래된 고정", pinned = true, at = "2026-12-01T00:00:00Z")
        insert("최신 고정", pinned = true, at = "2026-12-02T00:00:00Z")
        insert("고정 아닌 최신", at = "2026-12-03T00:00:00Z")

        mockMvc.get(BANNER).andExpect { jsonPath("$.notice.title") { value("최신 고정") } }
    }

    @Test
    fun `작성 시각이 같으면 id가 큰 공지가 먼저다`() {
        insert("먼저 등록", at = "2026-12-01T00:00:00Z")
        insert("나중 등록", at = "2026-12-01T00:00:00Z")

        mockMvc.get(BANNER).andExpect { jsonPath("$.notice.title") { value("나중 등록") } }
        mockMvc.get(LIST) { bearer(member) }.andExpect {
            jsonPath("$.items[0].title") { value("나중 등록") }
            jsonPath("$.items[1].title") { value("먼저 등록") }
        }
    }

    @Test
    fun `만료되거나 깨진 액세스 토큰이 붙어 있어도 배너는 401이 아니라 200이다`() {
        mockMvc
            .get(BANNER) { header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt") }
            .andExpect { status { isOk() } }
    }

    @Test
    fun `배너 응답에 회원 ID는 없고 공지 필드만 있다`() {
        insert("점검 안내", content = "새벽 점검", pinned = true, at = "2026-12-01T00:00:00Z")

        val body =
            mockMvc
                .get(BANNER)
                .andReturn()
                .response.contentAsString
        assertThat(body).contains("\"id\"", "\"title\":\"점검 안내\"", "\"content\":\"새벽 점검\"", "\"pinned\":true", "\"createdAt\"")
        assertThat(body).doesNotContain("memberId")
    }

    // 목록

    @Test
    fun `목록은 토큰이 없으면 401이다`() {
        mockMvc.get(LIST).andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `공지가 없으면 목록은 빈 배열이다`() {
        mockMvc.get(LIST) { bearer(member) }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(0) }
        }
    }

    @Test
    fun `목록은 고정 여부와 상관없이 최신순이다`() {
        insert("가장 오래된 고정", pinned = true, at = "2026-12-01T00:00:00Z")
        insert("중간", at = "2026-12-02T00:00:00Z")
        insert("최신", at = "2026-12-03T00:00:00Z")

        mockMvc.get(LIST) { bearer(member) }.andExpect {
            status { isOk() }
            jsonPath("$.items.length()") { value(3) }
            jsonPath("$.items[0].title") { value("최신") }
            jsonPath("$.items[1].title") { value("중간") }
            jsonPath("$.items[2].title") { value("가장 오래된 고정") }
            jsonPath("$.items[2].pinned") { value(true) }
        }
    }

    // 운영자 권한

    @Test
    fun `토큰 없이 운영자 API를 부르면 401이다`() {
        listOf(
            mockMvc.post(ADMIN) { json(VALID_CREATE) },
            mockMvc.patch("$ADMIN/1") { json("""{"pinned":true}""") },
            mockMvc.delete("$ADMIN/1"),
        ).forEach { it.andExpect { status { isUnauthorized() } } }
    }

    @Test
    fun `MEMBER 토큰은 운영자 API가 403 FORBIDDEN이고 아무것도 바뀌지 않는다`() {
        val id = insert("기존 공지", at = "2026-12-01T00:00:00Z")

        listOf(
            mockMvc.post(ADMIN) {
                bearer(member)
                json(VALID_CREATE)
            },
            mockMvc.patch("$ADMIN/$id") {
                bearer(member)
                json("""{"title":"바뀜"}""")
            },
            delete(id, member),
        ).forEach {
            it.andExpect {
                status { isForbidden() }
                jsonPath("$.code") { value("FORBIDDEN") }
            }
        }
        assertThat(count()).isEqualTo(1)
        assertThat(titleOf(id)).isEqualTo("기존 공지")
    }

    @Test
    fun `탈퇴한 회원의 토큰은 목록과 운영자 API가 401 INVALID_TOKEN이다`() {
        val id = insert("기존 공지", at = "2026-12-01T00:00:00Z")
        mockMvc.delete("/api/v1/members/me") { bearer(admin) }.andExpect { status { isNoContent() } }
        mockMvc.delete("/api/v1/members/me") { bearer(member) }.andExpect { status { isNoContent() } }

        listOf(
            mockMvc.get(LIST) { bearer(member) },
            mockMvc.post(ADMIN) {
                bearer(admin)
                json(VALID_CREATE)
            },
            mockMvc.patch("$ADMIN/$id") {
                bearer(admin)
                json(PATCH_TITLE)
            },
            delete(id, admin),
        ).forEach {
            it.andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("INVALID_TOKEN") }
            }
        }
        assertThat(count()).isEqualTo(1)
        assertThat(titleOf(id)).isEqualTo("기존 공지")
        mockMvc.get(BANNER).andExpect { status { isOk() } }
    }

    // 등록

    @Test
    fun `운영자가 등록하면 201이고 고정은 기본으로 꺼져 있다`() {
        mockMvc
            .post(ADMIN) {
                bearer(admin)
                json("""{"title":"11.21 (토) 02-04시 새벽 점검 안내","content":"첫 줄\n둘째 줄"}""")
            }.andExpect {
                status { isCreated() }
                jsonPath("$.id") { exists() }
                jsonPath("$.title") { value("11.21 (토) 02-04시 새벽 점검 안내") }
                jsonPath("$.content") { value("첫 줄\n둘째 줄") }
                jsonPath("$.pinned") { value(false) }
                jsonPath("$.createdAt") { exists() }
            }
        assertThat(count()).isEqualTo(1)
    }

    @Test
    fun `고정해서 등록할 수 있고 곧바로 배너가 된다`() {
        insert("기존 공지", at = "2026-12-01T00:00:00Z")

        mockMvc
            .post(ADMIN) {
                bearer(admin)
                json("""{"title":"새 고정","content":"본문","pinned":true}""")
            }.andExpect { status { isCreated() } }

        mockMvc.get(BANNER).andExpect { jsonPath("$.notice.title") { value("새 고정") } }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"content":"본문"}""",
            """{"title":"제목"}""",
            """{"title":"","content":"본문"}""",
            """{"title":"   ","content":"본문"}""",
            """{"title":"제목","content":""}""",
            """{"title":"제목","content":"   "}""",
            """{"title":"두\n줄","content":"본문"}""",
            """{"title":"A\u2028B","content":"본문"}""",
            """{"title":"A\u2029B","content":"본문"}""",
            """{"title":"제목","content":"본문","pinned":"yes"}""",
        ],
    )
    fun `필드가 없거나 규칙을 어기면 등록은 400 INVALID_REQUEST이고 저장되지 않는다`(body: String) {
        mockMvc
            .post(ADMIN) {
                bearer(admin)
                json(body)
            }.andExpect {
                status { isBadRequest() }
                jsonPath("$.code") { value("INVALID_REQUEST") }
            }
        assertThat(count()).isZero()
    }

    @Test
    fun `제목 50자와 본문 2000자는 되고 51자와 2001자는 400이다`() {
        create("가".repeat(50), "나".repeat(2000)).andExpect { status { isCreated() } }
        create("가".repeat(51), "본문").andExpect { status { isBadRequest() } }
        create("제목", "나".repeat(2001)).andExpect { status { isBadRequest() } }
    }

    @Test
    fun `그림 이모지는 글자 1개로 센다`() {
        create("😀".repeat(50), "😀".repeat(2000)).andExpect { status { isCreated() } }
        create("😀".repeat(51), "본문").andExpect { status { isBadRequest() } }
    }

    // 수정·고정

    @Test
    fun `PATCH로 보낸 필드만 바뀌고 작성일과 목록 순서는 그대로다`() {
        val old = insert("오래된 공지", content = "본문", at = "2026-12-01T00:00:00Z")
        insert("최신 공지", at = "2026-12-02T00:00:00Z")

        mockMvc
            .patch("$ADMIN/$old") {
                bearer(admin)
                json("""{"title":"수정한 제목"}""")
            }.andExpect {
                status { isOk() }
                jsonPath("$.id") { value(old.toInt()) }
                jsonPath("$.title") { value("수정한 제목") }
                jsonPath("$.content") { value("본문") }
                jsonPath("$.createdAt") { value("2026-12-01T00:00:00Z") }
            }

        mockMvc.get(LIST) { bearer(member) }.andExpect { jsonPath("$.items[1].title") { value("수정한 제목") } }
    }

    @Test
    fun `고정하면 배너가 바뀌고 해제하면 최신 공지로 돌아간다`() {
        val old = insert("오래된 공지", at = "2026-12-01T00:00:00Z")
        insert("최신 공지", at = "2026-12-02T00:00:00Z")

        patch(old, """{"pinned":true}""").andExpect { jsonPath("$.pinned") { value(true) } }
        mockMvc.get(BANNER).andExpect { jsonPath("$.notice.title") { value("오래된 공지") } }

        patch(old, """{"pinned":false}""").andExpect { jsonPath("$.pinned") { value(false) } }
        mockMvc.get(BANNER).andExpect { jsonPath("$.notice.title") { value("최신 공지") } }
    }

    @Test
    fun `merge-patch 미디어 타입도 받는다`() {
        val id = insert("공지", at = "2026-12-01T00:00:00Z")

        mockMvc
            .patch("$ADMIN/$id") {
                bearer(admin)
                contentType = MediaType.valueOf("application/merge-patch+json")
                content = """{"pinned":true}"""
            }.andExpect { status { isOk() } }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{}""",
            """{"title":null}""",
            """{"content":null}""",
            """{"pinned":null}""",
            """{"title":""}""",
            """{"title":1}""",
            """{"pinned":"true"}""",
            """{"unknown":"x"}""",
            """{"title":"제목","unknown":"x"}""",
        ],
    )
    fun `바꿀 값이 없거나 틀리면 PATCH는 400이고 바뀌지 않는다`(body: String) {
        val id = insert("기존 공지", at = "2026-12-01T00:00:00Z")

        patch(id, body).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        assertThat(titleOf(id)).isEqualTo("기존 공지")
    }

    @Test
    fun `없는 공지는 PATCH와 DELETE가 404 NOT_FOUND다`() {
        patch(999, """{"pinned":true}""").andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
        delete("999", admin).andExpect {
            status { isNotFound() }
            jsonPath("$.code") { value("NOT_FOUND") }
        }
    }

    // 삭제

    @Test
    fun `삭제하면 204이고 목록과 배너에서 사라진다`() {
        insert("남는 공지", at = "2026-12-01T00:00:00Z")
        val pinned = insert("지울 고정 공지", pinned = true, at = "2026-12-02T00:00:00Z")

        delete(pinned, admin).andExpect { status { isNoContent() } }

        assertThat(count()).isEqualTo(1)
        mockMvc.get(BANNER).andExpect { jsonPath("$.notice.title") { value("남는 공지") } }
        delete(pinned, admin).andExpect { status { isNotFound() } }
    }

    @Test
    fun `공지를 모두 지우면 배너는 다시 null이다`() {
        val id = insert("유일한 공지", at = "2026-12-01T00:00:00Z")

        delete(id, admin).andExpect { status { isNoContent() } }

        mockMvc.get(BANNER).andExpect { jsonPath("$.notice") { value(nullValue()) } }
    }

    // 도구

    private fun create(
        title: String,
        content: String,
    ): ResultActionsDsl =
        mockMvc.post(ADMIN) {
            bearer(admin)
            json("""{"title":"$title","content":"$content"}""")
        }

    private fun patch(
        id: Long,
        body: String,
    ): ResultActionsDsl =
        mockMvc.patch("$ADMIN/$id") {
            bearer(admin)
            json(body)
        }

    private fun insert(
        title: String,
        content: String = "본문",
        pinned: Boolean = false,
        at: String,
    ): Long {
        val createdAt = Timestamp.from(Instant.parse(at))
        return jdbc.queryForObject(
            "INSERT INTO notice (title, content, pinned, created_at, updated_at) VALUES (?, ?, ?, ?, ?) RETURNING id",
            Long::class.java,
            title,
            content,
            pinned,
            createdAt,
            createdAt,
        )!!
    }

    private fun count(): Int = jdbc.queryForObject("SELECT count(*) FROM notice", Int::class.java)!!

    private fun titleOf(id: Long): String = jdbc.queryForObject("SELECT title FROM notice WHERE id = ?", String::class.java, id)!!

    private fun delete(
        id: Any,
        token: String,
    ): ResultActionsDsl =
        mockMvc.post("$ADMIN/$id/delete") {
            bearer(token)
            json("""{"reason":"잘못 등록"}""")
        }

    private fun signup(email: String): String = tokenOf(mockMvc.post("/api/v1/auth/signup") { json(mockMvc.signupBody(email)) })

    private fun login(email: String): String = tokenOf(mockMvc.post("/api/v1/auth/login") { json(loginBody(email)) })

    private fun tokenOf(result: ResultActionsDsl): String {
        val body = result.andReturn().response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun MockHttpServletRequestDsl.bearer(token: String) {
        header(HttpHeaders.AUTHORIZATION, "Bearer $token")
    }

    private fun MockHttpServletRequestDsl.json(body: String) {
        contentType = MediaType.APPLICATION_JSON
        content = body
    }

    private companion object {
        const val BANNER = "/api/v1/notices/banner"
        const val LIST = "/api/v1/notices"
        const val ADMIN = "/api/v1/admin/notices"
        const val PATCH_TITLE = """{"title":"바뀜"}"""
        const val VALID_CREATE = """{"title":"제목","content":"본문"}"""
    }
}
