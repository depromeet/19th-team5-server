package com.depromeet.core.member.web

import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.reservation.service.ParticipationCounts
import com.depromeet.core.reservation.service.ReceivedKeyword
import io.swagger.v3.oas.annotations.media.Schema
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
    @field:Schema(description = "면접자로 가장 많이 받은 키워드. 받은 횟수가 많은 순서로 최대 5개, 받은 게 없으면 빈 배열")
    val topKeywords: List<TopKeywordResponse>,
    val createdAt: Instant,
) {
    companion object {
        fun from(
            member: Member,
            ticketBalance: Int,
            participation: ParticipationCounts,
            topKeywords: List<ReceivedKeyword>,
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
                topKeywords = topKeywords.map { TopKeywordResponse.from(it) },
                createdAt = member.createdAt,
            )
    }
}

@Schema(description = "면접자로 받은 키워드 하나와 받은 횟수")
data class TopKeywordResponse(
    @field:Schema(example = "SPECIFIC_EXAMPLE")
    val code: String,
    @field:Schema(description = "화면에 보여 줄 이름(개발 임시값)", example = "구체적인 사례")
    val label: String,
    @field:Schema(description = "GOOD(좋았던 점) 또는 IMPROVEMENT(개선점). 결과 봉투의 키워드와 같은 값", example = "GOOD")
    val type: String,
    @field:Schema(description = "이 키워드를 받은 횟수(평가표 수)", example = "5")
    val count: Int,
) {
    companion object {
        fun from(received: ReceivedKeyword) =
            TopKeywordResponse(received.keyword.name, received.keyword.label, received.keyword.group.name, received.count)
    }
}
