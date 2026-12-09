package com.depromeet.core.resume.web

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

private const val INPUT_RULES =
    "- `title` 1~50글자, `content` 1~1,500글자(줄바꿈 허용). 화면에 보이는 글자로 센다. 길이는 개발 임시값이다\n" +
        "- 그림 이모지(😀, ❤️)는 400. 글자 모양 기호(★, ▶)는 된다. 앞뒤 공백은 그대로 저장한다. 공백만 있으면 400\n" +
        "- 한 회원이 여러 개를 등록할 수 있고 개수 제한은 없다"

/** [CoverLetterController]의 API 문서. 명세: 노션 멤버 API 명세, 설계: docs/design/resume.md */
@Tag(name = "자기소개서", description = "내 자기소개서만 다룬다. 탈퇴한 회원의 토큰은 401 INVALID_TOKEN")
interface CoverLetterApi {
    @Operation(summary = "자기소개서 목록", description = "나중에 등록한 것 먼저. 없으면 `items: []`")
    fun list(jwt: Jwt): CoverLetterListResponse

    @Operation(summary = "자기소개서 등록", description = INPUT_RULES)
    @ApiResponse(responseCode = "201", description = "등록 성공. 만든 자기소개서를 돌려준다")
    @ApiErrorCodes(INVALID_REQUEST)
    fun create(
        jwt: Jwt,
        request: CreateCoverLetterRequest,
    ): CoverLetterResponse

    @Operation(
        summary = "자기소개서 수정",
        description = "보낸 필드만 바뀐다. null, 모르는 필드, 빈 본문은 400.\n\n" + INPUT_RULES,
        requestBody =
            RequestBody(
                required = true,
                content = [
                    Content(
                        mediaType = MemberController.MERGE_PATCH_JSON,
                        schema = Schema(implementation = ChangeCoverLetterRequest::class),
                    ),
                    Content(
                        mediaType = MediaType.APPLICATION_JSON_VALUE,
                        schema = Schema(implementation = ChangeCoverLetterRequest::class),
                    ),
                ],
            ),
    )
    @ApiErrorCodes(INVALID_REQUEST, NOT_FOUND)
    fun change(
        jwt: Jwt,
        coverLetterId: Long,
        body: Map<String, Any?>,
    ): CoverLetterResponse

    @Operation(summary = "자기소개서 삭제", description = "되돌릴 수 없다. 남의 것과 없는 것은 같은 404")
    @ApiResponse(responseCode = "204", description = "삭제 성공")
    @ApiErrorCodes(NOT_FOUND)
    fun delete(
        jwt: Jwt,
        coverLetterId: Long,
    ): ResponseEntity<Void>
}
