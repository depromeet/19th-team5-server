package com.depromeet.core.notification.web

import com.depromeet.core.member.web.memberId
import com.depromeet.core.member.web.memberRoles
import com.depromeet.core.notification.service.NotificationService
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PathVariable
import org.springframework.web.bind.annotation.PutMapping
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/** 내 알림. 설계: docs/design/notification.md */
@RestController
@RequestMapping("/api/v1/notifications")
class NotificationController(
    private val service: NotificationService,
) : NotificationApi {
    @GetMapping
    override fun list(
        @AuthenticationPrincipal jwt: Jwt,
    ): NotificationListResponse = NotificationListResponse.from(service.list(jwt.memberId(), jwt.memberRoles()))

    @PutMapping("/{notificationId}/read")
    override fun markRead(
        @AuthenticationPrincipal jwt: Jwt,
        @PathVariable notificationId: Long,
    ): ResponseEntity<Void> {
        service.markRead(jwt.memberId(), jwt.memberRoles(), notificationId)
        return ResponseEntity.noContent().build()
    }
}
