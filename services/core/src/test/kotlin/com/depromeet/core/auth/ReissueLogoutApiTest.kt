package com.depromeet.core.auth

import com.depromeet.core.TestcontainersConfiguration
import com.depromeet.core.auth.token.RefreshTokenIssuer
import com.depromeet.core.signupBody
import jakarta.servlet.http.Cookie
import org.assertj.core.api.Assertions.assertThat
import org.hamcrest.Matchers.containsString
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.ResultActionsDsl
import org.springframework.test.web.servlet.post
import java.sql.Timestamp
import java.time.Instant
import java.util.concurrent.Callable
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class ReissueLogoutApiTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var jdbc: JdbcTemplate

    @BeforeEach
    fun clean() {
        jdbc.execute("TRUNCATE refresh_token, refresh_token_family, member RESTART IDENTITY CASCADE")
    }

    // 재발급

    @Test
    fun `재발급하면 200과 새 액세스 토큰, 새 쿠키를 주고 옛 토큰은 ROTATED로 폐기한다`() {
        val old = signupAndGetCookie()

        val new =
            cookieOf(
                reissue(old).andExpect {
                    status { isOk() }
                    jsonPath("$.tokenType") { value("Bearer") }
                    jsonPath("$.expiresIn") { value(1800) }
                    jsonPath("$.accessToken") { exists() }
                    header { string(HttpHeaders.SET_COOKIE, containsString("HttpOnly")) }
                    header { string(HttpHeaders.SET_COOKIE, containsString("Path=/api/v1/auth")) }
                },
            )

        assertThat(new).isNotEqualTo(old)
        assertThat(row(old)).containsEntry("revoke_reason", "ROTATED")
        assertThat(row(new)["revoked_at"]).isNull()
        assertThat(jdbc.queryForObject("SELECT count(DISTINCT family_id) FROM refresh_token", Int::class.java)).isEqualTo(1)
    }

    @Test
    fun `재발급해도 만료 시각은 늘지 않는다 (로그인 + 14일 고정)`() {
        val old = signupAndGetCookie()
        val new = cookieOf(reissue(old))

        assertThat(row(new)["expires_at"]).isEqualTo(row(old)["expires_at"])
    }

    @Test
    fun `쿠키가 없거나 모르는 토큰이면 401 REFRESH_TOKEN_INVALID다`() {
        mockMvc.post("/api/v1/auth/reissue").andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("REFRESH_TOKEN_INVALID") }
        }
        reissue("unknown-token").andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("REFRESH_TOKEN_INVALID") }
        }
    }

    @Test
    fun `만료된 토큰은 401 REFRESH_TOKEN_INVALID다`() {
        val token = signupAndGetCookie()
        jdbc.update("UPDATE refresh_token SET expires_at = ?", Timestamp.from(Instant.now().minusSeconds(1)))

        reissue(token).andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("REFRESH_TOKEN_INVALID") }
        }
    }

    @Test
    fun `방금 교체된 옛 토큰이 10초 안에 다시 오면 409 REFRESH_IN_PROGRESS이고 새 토큰은 살아 있다`() {
        val old = signupAndGetCookie()
        val new = cookieOf(reissue(old))

        reissue(old).andExpect {
            status { isConflict() }
            jsonPath("$.code") { value("REFRESH_IN_PROGRESS") }
            header { doesNotExist(HttpHeaders.SET_COOKIE) }
        }
        assertThat(row(new)["revoked_at"]).isNull()
        reissue(new).andExpect { status { isOk() } }
    }

    @Test
    fun `교체된 지 10초가 지난 옛 토큰이 오면 재사용으로 보고 묶음 전체를 폐기한다`() {
        val old = signupAndGetCookie()
        val new = cookieOf(reissue(old))
        jdbc.update(
            "UPDATE refresh_token SET revoked_at = ? WHERE token_hash = ?",
            Timestamp.from(Instant.now().minusSeconds(11)),
            RefreshTokenIssuer.hash(old),
        )

        reissue(old).andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("REFRESH_TOKEN_INVALID") }
        }

        // 401로 끝났어도 묶음 폐기는 커밋된 뒤라 남아 있다
        assertThat(row(new)).containsEntry("revoke_reason", "REUSE_DETECTED")
        reissue(new).andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `폐기되고 만료도 된 토큰이 와도 재사용 감지로 보낸다`() {
        val old = signupAndGetCookie()
        val new = cookieOf(reissue(old))
        jdbc.update(
            "UPDATE refresh_token SET revoked_at = ?, expires_at = ? WHERE token_hash = ?",
            Timestamp.from(Instant.now().minusSeconds(60)),
            Timestamp.from(Instant.now().minusSeconds(30)),
            RefreshTokenIssuer.hash(old),
        )

        reissue(old).andExpect { status { isUnauthorized() } }

        assertThat(row(new)).containsEntry("revoke_reason", "REUSE_DETECTED")
    }

    @Test
    fun `같은 토큰으로 동시에 재발급하면 하나만 새 토큰을 받고 나머지는 409다`() {
        val token = signupAndGetCookie()
        val threads = 5
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val statuses =
            try {
                (1..threads)
                    .map {
                        pool.submit(
                            Callable {
                                ready.countDown()
                                start.await()
                                reissue(token).andReturn().response.status
                            },
                        )
                    }.also {
                        ready.await()
                        start.countDown()
                    }.map { it.get(30, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        assertThat(statuses.count { it == 200 }).isEqualTo(1)
        assertThat(statuses.filter { it != 200 }).hasSize(threads - 1).containsOnly(409)
        // 묶음이 두 갈래로 갈라지지 않았다: 살아 있는 토큰은 하나
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token WHERE revoked_at IS NULL", Int::class.java)).isEqualTo(1)
    }

    @Test
    fun `재사용된 옛 토큰이 커넥션 풀 크기만큼 동시에 와도 모두 401이고 묶음이 모두 폐기된다`() {
        // 커넥션 풀 기본값 10개. 별도 트랜잭션으로 폐기하던 때는 요청마다 연결을 2개 잡아 30초 멈춘 뒤 500이었다 (ADR-0004)
        val threads = 10
        val stolen =
            (1..threads).map {
                val old = signupAndGetCookie("victim$it@example.com")
                reissue(old)
                jdbc.update(
                    "UPDATE refresh_token SET revoked_at = ? WHERE token_hash = ?",
                    Timestamp.from(Instant.now().minusSeconds(60)),
                    RefreshTokenIssuer.hash(old),
                )
                old
            }
        val ready = CountDownLatch(threads)
        val start = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(threads)
        val statuses =
            try {
                stolen
                    .map { token ->
                        pool.submit(
                            Callable {
                                ready.countDown()
                                start.await()
                                reissue(token).andReturn().response.status
                            },
                        )
                    }.also {
                        ready.await()
                        start.countDown()
                    }.map { it.get(10, TimeUnit.SECONDS) }
            } finally {
                pool.shutdownNow()
            }

        assertThat(statuses).containsOnly(401)
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token WHERE revoked_at IS NULL", Int::class.java)).isZero()
    }

    @Test
    fun `탈퇴한 회원의 토큰은 401이고 토큰은 교체되지 않는다`() {
        val token = signupAndGetCookie()
        jdbc.update("UPDATE member SET status = 'WITHDRAWN'")

        reissue(token).andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("REFRESH_TOKEN_INVALID") }
        }
        assertThat(row(token)["revoked_at"]).isNull()
        assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token", Int::class.java)).isEqualTo(1)
    }

    // 로그아웃

    @Test
    fun `로그아웃하면 204와 쿠키 삭제를 주고 토큰을 LOGOUT으로 폐기한다`() {
        val token = signupAndGetCookie()

        logout(token).andExpect {
            status { isNoContent() }
            header { string(HttpHeaders.SET_COOKIE, containsString("refresh_token=;")) }
            header { string(HttpHeaders.SET_COOKIE, containsString("Max-Age=0")) }
            header { string(HttpHeaders.SET_COOKIE, containsString("Path=/api/v1/auth")) }
        }
        assertThat(row(token)).containsEntry("revoke_reason", "LOGOUT")
        reissue(token).andExpect { status { isUnauthorized() } }
    }

    @Test
    fun `이미 로그아웃했거나 쿠키가 없어도 204다`() {
        val token = signupAndGetCookie()
        logout(token).andExpect { status { isNoContent() } }
        logout(token).andExpect { status { isNoContent() } }
        mockMvc.post("/api/v1/auth/logout").andExpect { status { isNoContent() } }
        logout("unknown-token").andExpect { status { isNoContent() } }
    }

    @Test
    fun `같은 토큰으로 재발급과 로그아웃이 동시에 와도 로그아웃 뒤 살아 있는 토큰이 없다`() {
        // 타이밍 문제라 한 번으로는 드러나지 않아 여러 번 반복한다
        repeat(20) {
            clean()
            val token = signupAndGetCookie()
            val start = CountDownLatch(1)
            val pool = Executors.newFixedThreadPool(2)
            val (reissueStatus, logoutStatus) =
                try {
                    val reissueJob = pool.submit(Callable { start.await().let { reissue(token).andReturn().response.status } })
                    val logoutJob = pool.submit(Callable { start.await().let { logout(token).andReturn().response.status } })
                    start.countDown()
                    reissueJob.get(30, TimeUnit.SECONDS) to logoutJob.get(30, TimeUnit.SECONDS)
                } finally {
                    pool.shutdownNow()
                }
            // 재발급이 먼저면 200, 로그아웃이 먼저면 폐기된 토큰이라 401이다. 500 같은 다른 응답은 실패다
            assertThat(reissueStatus).describedAs("반복 %d회차 재발급 응답", it + 1).isIn(200, 401)
            assertThat(logoutStatus).describedAs("반복 %d회차 로그아웃 응답", it + 1).isEqualTo(204)
            assertThat(jdbc.queryForObject("SELECT count(*) FROM refresh_token WHERE revoked_at IS NULL", Int::class.java))
                .describedAs("반복 %d회차", it + 1)
                .isZero()
        }
    }

    @Test
    fun `재발급과 로그아웃은 잘못된 Bearer 토큰이 붙어 와도 무시한다`() {
        val token = signupAndGetCookie()
        val new =
            cookieOf(
                mockMvc
                    .post("/api/v1/auth/reissue") {
                        cookie(Cookie("refresh_token", token))
                        header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt")
                    }.andExpect { status { isOk() } },
            )
        mockMvc
            .post("/api/v1/auth/logout") {
                cookie(Cookie("refresh_token", new))
                header(HttpHeaders.AUTHORIZATION, "Bearer not-a-jwt")
            }.andExpect { status { isNoContent() } }
    }

    private fun signupAndGetCookie(email: String = "user@example.com"): String =
        cookieOf(
            mockMvc.post("/api/v1/auth/signup") {
                contentType = MediaType.APPLICATION_JSON
                content = mockMvc.signupBody(email)
            },
        )

    private fun reissue(token: String): ResultActionsDsl = mockMvc.post("/api/v1/auth/reissue") { cookie(Cookie("refresh_token", token)) }

    private fun logout(token: String): ResultActionsDsl = mockMvc.post("/api/v1/auth/logout") { cookie(Cookie("refresh_token", token)) }

    private fun cookieOf(actions: ResultActionsDsl): String =
        actions
            .andReturn()
            .response
            .getHeader(HttpHeaders.SET_COOKIE)!!
            .substringAfter("refresh_token=")
            .substringBefore(";")

    private fun row(token: String): Map<String, Any?> =
        jdbc.queryForMap(
            "SELECT expires_at, revoked_at, revoke_reason FROM refresh_token WHERE token_hash = ?",
            RefreshTokenIssuer.hash(token),
        )
}
