package com.depromeet.core.lobby.service

import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.reservation.service.ParticipationService
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** 로비 입장 시 realtime에 전달하는 회원 공개 프로필 (MEM-07, MEM-08) */
data class LobbyMemberProfile(
    val memberId: Long,
    val nickname: String,
    val avatarId: Int,
    val careerLevel: CareerLevel?,
    val intervieweeCount: Int,
    val interviewerCount: Int,
)

/** 로비 회원 조회 결과 */
sealed interface LobbyMemberLookup {
    data class Found(
        val profile: LobbyMemberProfile,
    ) : LobbyMemberLookup

    /** 미존재 또는 탈퇴 회원 */
    data object NotFound : LobbyMemberLookup

    /** 온보딩 미완료 회원 (nickname 또는 avatarId가 NULL) */
    data object OnboardingIncomplete : LobbyMemberLookup
}

/**
 * 로비 입장용 회원 공개 프로필을 조회한다 (docs/design/lobby.md, docs/design/core-grpc.md).
 */
@Service
class LobbyMemberService(
    private val memberRepository: MemberRepository,
    private val participationService: ParticipationService,
) {
    @Transactional(readOnly = true)
    fun find(memberId: Long): LobbyMemberLookup {
        val member = memberRepository.findById(memberId).orElse(null)
        if (member == null || member.status == MemberStatus.WITHDRAWN) {
            return LobbyMemberLookup.NotFound
        }
        val nickname = member.nickname
        val avatarId = member.avatarId
        if (nickname.isNullOrBlank() || avatarId == null || avatarId <= 0) {
            return LobbyMemberLookup.OnboardingIncomplete
        }
        val counts = participationService.of(memberId)
        return LobbyMemberLookup.Found(
            LobbyMemberProfile(
                memberId = memberId,
                nickname = nickname,
                avatarId = avatarId.toInt(),
                careerLevel = member.careerLevel,
                intervieweeCount = counts.interviewee,
                interviewerCount = counts.interviewer,
            ),
        )
    }
}
