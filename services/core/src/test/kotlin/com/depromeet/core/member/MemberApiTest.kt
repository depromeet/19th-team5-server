package com.depromeet.core.member

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.token.RefreshTokenIssuer
import com.depromeet.core.signupBody
import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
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
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.MvcResult
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.delete
import org.springframework.test.web.servlet.get
import org.springframework.test.web.servlet.patch
import org.springframework.test.web.servlet.post
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import javax.sql.DataSource

/** 설계: docs/design/member.md */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class MemberApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @Autowired
    lateinit var dataSource: DataSource

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
    }

    // 내 정보

    @Test
    fun `온보딩 전 내 정보는 프로필이 null이다`() {
        val token = signupAndGetAccessToken()

        me(token).andExpect {
            status { isOk() }
            jsonPath("$.email") { value("user@example.com") }
            jsonPath("$.nickname") { value(null) }
            jsonPath("$.avatarId") { value(null) }
            jsonPath("$.careerLevel") { value(null) }
            jsonPath("$.role") { value("MEMBER") }
            jsonPath("$.status") { value("ACTIVE") }
            jsonPath("$.warningCount") { value(0) }
            jsonPath("$.createdAt") { exists() }
        }
    }

    @Test
    fun `토큰 없이 부르면 401 INVALID_TOKEN`() {
        mockMvc.get(ME).andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("INVALID_TOKEN") }
        }
        mockMvc
            .post("$ME/onboarding") {
                contentType = MediaType.APPLICATION_JSON
                content = onboardingBody()
            }.andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("INVALID_TOKEN") }
            }
    }

    // 온보딩

    @Test
    fun `온보딩하면 200과 내 정보를 준다`() {
        val token = signupAndGetAccessToken()

        onboard(token, onboardingBody(nickname = "차분한 수달", avatarId = 2, careerLevel = "Y1_TO_3")).andExpect {
            status { isOk() }
            jsonPath("$.nickname") { value("차분한 수달") }
            jsonPath("$.avatarId") { value(2) }
            jsonPath("$.careerLevel") { value("Y1_TO_3") }
            jsonPath("$.email") { value("user@example.com") }
        }
        me(token).andExpect {
            jsonPath("$.nickname") { value("차분한 수달") }
            jsonPath("$.avatarId") { value(2) }
            jsonPath("$.careerLevel") { value("Y1_TO_3") }
        }
    }

    @Test
    fun `이모지와 자모 닉네임도 그대로 저장한다`() {
        val token = signupAndGetAccessToken()

        onboard(token, onboardingBody(nickname = "ㅋㅋ👨‍👩‍👧!")).andExpect { status { isOk() } }

        assertThat(jdbc.queryForObject("SELECT nickname FROM member", String::class.java)).isEqualTo("ㅋㅋ👨‍👩‍👧!")
    }

    @Test
    fun `온보딩은 한 번만 된다`() {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody(nickname = "노을")).andExpect { status { isOk() } }

        onboard(token, onboardingBody(nickname = "다른이름", avatarId = 2, careerLevel = "OVER_3Y")).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("ALREADY_ONBOARDED") }
        }
        me(token).andExpect {
            jsonPath("$.nickname") { value("노을") }
            jsonPath("$.avatarId") { value(1) }
            jsonPath("$.careerLevel") { value("UNDER_1Y") }
        }
    }

    @Test
    fun `온보딩 동시 전송은 하나만 성공한다`() {
        val token = signupAndGetAccessToken()
        val threads = 8
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val results =
            try {
                (1..threads)
                    .map { i ->
                        pool.submit(
                            Callable {
                                ready.countDown()
                                start.await()
                                val response = onboard(token, onboardingBody(nickname = "노을$i")).andReturn().response
                                response.status to response.contentAsString
                            },
                        )
                    }.also {
                        ready.await()
                        start.countDown()
                    }.map { it.get(30, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        assertThat(results.count { it.first == 200 }).isEqualTo(1)
        assertThat(results.filter { it.first != 200 }).hasSize(threads - 1).allSatisfy {
            assertThat(it.first).isEqualTo(409)
            assertThat(it.second).contains("\"code\":\"ALREADY_ONBOARDED\"")
        }
        val saved = jdbc.queryForObject("SELECT nickname FROM member", String::class.java)
        assertThat(results.single { it.first == 200 }.second).contains("\"nickname\":\"$saved\"")
    }

    @Test
    fun `다른 회원이 쓰는 닉네임이면 409 DUPLICATE_NICKNAME이고 다른 닉네임으로 다시 온보딩할 수 있다`() {
        onboard(signupAndGetAccessToken(), onboardingBody(nickname = "노을")).andExpect { status { isOk() } }
        val token = signupAndGetAccessToken("other@example.com")

        onboard(token, onboardingBody(nickname = "노을")).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("DUPLICATE_NICKNAME") }
        }
        me(token).andExpect {
            jsonPath("$.nickname") { value(null) }
            jsonPath("$.avatarId") { value(null) }
        }
        onboard(token, onboardingBody(nickname = "수달")).andExpect { status { isOk() } }
    }

    @Test
    fun `같은 닉네임을 동시에 보내면 한 회원만 가진다`() {
        val tokens = (1..4).map { signupAndGetAccessToken("same$it@example.com") }
        val ready = CountDownLatch(tokens.size)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(tokens.size)
        val results =
            try {
                tokens
                    .map { token ->
                        pool.submit(
                            Callable {
                                ready.countDown()
                                start.await()
                                val response = onboard(token, onboardingBody(nickname = "노을")).andReturn().response
                                response.status to response.contentAsString
                            },
                        )
                    }.also {
                        ready.await()
                        start.countDown()
                    }.map { it.get(30, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        assertThat(results.count { it.first == 200 }).isEqualTo(1)
        assertThat(results.filter { it.first != 200 }).hasSize(tokens.size - 1).allSatisfy {
            assertThat(it.first).isEqualTo(409)
            assertThat(it.second).contains("\"code\":\"DUPLICATE_NICKNAME\"")
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member WHERE nickname = '노을'", Int::class.java)).isEqualTo(1)
    }

    @Test
    fun `탈퇴한 회원의 닉네임은 다시 쓸 수 있다`() {
        val first = signupAndGetAccessToken()
        onboard(first, onboardingBody(nickname = "노을")).andExpect { status { isOk() } }
        mockMvc.delete(ME) { header(HttpHeaders.AUTHORIZATION, "Bearer $first") }.andExpect { status { isNoContent() } }

        onboard(signupAndGetAccessToken("other@example.com"), onboardingBody(nickname = "노을")).andExpect { status { isOk() } }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"avatarId":1,"careerLevel":"UNDER_1Y"}""",
            """{"nickname":"노​을","avatarId":1,"careerLevel":"UNDER_1Y"}""",
            """{"nickname":" 노을","avatarId":1,"careerLevel":"UNDER_1Y"}""",
            """{"nickname":"가나다라마바사","avatarId":1,"careerLevel":"UNDER_1Y"}""",
            """{"nickname":"노을","avatarId":3,"careerLevel":"UNDER_1Y"}""",
            """{"nickname":"노을","careerLevel":"UNDER_1Y"}""",
            """{"nickname":"노을","avatarId":1,"careerLevel":"SENIOR"}""",
        ],
    )
    fun `온보딩 값이 빠지거나 틀리면 400 INVALID_REQUEST`(body: String) {
        val token = signupAndGetAccessToken()

        onboard(token, body).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        assertThat(jdbc.queryForObject("SELECT nickname FROM member", String::class.java)).isNull()
    }

    @Test
    fun `경력 구분 없이 온보딩할 수 있고 경력은 null이다`() {
        val token = signupAndGetAccessToken()

        onboard(token, """{"nickname":"노을","avatarId":1}""").andExpect {
            status { isOk() }
            jsonPath("$.nickname") { value("노을") }
            jsonPath("$.avatarId") { value(1) }
            jsonPath("$.careerLevel") { value(null) }
        }
        onboard(signupAndGetAccessToken("second@example.com"), """{"nickname":"수달","avatarId":1,"careerLevel":null}""")
            .andExpect {
                status { isOk() }
                jsonPath("$.careerLevel") { value(null) }
            }
    }

    @Test
    fun `경력 구분 없이 온보딩한 회원도 프로필 변경으로 경력을 정할 수 있다`() {
        val token = signupAndGetAccessToken()
        onboard(token, """{"nickname":"노을","avatarId":1}""").andExpect { status { isOk() } }

        changeProfile(token, """{"careerLevel":"Y1_TO_3"}""").andExpect {
            status { isOk() }
            jsonPath("$.careerLevel") { value("Y1_TO_3") }
            jsonPath("$.avatarId") { value(1) }
        }
    }

    @Test
    fun `경력 구분이 모르는 값이면 온보딩은 400이다`() {
        val token = signupAndGetAccessToken()

        onboard(token, """{"nickname":"노을","avatarId":1,"careerLevel":"SENIOR"}""").andExpect { status { isBadRequest() } }
        assertThat(jdbc.queryForObject("SELECT nickname FROM member", String::class.java)).isNull()
    }

    // 프로필 변경 (아바타·경력)

    @Test
    fun `아바타를 바꾸면 200과 바뀐 내 정보를 준다`() {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody(avatarId = 1)).andExpect { status { isOk() } }

        changeProfile(token, """{"avatarId":2}""").andExpect {
            status { isOk() }
            jsonPath("$.avatarId") { value(2) }
            jsonPath("$.nickname") { value("노을") }
        }
        me(token).andExpect { jsonPath("$.avatarId") { value(2) } }
    }

    @Test
    fun `경력만 보내면 경력만 바뀌고 아바타는 그대로다`() {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody(avatarId = 1, careerLevel = "UNDER_1Y")).andExpect { status { isOk() } }

        changeProfile(token, """{"careerLevel":"OVER_3Y"}""").andExpect {
            status { isOk() }
            jsonPath("$.careerLevel") { value("OVER_3Y") }
            jsonPath("$.avatarId") { value(1) }
        }
        me(token).andExpect {
            jsonPath("$.careerLevel") { value("OVER_3Y") }
            jsonPath("$.avatarId") { value(1) }
            jsonPath("$.nickname") { value("노을") }
        }
    }

    @Test
    fun `아바타만 보내면 경력은 그대로다`() {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody(avatarId = 1, careerLevel = "Y1_TO_3")).andExpect { status { isOk() } }

        changeProfile(token, """{"avatarId":2}""").andExpect { status { isOk() } }
        me(token).andExpect {
            jsonPath("$.avatarId") { value(2) }
            jsonPath("$.careerLevel") { value("Y1_TO_3") }
        }
    }

    @Test
    fun `아바타와 경력을 함께 바꿀 수 있다`() {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody(avatarId = 1, careerLevel = "UNDER_1Y")).andExpect { status { isOk() } }

        changeProfile(token, """{"avatarId":2,"careerLevel":"Y1_TO_3"}""").andExpect {
            status { isOk() }
            jsonPath("$.avatarId") { value(2) }
            jsonPath("$.careerLevel") { value("Y1_TO_3") }
        }
    }

    @Test
    fun `merge-patch 형식으로 보내도 된다`() {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody(avatarId = 1)).andExpect { status { isOk() } }

        changeProfile(token, """{"avatarId":2}""", MediaType.parseMediaType("application/merge-patch+json"))
            .andExpect { status { isOk() } }
    }

    @ParameterizedTest
    @ValueSource(
        strings = [
            """{"avatarId":2,"nickname":"새이름"}""",
            """{"careerLevel":"OVER_3Y","nickname":"새이름"}""",
            """{"avatarId":2,"unknown":1}""",
            """{"avatarId":3}""",
            """{"avatarId":null}""",
            """{"avatarId":"1"}""",
            """{"avatarId":1.5}""",
            """{"careerLevel":"SENIOR"}""",
            """{"careerLevel":"over_3y"}""",
            """{"careerLevel":null}""",
            """{"careerLevel":1}""",
            """{"avatarId":2,"careerLevel":"SENIOR"}""",
            """{}""",
        ],
    )
    fun `닉네임이나 모르는 키가 오거나 값이 틀리면 400이고 아무것도 바뀌지 않는다`(body: String) {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody(avatarId = 1)).andExpect { status { isOk() } }

        changeProfile(token, body).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_REQUEST") }
        }
        me(token).andExpect {
            jsonPath("$.avatarId") { value(1) }
            jsonPath("$.nickname") { value("노을") }
            jsonPath("$.careerLevel") { value("UNDER_1Y") }
        }
    }

    @ParameterizedTest
    @ValueSource(strings = ["""{"avatarId":2}""", """{"careerLevel":"OVER_3Y"}"""])
    fun `온보딩 전에는 409 NOT_ONBOARDED`(body: String) {
        val token = signupAndGetAccessToken()

        changeProfile(token, body).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("NOT_ONBOARDED") }
        }
        val row = jdbc.queryForMap("SELECT avatar_id, career_level FROM member")
        assertThat(row["avatar_id"]).isNull()
        assertThat(row["career_level"]).isNull()
    }

    @Test
    fun `아바타 변경이 그 사이 커밋된 비밀번호 변경을 덮어쓰지 않는다`() {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody(avatarId = 1)).andExpect { status { isOk() } }

        val result =
            whileRowLocked("UPDATE member SET password_hash = 'changed-meanwhile'") {
                changeProfile(token, """{"avatarId":2}""").andReturn()
            }

        assertThat(result.response.status).isEqualTo(200)
        val row = jdbc.queryForMap("SELECT password_hash, avatar_id FROM member")
        assertThat(row["password_hash"]).isEqualTo("changed-meanwhile")
        assertThat((row["avatar_id"] as Number).toInt()).isEqualTo(2)
    }

    @Test
    fun `경력 변경이 그 사이 커밋된 비밀번호 변경을 덮어쓰지 않는다`() {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody(careerLevel = "UNDER_1Y")).andExpect { status { isOk() } }

        val result =
            whileRowLocked("UPDATE member SET password_hash = 'changed-meanwhile'") {
                changeProfile(token, """{"careerLevel":"OVER_3Y"}""").andReturn()
            }

        assertThat(result.response.status).isEqualTo(200)
        val row = jdbc.queryForMap("SELECT password_hash, career_level FROM member")
        assertThat(row["password_hash"]).isEqualTo("changed-meanwhile")
        assertThat(row["career_level"]).isEqualTo("OVER_3Y")
    }

    @ParameterizedTest
    @ValueSource(strings = ["""{"avatarId":2}""", """{"careerLevel":"OVER_3Y"}"""])
    fun `프로필 변경이 그 사이 탈퇴한 회원을 되살리지 않는다`(body: String) {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody(avatarId = 1)).andExpect { status { isOk() } }

        val result =
            whileRowLocked(
                "UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL, " +
                    "nickname = NULL, avatar_id = NULL, career_level = NULL",
            ) { changeProfile(token, body).andReturn() }

        assertThat(result.response.status).isEqualTo(401)
        val row = jdbc.queryForMap("SELECT status, email FROM member")
        assertThat(row["status"]).isEqualTo("WITHDRAWN")
        assertThat(row["email"]).isNull()
    }

    @Test
    fun `온보딩이 저장을 기다리는 사이 탈퇴하면 409가 아니라 401 INVALID_TOKEN`() {
        val token = signupAndGetAccessToken()

        val result =
            whileRowLocked("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL") {
                onboard(token, onboardingBody()).andReturn()
            }

        assertThat(result.response.status).isEqualTo(401)
        assertThat(result.response.contentAsString).contains("INVALID_TOKEN")
        assertThat(jdbc.queryForObject("SELECT nickname FROM member", String::class.java)).isNull()
    }

    // 로그인과 겹칠 때 (ADR-0027)

    @Test
    fun `로그인이 비밀번호를 확인하는 사이 비밀번호가 바뀌면 토큰을 발급하지 않는다`() {
        signupAndGetAccessToken()
        val aliveBefore = aliveRefreshTokens()

        val result =
            whileRowLocked("UPDATE member SET password_hash = 'changed-meanwhile'") {
                loginStatus("abcd1234!").andReturn()
            }

        assertThat(result.response.status).isEqualTo(401)
        assertThat(result.response.contentAsString).contains("INVALID_CREDENTIALS")
        assertThat(aliveRefreshTokens()).isEqualTo(aliveBefore)
    }

    @Test
    fun `로그인이 비밀번호를 확인하는 사이 탈퇴하면 묶음을 만들지 않는다`() {
        signupAndGetAccessToken()
        val familiesBefore = jdbc.queryForObject("SELECT count(*) FROM refresh_token_family", Int::class.java)

        val result =
            whileRowLocked("UPDATE member SET status = 'WITHDRAWN', email = NULL, password_hash = NULL") {
                loginStatus("abcd1234!").andReturn()
            }

        assertThat(result.response.status).isEqualTo(401)
        assertThat(result.response.contentAsString).contains("INVALID_CREDENTIALS")
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token_family", Int::class.java)).isEqualTo(familiesBefore)
    }

    // 탈퇴

    @Test
    fun `탈퇴하면 204와 쿠키 삭제, 개인정보와 토큰이 지워진다`() {
        val token = signupAndGetAccessToken()
        onboard(token, onboardingBody()).andExpect { status { isOk() } }
        login() // 다른 기기

        withdraw(token).andExpect {
            status { isNoContent() }
            header { string(HttpHeaders.SET_COOKIE, containsString("refresh_token=;")) }
            header { string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")) }
        }

        val row = jdbc.queryForMap("SELECT * FROM member")
        assertThat(row["status"]).isEqualTo("WITHDRAWN")
        assertThat(listOf(row["email"], row["password_hash"], row["nickname"], row["avatar_id"], row["career_level"])).containsOnlyNulls()
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token", Int::class.java)).isZero()
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token_family", Int::class.java)).isZero()
        assertThat(jdbc.queryForObject("SELECT count(*) FROM member", Int::class.java)).isEqualTo(1)
    }

    @Test
    fun `탈퇴 뒤 남은 액세스 토큰으로는 회원 API가 401 INVALID_TOKEN`() {
        val token = signupAndGetAccessToken()
        withdraw(token).andExpect { status { isNoContent() } }

        listOf(
            me(token),
            onboard(token, onboardingBody()),
            changeProfile(token, """{"avatarId":2}"""),
            changePassword(token, "abcd1234!", "newpass99!"),
            withdraw(token),
        ).forEach {
            it.andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("INVALID_TOKEN") }
            }
        }
    }

    @Test
    fun `탈퇴 뒤 로그인과 재발급은 401`() {
        signupAndGetAccessToken()
        val (token, cookie) = login()
        withdraw(token).andExpect { status { isNoContent() } }

        mockMvc
            .post("/api/v1/auth/login") {
                contentType = MediaType.APPLICATION_JSON
                content = """{"email":"user@example.com","password":"abcd1234!"}"""
            }.andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("INVALID_CREDENTIALS") }
            }
        reissue(cookie).andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("REFRESH_TOKEN_INVALID") }
        }
    }

    @Test
    fun `탈퇴한 이메일로 다시 가입하면 새 회원이다`() {
        val token = signupAndGetAccessToken()
        val oldId = jdbc.queryForObject("SELECT id FROM member", Long::class.java)
        jdbc.update("UPDATE member SET warning_count = 2")
        withdraw(token).andExpect { status { isNoContent() } }

        val newToken = signupAndGetAccessToken()

        val newRow = jdbc.queryForMap("SELECT id, warning_count FROM member WHERE email = 'user@example.com'")
        assertThat(newRow["id"]).isNotEqualTo(oldId)
        assertThat(newRow["warning_count"]).isEqualTo(0)
        me(newToken).andExpect { status { isOk() } }
    }

    @Test
    fun `이용 제한 중에도 탈퇴할 수 있다`() {
        val token = signupAndGetAccessToken()
        jdbc.update("UPDATE member SET status = 'RESTRICTED'")

        withdraw(token).andExpect { status { isNoContent() } }
        assertThat(jdbc.queryForObject("SELECT status FROM member", String::class.java)).isEqualTo("WITHDRAWN")
    }

    // 비밀번호 변경

    @Test
    fun `비밀번호를 바꾸면 새 토큰을 주고 다른 기기는 로그아웃된다`() {
        signupAndGetAccessToken()
        val (token, cookieA) = login()
        val (_, cookieB) = login()

        val response =
            changePassword(token, "abcd1234!", "newpass99!")
                .andExpect {
                    status { isOk() }
                    jsonPath("$.tokenType") { value("Bearer") }
                    jsonPath("$.accessToken") { exists() }
                    header { string(HttpHeaders.SET_COOKIE, containsString("refresh_token=")) }
                }.andReturn()
                .response
        val cookieC = refreshCookie(response.getHeader(HttpHeaders.SET_COOKIE)!!)

        reissue(cookieA).andExpect { status { isUnauthorized() } }
        reissue(cookieB).andExpect { status { isUnauthorized() } }
        reissue(cookieC).andExpect { status { isOk() } }
        val reasons =
            jdbc.queryForList(
                "SELECT revoke_reason FROM refresh_token WHERE token_hash IN (?, ?)",
                String::class.java,
                RefreshTokenIssuer.hash(cookieA),
                RefreshTokenIssuer.hash(cookieB),
            )
        assertThat(reasons).containsOnly("PASSWORD_CHANGED").hasSize(2)
    }

    @Test
    fun `새 비밀번호로 로그인되고 옛 비밀번호로는 안 된다`() {
        val token = signupAndGetAccessToken()
        changePassword(token, "abcd1234!", "newpass99!").andExpect { status { isOk() } }

        loginStatus("newpass99!").andExpect { status { isOk() } }
        loginStatus("abcd1234!").andExpect { status { isUnauthorized() } }
    }

    @ParameterizedTest
    @ValueSource(strings = ["wrong1234!", "a1가가가가가가가가가가가가가가가가가가가가가가가가가"])
    fun `현재 비밀번호가 틀리면 400 PASSWORD_MISMATCH이고 토큰은 살아 있다`(current: String) {
        val token = signupAndGetAccessToken()

        changePassword(token, current, "newpass99!").andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("PASSWORD_MISMATCH") }
        }
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token WHERE revoked_at IS NULL", Int::class.java)).isEqualTo(1)
        loginStatus("abcd1234!").andExpect { status { isOk() } }
    }

    @ParameterizedTest
    @ValueSource(strings = ["short1", "abcdefgh"])
    fun `새 비밀번호가 규칙에 어긋나면 400 INVALID_PASSWORD_FORMAT`(newPassword: String) {
        val token = signupAndGetAccessToken()

        changePassword(token, "abcd1234!", newPassword).andExpect {
            status { isBadRequest() }
            jsonPath("$.code") { value("INVALID_PASSWORD_FORMAT") }
        }
        loginStatus("abcd1234!").andExpect { status { isOk() } }
    }

    // 헬퍼

    private fun loginStatus(password: String): ResultActionsDsl =
        mockMvc.post("/api/v1/auth/login") {
            contentType = MediaType.APPLICATION_JSON
            content = """{"email":"user@example.com","password":"$password"}"""
        }

    private fun login(
        email: String = "user@example.com",
        password: String = "abcd1234!",
    ): Pair<String, String> {
        val response =
            mockMvc
                .post("/api/v1/auth/login") {
                    contentType = MediaType.APPLICATION_JSON
                    content = """{"email":"$email","password":"$password"}"""
                }.andReturn()
                .response
        return accessToken(response.contentAsString) to refreshCookie(response.getHeader(HttpHeaders.SET_COOKIE)!!)
    }

    private fun reissue(cookie: String): ResultActionsDsl = mockMvc.post("/api/v1/auth/reissue") { cookie(Cookie("refresh_token", cookie)) }

    private fun withdraw(token: String): ResultActionsDsl =
        mockMvc.delete(ME) {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
        }

    private fun changePassword(
        token: String,
        current: String,
        new: String,
    ): ResultActionsDsl =
        mockMvc.patch("$ME/password") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = """{"currentPassword":"$current","newPassword":"$new"}"""
        }

    private fun accessToken(body: String): String = Regex("\"accessToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]

    private fun refreshCookie(setCookie: String): String = setCookie.substringAfter("refresh_token=").substringBefore(";")

    private fun aliveRefreshTokens(): Int =
        jdbc.queryForObject("SELECT count(*) FROM refresh_token WHERE revoked_at IS NULL", Int::class.java)!!

    /**
     * 다른 연결이 회원 행을 잠근 채 요청을 보낸다. 요청은 행을 읽은 뒤 잠금(쓰기나 FOR UPDATE)에서 기다린다.
     * 요청이 실제로 잠금을 기다리는 것을 확인한 뒤 잠근 쪽이 [change]를 커밋하고, 요청이 이어서 끝난다.
     * 확인하지 않으면 느린 환경에서 요청이 행을 읽기 전에 [change]가 커밋돼, 경합 없이 통과할 수 있다.
     */
    private fun whileRowLocked(
        change: String,
        request: () -> MvcResult,
    ): MvcResult =
        dataSource.connection.use { conn ->
            conn.autoCommit = false
            conn.createStatement().use { it.execute("SELECT id FROM member FOR UPDATE") }
            val pool = Executors.newSingleThreadExecutor()
            try {
                val future = pool.submit(Callable { request() })
                awaitLockWaiter()
                assertThat(future.isDone).describedAs("요청이 잠금에서 기다려야 경합이 재현된다").isFalse()
                conn.createStatement().use { it.executeUpdate(change) }
                conn.commit()
                future.get(10, TimeUnit.SECONDS)
            } finally {
                pool.shutdownNow()
            }
        }

    /** 잠금을 기다리는 DB 연결이 생길 때까지 기다린다 (최대 10초) */
    private fun awaitLockWaiter() {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10)
        while (jdbc.queryForObject("SELECT count(*) FROM pg_stat_activity WHERE wait_event_type = 'Lock'", Int::class.java)!! == 0) {
            check(System.nanoTime() < deadline) { "요청이 10초 안에 잠금에 닿지 않았다" }
            Thread.sleep(20)
        }
    }

    private fun changeProfile(
        token: String,
        body: String,
        type: MediaType = MediaType.APPLICATION_JSON,
    ): ResultActionsDsl =
        mockMvc.patch(ME) {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = type
            content = body
        }

    private fun signupAndGetAccessToken(
        email: String = "user@example.com",
        password: String = "abcd1234!",
    ): String {
        val body =
            mockMvc
                .post("/api/v1/auth/signup") {
                    contentType = MediaType.APPLICATION_JSON
                    content = mockMvc.signupBody(email, password)
                }.andReturn()
                .response.contentAsString
        return Regex("\"accessToken\":\"([^\"]+)\"").find(body)!!.groupValues[1]
    }

    private fun me(token: String): ResultActionsDsl = mockMvc.get(ME) { header(HttpHeaders.AUTHORIZATION, "Bearer $token") }

    private fun onboard(
        token: String,
        body: String,
    ): ResultActionsDsl =
        mockMvc.post("$ME/onboarding") {
            header(HttpHeaders.AUTHORIZATION, "Bearer $token")
            contentType = MediaType.APPLICATION_JSON
            content = body
        }

    private fun onboardingBody(
        nickname: String = "노을",
        avatarId: Int = 1,
        careerLevel: String = "UNDER_1Y",
    ): String = """{"nickname":"$nickname","avatarId":$avatarId,"careerLevel":"$careerLevel"}"""

    companion object {
        private const val ME = "/api/v1/members/me"
    }
}
