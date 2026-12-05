package com.depromeet.core.auth.web

import com.depromeet.core.auth.jwt.JwtProperties
import com.depromeet.core.auth.jwt.WsTicketIssuer
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** 명세: 노션 인증/인가 API 명세 "WebSocket 티켓" */
@RestController
@RequestMapping("/api/v1/auth")
class WsTicketController(
    private val issuer: WsTicketIssuer,
    private val properties: JwtProperties,
    private val authorizationService: AuthorizationService,
) : WsTicketApi {
    /** 요청 본문 없음. 액세스 토큰 검증(401 TOKEN_EXPIRED, INVALID_TOKEN)은 SecurityConfig가 한다 */
    @PostMapping("/ws-ticket")
    override fun issue(
        @AuthenticationPrincipal jwt: Jwt,
    ): WsTicketResponse {
        val subject = jwt.subject!!
        val subjectId = subject.toLong()
        authorizationService.check(Permission.SESSION_WS_TICKET, AuthorizationContext(subjectId = subjectId))
        return WsTicketResponse(
            // sub는 RFC 9068 검증에서 필수라 여기까지 오면 항상 있다
            ticket = issuer.issue(subject).value,
            expiresIn = properties.wsTicketTtl.toSeconds(),
        )
    }
}

data class WsTicketResponse(
    val ticket: String,
    val expiresIn: Long,
)
