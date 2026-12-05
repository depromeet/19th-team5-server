package com.depromeet.core.auth.web

import com.depromeet.core.auth.jwt.AccessTokenIssuer
import com.depromeet.core.auth.jwt.EphemeralSigningKeySource
import com.depromeet.core.auth.jwt.JwtConfig
import com.depromeet.core.auth.jwt.WsTicketIssuer
import com.depromeet.core.global.config.ClockConfig
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.ProblemSecurityHandler
import com.depromeet.core.global.security.SecurityConfig
import com.jayway.jsonpath.JsonPath
import com.nimbusds.jwt.SignedJWT
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest
import org.springframework.context.annotation.Import
import org.springframework.http.HttpHeaders
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.post

@WebMvcTest(controllers = [WsTicketController::class])
@Import(
    SecurityConfig::class,
    ProblemSecurityHandler::class,
    JwtConfig::class,
    EphemeralSigningKeySource::class,
    AccessTokenIssuer::class,
    WsTicketIssuer::class,
    ClockConfig::class,
    AuthorizationService::class,
)
class WsTicketWebTest {
    @Autowired
    lateinit var mockMvc: MockMvc

    @Autowired
    lateinit var accessTokenIssuer: AccessTokenIssuer

    @Test
    fun `액세스 토큰의 회원으로 30초짜리 티켓을 발급한다`() {
        val ticket = issueTicket(memberId = 123)

        assertThat(SignedJWT.parse(ticket).jwtClaimsSet.subject).isEqualTo("123")
    }

    @Test
    fun `액세스 토큰이 없으면 401 INVALID_TOKEN으로 응답한다`() {
        mockMvc.post("/api/v1/auth/ws-ticket").andExpect {
            status { isUnauthorized() }
            jsonPath("$.code") { value("INVALID_TOKEN") }
        }
    }

    @Test
    fun `티켓을 액세스 토큰 자리에 넣으면 401 INVALID_TOKEN으로 응답한다`() {
        val ticket = issueTicket(memberId = 123)

        mockMvc
            .post("/api/v1/auth/ws-ticket") {
                header(HttpHeaders.AUTHORIZATION, "Bearer $ticket")
            }.andExpect {
                status { isUnauthorized() }
                jsonPath("$.code") { value("INVALID_TOKEN") }
            }
    }

    private fun issueTicket(memberId: Long): String {
        val accessToken = accessTokenIssuer.issue(memberId = memberId, roles = listOf("MEMBER")).value
        val body =
            mockMvc
                .post("/api/v1/auth/ws-ticket") {
                    header(HttpHeaders.AUTHORIZATION, "Bearer $accessToken")
                }.andExpect {
                    status { isOk() }
                    jsonPath("$.ticket") { isString() }
                    jsonPath("$.expiresIn") { value(30) }
                }.andReturn()
                .response.contentAsString
        return JsonPath.read(body, "$.ticket")
    }
}
