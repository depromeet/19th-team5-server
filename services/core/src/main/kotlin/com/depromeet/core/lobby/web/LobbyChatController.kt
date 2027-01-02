package com.depromeet.core.lobby.web

import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.lobby.service.LobbyChatService
import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** 3D 로비 월드 채팅 이력 조회. 설계: docs/design/lobby.md */
@RestController
@RequestMapping("/api/v1/lobby/chat-messages")
class LobbyChatController(
    private val authorizationService: AuthorizationService,
    private val lobbyChatService: LobbyChatService,
) : LobbyChatApi {
    @GetMapping
    override fun recentMessages(
        @AuthenticationPrincipal jwt: Jwt,
    ): LobbyChatMessagesResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.LOBBY_CHAT_READ, AuthorizationContext(memberId, jwt.memberRoles()))
        return LobbyChatMessagesResponse(
            items = lobbyChatService.recentMessages(memberId).map { LobbyChatMessageResponse.from(it, memberId) },
        )
    }
}
