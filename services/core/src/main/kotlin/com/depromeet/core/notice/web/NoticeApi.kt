package com.depromeet.core.notice.web

import com.depromeet.core.audit.ReasonRequest
import com.depromeet.core.global.error.ErrorCode.FORBIDDEN
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.NOT_FOUND
import com.depromeet.core.global.openapi.ApiErrorCodes
import com.depromeet.core.member.web.MemberController
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.parameters.RequestBody
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt

/** [NoticeController]의 API 문서. 설계: docs/design/lobby.md 「공지」 */
@Tag(name = "공지", description = "로비 공지 배너와 공지 목록")
interface NoticeApi {
    @Operation(
        summary = "로비 공지 배너",
        description =
            "고정된 공지 중 최신 1건, 고정된 공지가 없으면 전체 중 최신 1건을 준다. 공지가 하나도 없으면 `notice`가 null (LOB-09). " +
                "액세스 토큰 없이 부른다(비회원 열람 가능)",
    )
    fun banner(): NoticeBannerResponse

    @Operation(
        summary = "공지 목록",
        description = "최신순(작성일 내림차순, 같으면 id 내림차순). 고정 여부는 순서에 영향을 주지 않는다. 없으면 `items: []` (LOB-09)",
    )
    fun list(jwt: Jwt): NoticeListResponse
}

/** [AdminNoticeController]의 API 문서 */
@Tag(name = "운영자 공지", description = "공지 등록·수정·삭제·고정. ADMIN만")
interface AdminNoticeApi {
    @Operation(
        summary = "공지 등록",
        description = "제목 보이는 글자 1~50자(한 줄), 본문 1~2,000자(줄바꿈 허용). 공백만 있으면 400. `pinned`를 생략하면 고정하지 않는다",
    )
    @ApiResponse(responseCode = "201", description = "등록 성공. 만든 공지를 돌려준다")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN)
    fun create(
        jwt: Jwt,
        request: CreateNoticeRequest,
    ): NoticeResponse

    @Operation(
        summary = "공지 수정·고정·고정 해제",
        description =
            "보낸 필드만 바뀐다(`title`, `content`, `pinned`). 고정·해제는 `pinned`로 한다. " +
                "null, 모르는 필드, 타입이 틀린 값, 바꿀 값이 하나도 없는 요청은 400. 작성일은 바뀌지 않는다",
        requestBody =
            RequestBody(
                required = true,
                content = [
                    Content(
                        mediaType = MemberController.MERGE_PATCH_JSON,
                        schema = Schema(implementation = ChangeNoticeRequest::class),
                    ),
                    Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ChangeNoticeRequest::class)),
                ],
            ),
    )
    @ApiErrorCodes(
        INVALID_REQUEST,
        FORBIDDEN,
        NOT_FOUND,
    )
    fun change(
        jwt: Jwt,
        noticeId: Long,
        body: Map<String, Any?>,
    ): NoticeResponse

    @Operation(summary = "공지 삭제", description = "되돌릴 수 없다. 없는 공지는 404")
    @ApiResponse(responseCode = "204", description = "삭제 성공")
    @ApiErrorCodes(INVALID_REQUEST, FORBIDDEN, NOT_FOUND)
    fun delete(
        jwt: Jwt,
        noticeId: Long,
        request: ReasonRequest,
    ): ResponseEntity<Void>
}
