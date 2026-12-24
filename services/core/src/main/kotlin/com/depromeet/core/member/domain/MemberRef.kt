package com.depromeet.core.member.domain

/** 운영자에게 보여 주는 회원. 탈퇴했으면 [Member.WITHDRAWN_NICKNAME], 온보딩 전이면 닉네임이 없다 */
data class MemberRef(
    val memberId: Long,
    val nickname: String?,
) {
    companion object {
        fun of(
            memberId: Long,
            status: MemberStatus,
            nickname: String?,
        ) = MemberRef(memberId, if (status == MemberStatus.WITHDRAWN) Member.WITHDRAWN_NICKNAME else nickname)
    }
}
