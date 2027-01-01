package com.depromeet.core.member.web

import com.depromeet.core.auth.web.CLEAR_REFRESH_COOKIE
import com.depromeet.core.auth.web.SET_REFRESH_COOKIE
import com.depromeet.core.auth.web.TokenResponse
import com.depromeet.core.global.error.ErrorCode.ALREADY_ONBOARDED
import com.depromeet.core.global.error.ErrorCode.DUPLICATE_NICKNAME
import com.depromeet.core.global.error.ErrorCode.INTERNAL_ERROR
import com.depromeet.core.global.error.ErrorCode.INVALID_PASSWORD_FORMAT
import com.depromeet.core.global.error.ErrorCode.INVALID_REQUEST
import com.depromeet.core.global.error.ErrorCode.NOT_ONBOARDED
import com.depromeet.core.global.error.ErrorCode.PASSWORD_MISMATCH
import com.depromeet.core.global.openapi.ApiErrorCodes
import com.depromeet.core.member.domain.CareerLevel
import io.swagger.v3.oas.annotations.Operation
import io.swagger.v3.oas.annotations.headers.Header
import io.swagger.v3.oas.annotations.media.Content
import io.swagger.v3.oas.annotations.media.Schema
import io.swagger.v3.oas.annotations.parameters.RequestBody
import io.swagger.v3.oas.annotations.responses.ApiResponse
import io.swagger.v3.oas.annotations.tags.Tag
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.oauth2.jwt.Jwt

/** [MemberController]의 API 문서. 명세: 노션 멤버 API 명세, 설계: docs/design/member.md */
@Tag(name = "회원", description = "모두 「내 것」만 다룬다. URL에 회원 ID를 받지 않고 액세스 토큰의 주인만 본다. 탈퇴한 회원의 토큰은 401 INVALID_TOKEN")
interface MemberApi {
    @Operation(
        summary = "내 정보",
        description =
            "`nickname`이 null이면 온보딩 전이다.\n\n" +
                "`topKeywords`는 면접자로 가장 많이 받은 키워드다. 받은 횟수(`count`)가 많은 순서로 최대 5개, 받은 게 없으면 빈 배열이다. " +
                "횟수가 같으면 좋았던 점(`GOOD`)이 먼저다. 취소된 예약과 `NONE`(아쉬운 점 없음)은 세지 않는다. " +
                "면접관으로 받는 키워드는 없다(평가표는 면접관이 면접자에게만 낸다)",
    )
    fun me(jwt: Jwt): MemberResponse

    @Operation(
        summary = "온보딩",
        description =
            "가입 뒤 한 번만 부른다. 닉네임은 나중에 바꿀 수 없다.\n\n" +
                "- `nickname`: 1~6글자(화면에 보이는 글자 기준). 한글 완성형·자모, 영문·숫자·특수문자, 이모지. " +
                "공백은 글자 사이 1칸만. 다른 회원과 겹칠 수 없음\n" +
                "- `avatarId`: 1 또는 2",
    )
    @ApiErrorCodes(INVALID_REQUEST, ALREADY_ONBOARDED, DUPLICATE_NICKNAME)
    fun onboard(
        jwt: Jwt,
        request: OnboardingRequest,
    ): MemberResponse

    @Operation(
        summary = "프로필 변경 (아바타·경력)",
        description = "보낸 필드만 바뀐다. 값을 null로 보내거나 nickname·모르는 필드를 보내면 400이다",
        requestBody =
            RequestBody(
                required = true,
                content = [
                    Content(mediaType = MemberController.MERGE_PATCH_JSON, schema = Schema(implementation = ChangeProfileRequest::class)),
                    Content(mediaType = MediaType.APPLICATION_JSON_VALUE, schema = Schema(implementation = ChangeProfileRequest::class)),
                ],
            ),
    )
    @ApiErrorCodes(INVALID_REQUEST, NOT_ONBOARDED)
    fun changeProfile(
        jwt: Jwt,
        body: Map<String, Any?>,
    ): MemberResponse

    @Operation(
        summary = "비밀번호 변경",
        description = "다른 기기의 리프레시 토큰은 모두 폐기된다. 이 기기는 응답의 새 토큰으로 로그인을 이어 간다",
    )
    @ApiResponse(responseCode = "200", description = "변경 성공", headers = [Header(name = "Set-Cookie", description = SET_REFRESH_COOKIE)])
    @ApiErrorCodes(INVALID_REQUEST, PASSWORD_MISMATCH, INVALID_PASSWORD_FORMAT)
    fun changePassword(
        jwt: Jwt,
        request: ChangePasswordRequest,
    ): ResponseEntity<TokenResponse>

    @Operation(
        summary = "회원 탈퇴",
        description = "비밀번호 확인 없이 탈퇴한다. 같은 이메일로 다시 가입할 수 있다. 500은 다른 기기의 재발급과 겹친 드문 경우로, 다시 시도하면 된다",
    )
    @ApiResponse(responseCode = "204", description = "탈퇴 성공", headers = [Header(name = "Set-Cookie", description = CLEAR_REFRESH_COOKIE)])
    @ApiErrorCodes(INTERNAL_ERROR)
    fun withdraw(jwt: Jwt): ResponseEntity<Void>
}

/**
 * 문서 전용. 컨트롤러는 「안 보냄」과 「null」을 구분하려고 본문을 Map으로 받는다 (MemberController.changeProfile).
 */
@Schema(description = "avatarId와 careerLevel 중 하나 이상을 보낸다")
internal data class ChangeProfileRequest(
    @field:Schema(description = "아바타 ID. 1 또는 2", example = "2")
    val avatarId: Int?,
    @field:Schema(description = "경력 구분", example = "OVER_3Y")
    val careerLevel: CareerLevel?,
)
