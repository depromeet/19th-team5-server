package com.depromeet.core.member.web

import com.depromeet.core.member.domain.CareerLevel
import jakarta.validation.constraints.NotBlank
import jakarta.validation.constraints.NotNull

/** 새 비밀번호 규칙은 400 INVALID_PASSWORD_FORMAT으로 따로 알려 주려고 서비스에서 검사한다 */
data class ChangePasswordRequest(
    @field:NotBlank
    val currentPassword: String?,
    @field:NotNull
    val newPassword: String?,
)

/** 닉네임·아바타 규칙은 서비스에서 검사한다. 경력 구분만 비워도 된다 */
data class OnboardingRequest(
    @field:NotNull
    val nickname: String?,
    @field:NotNull
    val avatarId: Int?,
    /** 선택 입력이다. 없으면 경력 구분 없이 온보딩을 마치고, 나중에 프로필 변경으로 정한다 (정책 MEM-01) */
    val careerLevel: CareerLevel? = null,
)
