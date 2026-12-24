package com.depromeet.core.audit

import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.openapi.ApiErrorCodes
import com.depromeet.core.global.web.Page
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.Parameter
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.security.oauth2.jwt.Jwt
import java.time.LocalDate

/** [AdminAuditLogController]의 API 문서 */
@Tag(name = "운영자 · 감사 로그", description = "액세스 토큰의 `roles`에 `ADMIN`이 있어야 한다. 아니면 403 FORBIDDEN")
interface AdminAuditLogApi {
    @Operation(
        summary = "감사 로그 조회",
        description = "최신순 50건씩. 조건은 모두 선택이고, `from`과 `to`는 한국 날짜로 두 날짜를 모두 포함한다. 대상 회원이 탈퇴하면 `reason`이 null이 된다",
    )
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN)
    fun search(
        jwt: Jwt,
        from: LocalDate?,
        to: LocalDate?,
        @Parameter(description = "운영자의 회원 ID") adminId: Long?,
        action: AuditAction?,
        @Parameter(description = "대상 회원 ID. 채팅 삭제는 작성자") memberId: Long?,
        @Parameter(description = "앞 응답의 `nextPageToken`. 다른 조건은 처음과 같게 보낸다") pageToken: String?,
    ): Page<AuditLog>
}
