package com.depromeet.core.notification.web

import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.notification.service.NotificationService
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter

/** 내 알림. 설계: docs/design/notification.md */
@RestController
@RequestMapping("/api/v1/notifications")
class NotificationController(
    private val service: NotificationService,
    private val streams: NotificationStreams,
) : NotificationApi {
    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
    ): NotificationListResponse = NotificationListResponse.from(service.list(jwt.memberId(), jwt.memberRoles()))

    @GetMapping("/stream", produces = [MediaType.TEXT_EVENT_STREAM_VALUE])
    override fun stream(
        @AuthenticationPrincipal jwt: Jwt,
    ): SseEmitter {
        service.checkReadable(jwt.memberId(), jwt.memberRoles())
        return streams.open(jwt.memberId(), checkNotNull(jwt.expiresAt))
    }

    @PutMapping("/{notificationId}/read")
    override fun markRead(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable notificationId: Long,
    ): ResponseEntity<Void> {
        service.markRead(jwt.memberId(), jwt.memberRoles(), notificationId)
        return ResponseEntity.noContent().build()
    }
}
