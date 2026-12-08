package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.domain.RoomRequest
import com.depromeet.core.reservation.domain.RoomRequestStatus
import com.depromeet.core.reservation.service.RoomRequestQuota
import com.depromeet.core.reservation.service.SubmittedRoomRequest
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant

/** 값 규칙은 서비스에서 검사한다 (docs/design/reservation.md 「개설 요청」). 여기서는 빠진 칸만 거른다. 모르는 필드(`jobCategory` 등)는 무시한다 */
data class CreateRoomRequestRequest(
    @field:NotNull
    @field:Schema(description = "방 제목. 보이는 글자 1~30자", example = "디자인 직무 면접")
    val title: String?,
    @field:NotNull
    @field:Schema(description = "원하는 시작 시각. 지금보다 뒤 14일 이내의 정각(분·초 0). RFC 3339 UTC", example = "2026-12-05T11:00:00Z")
    val startsAt: Instant?,
    @field:NotNull
    @field:Schema(description = "요청 사유. 보이는 글자 1~100자", example = "디자인 직무 면접 연습이 필요해요")
    val reason: String?,
)

@Schema(description = "이번 주 개설 요청 한도")
data class RoomRequestQuotaResponse(
    @field:Schema(description = "이번 주 접수한 횟수", example = "1")
    val used: Int,
    @field:Schema(description = "주간 한도", example = "2")
    val limit: Int,
    @field:Schema(description = "남은 횟수. `limit - used`", example = "1")
    val remaining: Int,
    @field:Schema(description = "다음 초기화 시각. 다음 월요일 0시(한국 시각)", example = "2026-12-06T15:00:00Z")
    val resetsAt: Instant,
) {
    companion object {
        fun from(quota: RoomRequestQuota) = RoomRequestQuotaResponse(quota.used, quota.limit, quota.remaining, quota.resetsAt)
    }
}

data class CreateRoomRequestResponse(
    @field:Schema(example = "12")
    val id: Long,
    @field:Schema(description = "접수 직후는 항상 RECEIVED")
    val status: RoomRequestStatus,
    @field:Schema(description = "이 요청을 접수한 뒤의 한도")
    val quota: RoomRequestQuotaResponse,
) {
    companion object {
        fun from(submitted: SubmittedRoomRequest) =
            CreateRoomRequestResponse(
                id = checkNotNull(submitted.request.id),
                status = submitted.request.status,
                quota = RoomRequestQuotaResponse.from(submitted.quota),
            )
    }
}

@Schema(description = "운영자 목록의 한 항목. 시각은 RFC 3339 UTC")
data class AdminRoomRequestResponse(
    @field:Schema(example = "12")
    val id: Long,
    @field:Schema(example = "디자인 직무 면접")
    val title: String,
    @field:Schema(example = "2026-12-05T11:00:00Z")
    val startsAt: Instant,
    @field:Schema(example = "디자인 직무 면접 연습이 필요해요")
    val reason: String,
    val status: RoomRequestStatus,
    @field:Schema(example = "2026-12-01T12:00:00Z")
    val createdAt: Instant,
) {
    companion object {
        fun from(request: RoomRequest) =
            AdminRoomRequestResponse(
                id = checkNotNull(request.id),
                title = request.title,
                startsAt = request.startsAt,
                reason = request.reason,
                status = request.status,
                createdAt = request.createdAt,
            )
    }
}

data class AdminRoomRequestListResponse(
    val items: List<AdminRoomRequestResponse>,
)

data class ReviewRoomRequestRequest(
    @field:NotNull
    @field:Schema(description = "`IN_REVIEW`만 받는다. 개설 완료는 방을 등록할 때 정해진다", example = "IN_REVIEW")
    val status: RoomRequestStatus?,
)

data class ReviewRoomRequestResponse(
    @field:Schema(example = "12")
    val id: Long,
    val status: RoomRequestStatus,
) {
    companion object {
        fun from(request: RoomRequest) = ReviewRoomRequestResponse(checkNotNull(request.id), request.status)
    }
}
