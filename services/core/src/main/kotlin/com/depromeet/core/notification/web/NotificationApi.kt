package com.depromeet.core.notification.web

import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.openapi.ApiErrorCodes
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt

/** [NotificationController]의 API 문서. 설계: docs/design/notification.md */
@Tag(name = "알림", description = "내 인앱 알림을 보고 읽음 처리한다")
interface NotificationApi {
    @Operation(summary = "내 알림 목록", description = "만든 지 30일 이내의 알림을 최신순으로 모두 준다. `unreadCount`는 그중 안 읽은 수다")
    @ApiResponse(responseCode = "200", description = "알림 목록")
    fun list(jwt: Jwt): NotificationListResponse

    @Operation(summary = "알림 읽음 처리", description = "이미 읽은 알림도 204다. 남의 알림, 없는 알림, 30일이 지난 알림은 404다")
    @ApiResponse(responseCode = "204", description = "읽음")
    @ApiErrorCodes(NOT_FOUND)
    fun markRead(
        jwt: Jwt,
        notificationId: Long,
    ): ResponseEntity<Void>
}
