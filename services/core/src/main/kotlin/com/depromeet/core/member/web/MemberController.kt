package com.depromeet.core.member.web

import com.depromeet.core.auth.AuthService
import com.depromeet.core.auth.web.RefreshTokenCookie
import com.depromeet.core.auth.web.TokenResponse
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.service.MemberService
import jakarta.validation.Valid
import org.springframework.http.HttpHeaders
import org.springframework.http.MediaType
import org.springframework.http.ResponseEntity
import org.springframework.security.core.annotation.AuthenticationPrincipal
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.web.bind.annotation.DeleteMapping
import org.springframework.web.bind.annotation.GetMapping
import org.springframework.web.bind.annotation.PatchMapping
import org.springframework.web.bind.annotation.PostMapping
import org.springframework.web.bind.annotation.RequestBody
import org.springframework.web.bind.annotation.RequestMapping
import org.springframework.web.bind.annotation.RestController

/**
 * 회원 API는 모두 「내 것」만 다룬다. URL에 회원 ID를 받지 않고 액세스 토큰의 `sub`만 쓴다.
 * 설계: docs/design/member.md
 */
@RestController
@RequestMapping("/api/v1/members/me")
class MemberController(
    private val memberService: MemberService,
    private val authService: AuthService,
    private val refreshTokenCookie: RefreshTokenCookie,
    private val authorizationService: AuthorizationService,
) {
    @GetMapping
    fun me(
        @AuthenticationPrincipal jwt: Jwt,
    ): MemberResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.MEMBER_READ, selfContext(memberId))
        return MemberResponse.from(memberService.getActive(memberId))
    }

    @PostMapping("/onboarding")
    fun onboard(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: OnboardingRequest,
    ): MemberResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.PROFILE_COMPLETE, selfContext(memberId))
        return MemberResponse.from(memberService.onboard(memberId, request.nickname!!, request.avatarId!!, request.careerLevel!!))
    }

    /**
     * 아바타만 바꾼다. 닉네임은 바꿀 수 없고(ADR-0022) 경력은 온보딩에서만 받는다.
     * DTO로 받으면 모르는 필드(nickname 등)가 조용히 무시되므로, 키를 직접 보고 avatarId 하나만 허용한다.
     */
    @PatchMapping(consumes = [MERGE_PATCH_JSON, MediaType.APPLICATION_JSON_VALUE])
    fun changeAvatar(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestBody body: Map<String, Any?>,
    ): MemberResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.PROFILE_UPDATE, selfContext(memberId))
        val avatarId = body[AVATAR_ID]
        if (body.keys != setOf(AVATAR_ID) || avatarId !is Int) throw BusinessException(ErrorCode.INVALID_REQUEST)
        return MemberResponse.from(memberService.changeAvatar(memberId, avatarId))
    }

    /**
     * 다른 기기의 리프레시 토큰을 모두 폐기하고, 이 기기에는 새 토큰을 준다. 응답 모양은 로그인과 같다.
     * 아바타 변경과 나눈 이유: 현재 비밀번호 확인, 토큰 폐기, 응답 모양이 다르다
     */
    @PatchMapping("/password")
    fun changePassword(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: ChangePasswordRequest,
    ): ResponseEntity<TokenResponse> {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.PASSWORD_CHANGE, selfContext(memberId))
        val tokens = authService.changePassword(memberId, request.currentPassword!!, request.newPassword!!)
        return ResponseEntity
            .ok()
            .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.create(tokens.refreshToken).toString())
            .body(TokenResponse(accessToken = tokens.accessToken, expiresIn = tokens.expiresInSeconds))
    }

    /** 액세스 토큰으로 본인을 확인하고 탈퇴한다. 요청 본문과 비밀번호 확인은 없다. */
    @DeleteMapping
    fun withdraw(
        @AuthenticationPrincipal jwt: Jwt,
    ): ResponseEntity<Void> {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.MEMBER_WITHDRAW, selfContext(memberId))
        authService.withdraw(memberId)
        return ResponseEntity
            .noContent()
            .header(HttpHeaders.SET_COOKIE, refreshTokenCookie.clear().toString())
            .build()
    }

    companion object {
        /** RFC 7396 */
        const val MERGE_PATCH_JSON = "application/merge-patch+json"
        private const val AVATAR_ID = "avatarId"
    }

    private fun selfContext(memberId: Long) =
        AuthorizationContext(
            subjectId = memberId,
            resource = AuthorizationResource.Owned(memberId),
        )
}

/** 액세스 토큰 검증(RFC 9068)이 sub를 필수로 확인한다 */
internal fun Jwt.memberId(): Long = subject!!.toLong()
