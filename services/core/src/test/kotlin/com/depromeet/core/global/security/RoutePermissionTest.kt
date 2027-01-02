package com.depromeet.core.global.security

import com.depromeet.core.TestcontainersConfiguration
import org.assertj.core.api.Assertions.assertThat
import org.junit.jupiter.api.Test
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.beans.factory.annotation.Qualifier
import org.springframework.boot.test.context.SpringBootTest
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc
import org.springframework.context.annotation.Import
import org.springframework.http.HttpMethod
import org.springframework.test.web.servlet.MockMvc
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders.request
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping

/**
 * 권한을 정하지 않은 라우트가 생기면 실패한다 (ADR-0033, docs/design/authz.md 「라우트 검사」).
 * 이 테스트는 라우트마다 권한이 정해졌는지만 본다. 정해진 대로 거부하는지는 AuthorizationServiceTest가 본다.
 */
@Import(TestcontainersConfiguration::class)
@SpringBootTest
@AutoConfigureMockMvc
class RoutePermissionTest {
    @Autowired
    @Qualifier("requestMappingHandlerMapping")
    lateinit var handlerMapping: RequestMappingHandlerMapping

    @Autowired
    lateinit var mockMvc: MockMvc

    @Test
    fun `앱의 라우트와 권한 목록이 같다`() {
        val routes = appRoutes()

        assertThat(routes - permissionOf.keys)
            .withFailMessage { "권한이 정해지지 않은 라우트: ${routes - permissionOf.keys}" }
            .isEmpty()
        assertThat(permissionOf.keys - routes)
            .withFailMessage { "앱에 없는 라우트가 권한 목록에 남아 있다: ${permissionOf.keys - routes}" }
            .isEmpty()
    }

    @Test
    fun `목록의 권한 이름은 권한 표에 있다`() {
        val known = Permission.entries.map { it.key }.toSet() + PUBLIC
        val unknown = permissionOf.values.toSet() - known

        assertThat(unknown).withFailMessage { "권한 표에 없는 권한 이름: $unknown" }.isEmpty()
    }

    /**
     * 목록의 PUBLIC과 SecurityConfig의 permitAll이 같은지 실제 요청으로 확인한다.
     * 토큰 없이 부를 때 PUBLIC 라우트는 Spring Security의 401 INVALID_TOKEN을 받지 않고, 나머지는 받는다.
     */
    @Test
    fun `PUBLIC 라우트만 토큰 없이 통과한다`() {
        val mismatched =
            permissionOf.mapNotNull { (route, permission) ->
                val blockedBySecurity = isBlockedWithoutToken(route)
                val expectedBlocked = permission != PUBLIC
                if (blockedBySecurity == expectedBlocked) {
                    null
                } else {
                    "$route (목록: $permission, 토큰 없이 ${if (blockedBySecurity) "막힘" else "통과"})"
                }
            }

        assertThat(mismatched).withFailMessage { "목록과 SecurityConfig가 다르다: $mismatched" }.isEmpty()
    }

    private fun appRoutes(): Set<String> =
        handlerMapping.handlerMethods
            .filterValues { !it.beanType.name.startsWith("org.springframework.") } // Spring Boot 기본 /error
            .keys
            .flatMap { info ->
                val methods = info.methodsCondition.methods.map { it.name }
                val paths = info.pathPatternsCondition!!.patternValues
                check(methods.isNotEmpty()) { "메서드를 지정하지 않은 매핑: $info" }
                methods.flatMap { method -> paths.map { "$method $it" } }
            }.toSet()

    private fun isBlockedWithoutToken(route: String): Boolean {
        val (method, path) = route.split(" ", limit = 2)
        val result =
            mockMvc
                .perform(request(HttpMethod.valueOf(method), path.replace(PATH_VARIABLE, "1")))
                .andReturn()
                .response
        return result.status == 401 && result.contentAsString.contains("\"INVALID_TOKEN\"")
    }

