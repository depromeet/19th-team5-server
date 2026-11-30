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

data class WithdrawRequest(
    @field:NotBlank
    val password: String?,
)

/** 닉네임·아바타 규칙은 서비스에서 검사한다 */
data class OnboardingRequest(
    @field:NotNull
    val nickname: String?,
    @field:NotNull
    val avatarId: Int?,
    @field:NotNull
    val careerLevel: CareerLevel?,
)
