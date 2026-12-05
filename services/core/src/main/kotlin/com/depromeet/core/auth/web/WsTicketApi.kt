package com.depromeet.core.auth.web

import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.oauth2.jwt.Jwt

/** [WsTicketController]의 API 문서. 명세: 노션 인증/인가 API 명세 "WebSocket 티켓" */
@Tag(name = "인증")
interface WsTicketApi {
    @Operation(
        summary = "WebSocket 티켓 발급",
        description =
            "요청 본문 없음. 받자마자 `wss://{realtime}/ws?ticket={ticket}`에 넣어 연결한다. " +
                "저장하거나 다시 쓰지 않고, 재연결할 때마다 새로 받는다",
    )
    fun issue(jwt: Jwt): WsTicketResponse
}
