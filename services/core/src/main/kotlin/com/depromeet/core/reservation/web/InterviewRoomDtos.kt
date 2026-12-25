package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.domain.RoomType
import com.depromeet.core.reservation.domain.ScheduleType
import com.depromeet.core.reservation.service.RoomView
import com.fasterxml.jackson.annotation.JsonProperty
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant

/** 값 규칙은 서비스에서 검사한다 (docs/design/reservation.md 「입력 규칙」). 여기서는 빠진 칸만 거른다 */
data class CreateInterviewRoomRequest(
    @field:NotNull
    @field:Schema(description = "방 제목. 보이는 글자 1~30자", example = "인성면접 A룸")
    val title: String?,
    @field:NotNull
    @field:Schema(description = "면접 종류", example = "PERSONALITY")
    val roomType: RoomType?,
    @field:Schema(description = "`ON_DEMAND`(자유방)면 `startsAt`, `opensAt`, `roomRequestId`를 보낼 수 없고 만들자마자 공개된다")
    val scheduleType: ScheduleType = ScheduleType.REGULAR,
    @field:Schema(description = "정규방의 시작 시각. 필수이고 지금보다 뒤. RFC 3339 UTC", example = "2026-12-03T11:00:00Z", nullable = true)
    val startsAt: Instant?,
    @field:NotNull
    @field:Schema(description = "면접자 자리. 1~2", example = "2")
    val intervieweeSeats: Int?,
    @field:NotNull
    @field:Schema(description = "면접관 자리. 1~2", example = "2")
    val interviewerSeats: Int?,
    @field:Schema(
        description = "목록 공개 시각. `startsAt`보다 앞. 지난 시각이면 바로 공개된다. 없으면 시작 날 한국 시각 00:00(RSV-04)",
        example = "2026-12-02T23:00:00Z",
        nullable = true,
    )
    val opensAt: Instant?,
    @field:Schema(
        description = "개설 요청으로 만드는 방이면 요청 ID. 없는 요청이면 404, 이미 방이 열린 요청이면 409. 성공하면 요청이 `OPENED`가 된다",
        example = "12",
        nullable = true,
    )
    val roomRequestId: Long? = null,
)

@Schema(description = "역할 하나의 자리")
data class SeatsResponse(
    @field:Schema(description = "정원", example = "2")
    val total: Int,
    @field:Schema(description = "남은 자리. 정원에서 취소되지 않은 예약을 뺀 값이고 0보다 작지 않다", example = "1")
    val remaining: Int,
)

@Schema(description = "역할별 자리. 키는 `INTERVIEWEE`, `INTERVIEWER`")
data class RoomSeatsResponse(
    @get:JsonProperty("INTERVIEWEE")
    @field:Schema(name = "INTERVIEWEE")
    val interviewee: SeatsResponse,
    @get:JsonProperty("INTERVIEWER")
    @field:Schema(name = "INTERVIEWER")
    val interviewer: SeatsResponse,
)

/** 목록의 한 항목이자 상세·등록 응답. 시각은 RFC 3339 UTC */
data class InterviewRoomResponse(
    @field:Schema(example = "31")
    val id: Long,
    @field:Schema(example = "인성면접 A룸")
    val title: String,
    val roomType: RoomType,
    @field:Schema(description = "`ON_DEMAND`는 운영자가 직접 시작하는 시연용 자유방이다")
    val scheduleType: ScheduleType,
    @field:Schema(description = "자유방은 null", example = "2026-12-03T11:00:00Z", nullable = true)
    val startsAt: Instant?,
    @field:Schema(
        description = "예정 종료 시각. 시작 시각 + 50분(대기실 20분 + 면접 30분). 자유방은 시작하기 전에 null, 시작한 뒤에는 시작한 시각 + 30분",
        example = "2026-12-03T11:50:00Z",
        nullable = true,
    )
    val endsAt: Instant?,
    @field:Schema(
        description =
            "요청 시각으로 계산한 상태. OPEN(시작 1시간 전까지) → LOCKED(시작까지) → WAITING(대기실 20분) → " +
                "IN_PROGRESS(면접 30분) → FINISHED. 운영자가 취소하면 CANCELED. 자유방은 운영자가 시작할 때까지 OPEN이고 LOCKED와 WAITING이 없다",
    )
    val status: RoomStatus,
    val seats: RoomSeatsResponse,
    @field:Schema(description = "이 방에 있는 내 예약(취소되지 않은 것)의 ID. 없으면 null", nullable = true)
    val myReservationId: Long?,
) {
    companion object {
        fun from(view: RoomView): InterviewRoomResponse {
            val room = view.room
            return InterviewRoomResponse(
                id = checkNotNull(room.id),
                title = room.title,
                roomType = room.roomType,
                scheduleType = room.scheduleType,
                startsAt = room.startsAt,
                endsAt = room.scheduledEndsAt,
                status = view.status,
                seats =
                    RoomSeatsResponse(
                        interviewee = SeatsResponse(room.seatsOf(ReservationRole.INTERVIEWEE), view.intervieweeSeatsLeft),
                        interviewer = SeatsResponse(room.seatsOf(ReservationRole.INTERVIEWER), view.interviewerSeatsLeft),
                    ),
                myReservationId = view.myReservationId,
            )
        }
    }
}

data class InterviewRoomListResponse(
    val items: List<InterviewRoomResponse>,
)
