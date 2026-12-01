package com.depromeet.core.member.web

import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.domain.MemberStatus
import java.time.Instant

/** 본인에게만 주는 응답이다. 다른 참가자에게는 닉네임과 아바타만 보인다 */
data class MemberResponse(
    val email: String?,
    val nickname: String?,
    val avatarId: Int?,
    val careerLevel: CareerLevel?,
    val role: MemberRole,
    val status: MemberStatus,
    val warningCount: Int,
    val createdAt: Instant,
) {
    companion object {
        fun from(member: Member): MemberResponse =
            MemberResponse(
                email = member.email,
                nickname = member.nickname,
                avatarId = member.avatarId?.toInt(),
                careerLevel = member.careerLevel,
                role = member.role,
                status = member.status,
                warningCount = member.warningCount,
                createdAt = member.createdAt,
            )
    }
}
