package com.depromeet.core.member.web

import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.service.MemberService
import org.springframework.security.oauth2.jwt.Jwt
import org.springframework.stereotype.Component

/** 운영자 API의 공통 확인. 보안 설정이 `/api/v1/admin` 아래 경로를 `ADMIN`만 통과시키고, 여기서 같은 규칙을 한 번 더 본다 */
@Component
class AdminAccess(
    private val authorizationService: AuthorizationService,
    private val memberService: MemberService,
) {
    /** 운영자의 회원 ID를 준다. 탈퇴한 운영자의 토큰은 401이다 (ADR-0005) */
    fun check(
        jwt: Jwt,
        permission: Permission,
    ): Long {
        val adminId = jwt.memberId()
        authorizationService.check(permission, AuthorizationContext(adminId, jwt.memberRoles()))
        memberService.getActive(adminId)
        return adminId
    }
}
