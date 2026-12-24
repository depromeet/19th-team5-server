package com.depromeet.core.member.web

import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.member.service.AdminMember
import com.depromeet.core.reservation.service.TicketAdjustType
import com.fasterxml.jackson.annotation.JsonUnwrapped
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant
import java.util.UUID

data class SearchMembersRequest(
    @field:Schema(description = "닉네임이나 이메일의 일부. 대소문자를 구분하지 않는다. 없으면 거르지 않는다", example = "kim")
    val query: String? = null,
    @field:Schema(description = "`ACTIVE` 또는 `RESTRICTED`. 없으면 거르지 않는다")
    val status: MemberStatus? = null,
    @field:Schema(description = "앞 응답의 `nextPageToken`. 다른 조건은 처음과 같게 보낸다")
    val pageToken: String? = null,
)

data class AdminMemberDetailResponse(
    @get:JsonUnwrapped
    val member: AdminMember,
    @field:Schema(description = "노쇼 경고 횟수. 제한 기간이 지나면 0", example = "1")
    val warningCount: Int,
    @field:Schema(description = "이용 제한이 풀리는 시각. 제한 중이 아니면 null", nullable = true)
    val restrictedUntil: Instant?,
    @field:Schema(example = "2")
    val ticketBalance: Int,
    @field:Schema(description = "이 회원이 대상인 운영자 작업 수", example = "3")
    val auditLogCount: Int,
)

data class AdjustTicketsRequest(
    @field:NotNull
    @field:Schema(description = "입력 화면을 열 때 만든 UUID. 다시 보낼 때 같은 값을 쓴다")
    val requestId: UUID?,
    @field:NotNull
    val type: TicketAdjustType?,
    @field:NotNull
    @field:Schema(description = "1~10장", example = "1")
    val count: Int?,
    @field:NotNull
    @field:Schema(description = "작업 사유. 보이는 글자 1~200자")
    val reason: String?,
)

data class CancelWarningRequest(
    @field:NotNull
    @field:Schema(description = "입력 화면을 열 때 만든 UUID. 다시 보낼 때 같은 값을 쓴다")
    val requestId: UUID?,
    @field:NotNull
    @field:Schema(description = "작업 사유. 보이는 글자 1~200자")
    val reason: String?,
)
