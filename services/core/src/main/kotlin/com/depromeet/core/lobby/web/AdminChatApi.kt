package com.depromeet.core.lobby.web

import com.depromeet.core.global.error.ErrorCode.ADMIN_ACTION_CONFLICT
import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.openapi.ApiErrorCodes
import com.depromeet.core.global.web.Page
import com.depromeet.core.lobby.service.AdminChatMessage
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import jakarta.validation.constraints.NotNull
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt
import java.time.LocalDate

/** [AdminChatController]의 API 문서 */
@Tag(name = "운영자 · 월드 채팅", description = "액세스 토큰의 `roles`에 `ADMIN`이 있어야 한다. 아니면 403 FORBIDDEN")
interface AdminChatApi {
    @Operation(summary = "월드 채팅 검색", description = "최신순 50건씩. 보관 중인 30일 안의 메시지만 나온다. 삭제한 메시지도 본문까지 준다")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN)
    fun search(
        jwt: Jwt,
        request: SearchChatMessagesRequest,
    ): Page<AdminChatMessage>

    @Operation(
        summary = "월드 채팅 삭제",
        description =
            "되돌릴 수 없다. 접속 중인 회원에게는 다음 조회부터 보이지 않는다. 없거나 보관 기간이 지난 메시지는 404, " +
                "이미 삭제했으면 409 `ADMIN_ACTION_CONFLICT` (OPS-06)",
    )
    @ApiResponse(responseCode = "204", description = "삭제 성공")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND, ADMIN_ACTION_CONFLICT)
    fun delete(
        jwt: Jwt,
        messageId: Long,
        request: DeleteChatMessageRequest,
    ): ResponseEntity<Void>
}

data class SearchChatMessagesRequest(
    @field:NotNull
    @field:Schema(description = "한국 날짜. 이 날부터", example = "2026-12-17")
    val from: LocalDate?,
    @field:NotNull
    @field:Schema(description = "한국 날짜. 이 날까지", example = "2026-12-24")
    val to: LocalDate?,
    @field:Schema(description = "작성자 닉네임이나 이메일의 일부. 탈퇴한 작성자는 찾을 수 없다")
    val author: String? = null,
    @field:Schema(description = "본문의 일부")
    val text: String? = null,
    @field:Schema(description = "true면 삭제한 메시지만, false면 삭제하지 않은 메시지만")
    val deleted: Boolean? = null,
    @field:Schema(description = "앞 응답의 `nextPageToken`. 다른 조건은 처음과 같게 보낸다")
    val pageToken: String? = null,
)

data class DeleteChatMessageRequest(
    @field:Schema(description = "작업 사유. 보이는 글자 1~200자. 작성자가 탈퇴했으면 보내지 않아도 되고, 보내도 저장하지 않는다")
    val reason: String? = null,
)
