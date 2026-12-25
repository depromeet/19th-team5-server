package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ScheduleType
import com.depromeet.core.reservation.service.InterviewRecord
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant

@Schema(description = "면접 기록 한 줄")
data class InterviewRecordResponse(
    @field:Schema(description = "내 예약 ID. 결과 봉투(`/reservations/{id}/result`)를 열 때 쓴다", example = "501")
    val reservationId: Long,
    val role: ReservationRole,
    @field:Schema(example = "인성면접 A룸")
    val roomTitle: String,
    @field:Schema(description = "자유방은 null", nullable = true)
    val startsAt: Instant?,
    val scheduleType: ScheduleType,
    @field:Schema(description = "운영자가 자유방의 면접을 시작한 시각. 정규방은 null", nullable = true)
    val startedAt: Instant?,
    @field:Schema(description = "면접 중 이 예약이 받았거나 낸 실시간 질문 수", example = "5")
    val questionCount: Int,
    @field:Schema(description = "결과가 열렸는가. 면접자 기록이 false면 키워드는 빈 배열이다. 면접관 기록은 항상 true", example = "true")
    val resultOpen: Boolean,
    @field:Schema(description = "면접자 기록은 내가 받은 키워드, 면접관 기록은 내가 낸 키워드. 많이 나온 순서로 최대 3개, `NONE` 제외")
    val keywords: List<ResultKeywordResponse>,
) {
    companion object {
        fun from(record: InterviewRecord) =
            InterviewRecordResponse(
                reservationId = record.reservationId,
                role = record.role,
                roomTitle = record.roomTitle,
                startsAt = record.startsAt,
                scheduleType = record.scheduleType,
                startedAt = record.startedAt,
                questionCount = record.questionCount,
                resultOpen = record.resultOpen,
                keywords = record.keywords.map { ResultKeywordResponse(it.name, it.label, it.group.name) },
            )
    }
}

@Schema(description = "내 면접 기록 목록. 방 시작 시각 최신순")
data class InterviewRecordListResponse(
    val items: List<InterviewRecordResponse>,
)