    private companion object {
        const val PUBLIC = "PUBLIC"
        val PATH_VARIABLE = Regex("\\{[^}]+}")

        /** docs/design/authz.md 「현재 구현 라우트 매핑」과 같은 목록이다. API를 추가·삭제하면 함께 고친다 */
        val permissionOf =
            mapOf(
                "POST /api/v1/auth/email-verifications" to PUBLIC,
                "POST /api/v1/auth/email-verifications/confirm" to PUBLIC,
                "POST /api/v1/auth/signup" to PUBLIC,
                "POST /api/v1/auth/password-reset" to PUBLIC,
                "POST /api/v1/auth/login" to PUBLIC,
                "POST /api/v1/auth/reissue" to PUBLIC,
                "POST /api/v1/auth/logout" to PUBLIC,
                "GET /api/v1/terms/privacy" to PUBLIC,
                "POST /api/v1/auth/ws-ticket" to "session:ws-ticket",
                "GET /.well-known/jwks.json" to PUBLIC,
                "GET /api/v1/members/me" to "member:read",
                "POST /api/v1/members/me/onboarding" to "profile:complete",
                "PATCH /api/v1/members/me" to "profile:update",
                "PATCH /api/v1/members/me/password" to "password:change",
                "DELETE /api/v1/members/me" to "member:withdraw",
                "GET /api/v1/members/me/interview-records" to "reservation:read",
                "GET /api/v1/members/me/experiences" to "resume:read",
                "POST /api/v1/members/me/experiences" to "resume:write",
                "PATCH /api/v1/members/me/experiences/{experienceId}" to "resume:write",
                "DELETE /api/v1/members/me/experiences/{experienceId}" to "resume:write",
                "GET /api/v1/members/me/cover-letters" to "resume:read",
                "POST /api/v1/members/me/cover-letters" to "resume:write",
                "PATCH /api/v1/members/me/cover-letters/{coverLetterId}" to "resume:write",
                "DELETE /api/v1/members/me/cover-letters/{coverLetterId}" to "resume:write",
                "GET /api/v1/members/me/portfolios" to "resume:read",
                "POST /api/v1/members/me/portfolios" to "resume:write",
                "POST /api/v1/members/me/portfolios/{portfolioId}/complete" to "resume:write",
                "GET /api/v1/members/me/portfolios/{portfolioId}/file" to "resume:read",
                "DELETE /api/v1/members/me/portfolios/{portfolioId}" to "resume:write",
                "POST /api/v1/reservations/{reservationId}/questions/{questionId}/recording" to "recording:upload",
                "POST /api/v1/reservations/{reservationId}/questions/{questionId}/recording/complete" to "recording:upload",
                "GET /api/v1/interview-rooms" to "room:list",
                "GET /api/v1/interview-rooms/{roomId}" to "room:read",
                "POST /api/v1/admin/interview-rooms" to "room:create",
                "GET /api/v1/admin/interview-rooms" to "admin-room:read",
                "GET /api/v1/admin/interview-rooms/{roomId}" to "admin-room:read",
                "POST /api/v1/admin/interview-rooms/{roomId}/cancel" to "room:cancel",
                "POST /api/v1/admin/interview-rooms/{roomId}/start" to "room:start",
                "POST /api/v1/admin/interview-rooms/{roomId}/compensate" to "room:compensate",
                "POST /api/v1/admin/members/search" to "admin-member:read",
                "GET /api/v1/admin/members/{memberId}" to "admin-member:read",
                "GET /api/v1/admin/members/{memberId}/reservations" to "admin-member:read",
                "GET /api/v1/admin/members/{memberId}/ticket-transactions" to "admin-member:read",
                "POST /api/v1/admin/members/{memberId}/adjust-tickets" to "ticket:adjust",
                "POST /api/v1/admin/members/{memberId}/cancel-warning" to "warning:cancel",
                "POST /api/v1/admin/members/{memberId}/lift-restriction" to "restriction:lift",
                "POST /api/v1/admin/chat-messages/search" to "admin-chat:read",
                "POST /api/v1/admin/chat-messages/{messageId}/delete" to "chat:delete",
                "GET /api/v1/admin/audit-logs" to "audit-log:read",
                "POST /api/v1/room-requests" to "room-request:create",
                "GET /api/v1/room-requests/quota" to "room-request:create",
                "POST /api/v1/reservations" to "reservation:create",
                "GET /api/v1/reservations" to "reservation:read",
                "GET /api/v1/reservations/{reservationId}" to "reservation:read",
                "DELETE /api/v1/reservations/{reservationId}" to "reservation:cancel",
                "GET /api/v1/interview-rooms/{roomId}/evaluations" to "evaluation:read",
                "GET /api/v1/interview-rooms/{roomId}/interviewees" to "resume:read",
                "GET /api/v1/interview-rooms/{roomId}/interviewees/{intervieweeId}/questions" to "question:read",
                "PUT /api/v1/interview-rooms/{roomId}/interviewees/{intervieweeId}/questions" to "question:write",
                "GET /api/v1/members/me/questions" to "question:archive",
                "POST /api/v1/interview-rooms/{roomId}/evaluations" to "evaluation:submit",
                "GET /api/v1/reservations/{reservationId}/result" to "feedback:read",
                "PUT /api/v1/reservations/{reservationId}/likes/{interviewerId}" to "like:give",
                "DELETE /api/v1/reservations/{reservationId}/likes/{interviewerId}" to "like:give",
                "POST /api/v1/service-reviews" to "service-review:write",
                "GET /api/v1/admin/room-requests" to "room-request:list",
                "PATCH /api/v1/admin/room-requests/{requestId}" to "room-request:review",
                "GET /api/v1/notifications" to "notification:read",
                "GET /api/v1/notifications/stream" to "notification:read",
                "PUT /api/v1/notifications/{notificationId}/read" to "notification:update",
                "GET /api/v1/lobby/chat-messages" to "lobby-chat:read",
                "GET /api/v1/notices/banner" to PUBLIC,
                "GET /api/v1/notices" to "notice:list",
                "POST /api/v1/admin/notices" to "notice:write",
                "PATCH /api/v1/admin/notices/{noticeId}" to "notice:write",
                "POST /api/v1/admin/notices/{noticeId}/delete" to "notice:write",
                // API 문서(springdoc). local 프로필에서만 켜진다
                "GET /v3/api-docs" to PUBLIC,
                "GET /v3/api-docs.yaml" to PUBLIC,
                "GET /v3/api-docs/swagger-config" to PUBLIC,
                "GET /swagger-ui.html" to PUBLIC,
            )
    }
}
