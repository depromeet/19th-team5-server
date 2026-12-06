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
    "- `title` 1~50글자, `role` 1~30글자, `description` 1~700글자(줄바꿈 허용). 화면에 보이는 글자로 센다\n" +
        "- 그림 이모지(😀, ❤️)는 400. 글자 모양 기호(★, ▶)는 된다. 앞뒤 공백은 그대로 저장한다\n" +
        "- `startMonth` `YYYY-MM`, 이번 달(한국 시간) 이하. `endMonth`는 null(재직 중) 또는 `startMonth` 이상 이번 달 이하"

/** [ExperienceController]의 API 문서. 명세: 노션 멤버 API 명세, 설계: docs/design/resume.md */
@Tag(name = "경험·경력", description = "내 경험·경력만 다룬다. 탈퇴한 회원의 토큰은 401 INVALID_TOKEN")
interface ExperienceApi {
    @Operation(summary = "경험·경력 목록", description = "시작 월이 최근인 것 먼저, 같으면 나중에 등록한 것 먼저. 없으면 `items: []`")
    fun list(jwt: Jwt): ExperienceListResponse

    @Operation(summary = "경험·경력 등록", description = INPUT_RULES)
    @ApiResponse(responseCode = "201", description = "등록 성공. 만든 경험을 돌려준다")
    @ApiErrorCodes(INVALID_REQUEST)
    fun create(
        jwt: Jwt,
        request: CreateExperienceRequest,
    ): ExperienceResponse

    @Operation(
        summary = "경험·경력 수정",
        description =
            "보낸 필드만 바뀐다. `\"endMonth\": null`은 재직 중으로 바꾼다. 다른 필드의 null, 모르는 필드, 빈 본문은 400. " +
                "기간 규칙은 바뀐 뒤의 값으로 다시 본다.\n\n" + INPUT_RULES,
        requestBody =
            RequestBody(
                required = true,
                content = [
                    Content(
                        mediaType = MemberController.MERGE_PATCH_JSON,
                        schema = Schema(implementation = ChangeExperienceRequest::class),
                    ),
                    Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ChangeExperienceRequest::class)),
                ],
            ),
    )
    @ApiErrorCodes(INVALID_REQUEST, NOT_FOUND)
    fun change(
        jwt: Jwt,
        experienceId: Long,
        body: Map<String, Any?>,
    ): ExperienceResponse

    @Operation(summary = "경험·경력 삭제", description = "되돌릴 수 없다. 남의 것과 없는 것은 같은 404")
    @ApiResponse(responseCode = "204", description = "삭제 성공")
    @ApiErrorCodes(NOT_FOUND)
    fun delete(
        jwt: Jwt,
        experienceId: Long,
    ): ResponseEntity<Void>
}
