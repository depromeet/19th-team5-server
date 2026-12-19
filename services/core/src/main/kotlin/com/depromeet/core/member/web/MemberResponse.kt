package com.depromeet.core.member.web

import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.reservation.service.ParticipationCounts
import java.time.Instant

/** 본인에게만 주는 응답이다. 다른 참가자에게는 이메일·역할·상태·경고·면접권을 보이지 않는다 (MEM-07) */
data class MemberResponse(
    val email: String?,
    val nickname: String?,
    val avatarId: Int?,
    val careerLevel: CareerLevel?,
    val role: MemberRole,
    val status: MemberStatus,
    val warningCount: Int,
    /** 면접자로 참여한 횟수 (MEM-08) */
    val intervieweeCount: Int,
    /** 면접관으로 참여한 횟수 (MEM-08) */
    val interviewerCount: Int,
    /** 지금 가진 면접권. 예약 행에서 계산한다 (ADR-0037) */
    val ticketBalance: Int,
    val createdAt: Instant,
) {
    companion object {
        fun from(
            member: Member,
            ticketBalance: Int,
            participation: ParticipationCounts,
            now: Instant,
        ): MemberResponse =
            MemberResponse(
                email = member.email,
                nickname = member.nickname,
                avatarId = member.avatarId?.toInt(),
                careerLevel = member.careerLevel,
                role = member.role,
                status = member.statusAt(now),
                warningCount = member.warningCountAt(now),
                intervieweeCount = participation.interviewee,
                interviewerCount = participation.interviewer,
                ticketBalance = ticketBalance,
                createdAt = member.createdAt,
            )
    }
}
