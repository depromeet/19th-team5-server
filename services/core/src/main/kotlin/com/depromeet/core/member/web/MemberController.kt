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
import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.service.ParticipationService
import com.depromeet.core.reservation.service.ReceivedKeywordService
import com.depromeet.core.reservation.service.ReservationService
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
import java.time.Clock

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
    private val reservationService: ReservationService,
    private val participationService: ParticipationService,
    private val receivedKeywordService: ReceivedKeywordService,
    private val clock: Clock,
) : MemberApi {
    @GetMapping
    override fun me(
        @AuthenticationPrincipal jwt: Jwt,
    ): MemberResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.MEMBER_READ, selfContext(memberId))
        return responseOf(memberService.getActive(memberId))
    }

    @PostMapping("/onboarding")
    override fun onboard(
        @AuthenticationPrincipal jwt: Jwt,
        @Valid @RequestBody request: OnboardingRequest,
    ): MemberResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.PROFILE_COMPLETE, selfContext(memberId))
        return responseOf(memberService.onboard(memberId, request.nickname!!, request.avatarId!!, request.careerLevel))
    }

    /**
     * 아바타와 경력 구분 중 보낸 것만 바꾼다. 닉네임은 바꿀 수 없다 (ADR-0022, ADR-0034).
     * DTO로 받으면 모르는 필드(nickname 등)가 조용히 무시되고 「안 보냄」과 「null」을 구분할 수 없어서, 키를 직접 본다.
     */
    @PatchMapping(consumes = [MERGE_PATCH_JSON, MediaType.APPLICATION_JSON_VALUE])
    override fun changeProfile(
        @AuthenticationPrincipal jwt: Jwt,
        @RequestBody body: Map<String, Any?>,
    ): MemberResponse {
        val memberId = jwt.memberId()
        authorizationService.check(Permission.PROFILE_UPDATE, selfContext(memberId))
        if (body.isEmpty() || !PROFILE_KEYS.containsAll(body.keys)) throw BusinessException(ErrorCode.INVALID_REQUEST)
        val avatarId = if (AVATAR_ID in body) body[AVATAR_ID] as? Int ?: throw BusinessException(ErrorCode.INVALID_REQUEST) else null
        val careerLevel = if (CAREER_LEVEL in body) careerLevelOf(body[CAREER_LEVEL]) else null
        return responseOf(memberService.changeProfile(memberId, avatarId, careerLevel))
    }

    /**
     * 다른 기기의 리프레시 토큰을 모두 폐기하고, 이 기기에는 새 토큰을 준다. 응답 모양은 로그인과 같다.
     * 아바타 변경과 나눈 이유: 현재 비밀번호 확인, 토큰 폐기, 응답 모양이 다르다
     */
    @PatchMapping("/password")
    override fun changePassword(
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
    override fun withdraw(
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
        private const val CAREER_LEVEL = "careerLevel"
        private val PROFILE_KEYS = setOf(AVATAR_ID, CAREER_LEVEL)

        /** 문자열이고 정해진 값 중 하나여야 한다. null, 숫자, 모르는 값은 400 */
        private fun careerLevelOf(value: Any?): CareerLevel =
            CareerLevel.entries.firstOrNull { it.name == value } ?: throw BusinessException(ErrorCode.INVALID_REQUEST)
    }

    private fun responseOf(member: Member) =
        MemberResponse.from(
            member,
            reservationService.ticketBalance(checkNotNull(member.id)),
            participationService.of(checkNotNull(member.id)),
            receivedKeywordService.top(checkNotNull(member.id)),
            clock.instant(),
        )

    private fun selfContext(memberId: Long) =
        AuthorizationContext(
            subjectId = memberId,
            resource = AuthorizationResource.Owned(memberId),
        )
}

/** 액세스 토큰 검증(RFC 9068)이 sub를 필수로 확인한다 */
internal fun Jwt.memberId(): Long = subject!!.toLong()

/** 액세스 토큰의 `roles`. 모르는 값은 건너뛴다. 역할이 필요한 권한 판정에 [AuthorizationContext.memberRoles]로 넘긴다 */
internal fun Jwt.memberRoles(): Set<MemberRole> =
    getClaimAsStringList("roles").orEmpty().mapNotNull { name -> MemberRole.entries.firstOrNull { it.name == name } }.toSet()
