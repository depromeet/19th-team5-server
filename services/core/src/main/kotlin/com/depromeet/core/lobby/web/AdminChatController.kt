package com.depromeet.core.lobby.web

import com.depromeet.core.global.security.Permission
import com.depromeet.core.global.web.Page
import com.depromeet.core.lobby.service.AdminChatMessage
import com.depromeet.core.lobby.service.AdminChatService
import com.depromeet.core.lobby.service.ChatSearch
import com.depromeet.core.member.web.AdminAccess
import jakarta.validation.Valid
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** 운영자의 월드 채팅 검색과 삭제. 설계: docs/design/admin.md */
@RestController
@RequestMapping("/api/v1/admin/chat-messages")
class AdminChatController(
    private val access: AdminAccess,
    private val service: AdminChatService,
) : AdminChatApi {
    @PostMapping("/search")
    override fun search(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: SearchChatMessagesRequest,
    ): Page<AdminChatMessage> {
        access.check(jwt, Permission.ADMIN_CHAT_READ)
        val search = ChatSearch(request.from!!, request.to!!, request.author, request.text, request.deleted)
        return service.search(search, request.pageToken)
    }

    @PostMapping("/{messageId}/delete")
    override fun delete(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable messageId: Long,
        @RequestBody request: DeleteChatMessageRequest,
    ): ResponseEntity<Void> {
        service.delete(access.check(jwt, Permission.CHAT_DELETE), messageId, request.reason)
        return ResponseEntity.noContent().build()
    }
}
