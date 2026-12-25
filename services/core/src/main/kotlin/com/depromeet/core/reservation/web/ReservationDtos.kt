package com.depromeet.core.reservation.web

import com.depromeet.core.reservation.domain.ReservationCancelReason
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.domain.ScheduleType
import com.depromeet.core.reservation.service.ReservationDetail
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant

/** 값 규칙은 서비스에서 검사한다. 여기서는 빠진 칸만 거른다. 모르는 `role` 값은 JSON 변환에서 400이 된다 */
data class CreateReservationRequest(
    @field:NotNull
    @field:Schema(description = "예약할 방 ID", example = "31")
    val roomId: Long?,
    @field:NotNull
    @field:Schema(description = "`INTERVIEWEE`(면접자) 또는 `INTERVIEWER`(면접관)", example = "INTERVIEWEE")
    val role: ReservationRole?,
)

@Schema(description = "예약한 방. `status`는 읽은 시각으로 계산한 방 상태다")
data class ReservationRoomResponse(
    @field:Schema(example = "31")
    val id: Long,
    @field:Schema(example = "인성면접 A룸")
    val title: String,
    val status: RoomStatus,
    val scheduleType: ScheduleType,
    @field:Schema(description = "자유방은 null", example = "2026-12-03T11:00:00Z", nullable = true)
    val startsAt: Instant?,
    @field:Schema(
        description = "예정 종료 시각. 시작 시각 + 50분(대기실 20분 + 면접 30분). 자유방은 시작하기 전에 null, 시작한 뒤에는 시작한 시각 + 30분",
        example = "2026-12-03T11:50:00Z",
        nullable = true,
    )
    val endsAt: Instant?,
    @field:Schema(description = "면접자 자리. `total`은 정원, `remaining`은 남은 자리. 채워진 수는 `total - remaining`")
    val intervieweeSeats: SeatsResponse,
    @field:Schema(description = "면접관 자리. 형식은 `intervieweeSeats`와 같다")
    val interviewerSeats: SeatsResponse,
)

/** 내 예약 상세(면접 출입증)이자 예약 응답과 목록의 한 항목. 시각은 RFC 3339 UTC */
data class ReservationResponse(
    @field:Schema(example = "501")
    val id: Long,
    val status: ReservationStatus,
    @field:Schema(description = "취소된 예약의 사유. 본인 취소 `MEMBER`, 방 취소 `ROOM_CANCELED`. 취소되지 않았으면 null", nullable = true)
    val cancelReason: ReservationCancelReason?,
    val role: ReservationRole,
    val room: ReservationRoomResponse,
    @field:Schema(description = "대기실이 열리는 시각. 시작 시각과 같다. 자유방은 만든 시각이라 이미 열려 있다", example = "2026-12-03T11:00:00Z")
    val waitingRoomOpensAt: Instant,
    @field:Schema(
        description = "이 시각 전까지 취소할 수 있다. 시작 1시간 전. 그 시각 정각부터는 취소할 수 없다. 자유방은 null이고 방 `status`가 `OPEN`인 동안 취소할 수 있다",
        example = "2026-12-03T10:00:00Z",
        nullable = true,
    )
    val cancelableUntil: Instant?,
    @field:Schema(description = "받을 예정인 면접권. 면접관 1, 면접자와 자유방 0. 평가표 제출 조건을 마쳐야 실제로 지급한다", example = "0")
    val ticketReward: Int,
    @field:Schema(example = "2026-12-01T12:00:00Z")
    val createdAt: Instant,
) {
    companion object {
        fun from(detail: ReservationDetail): ReservationResponse {
            val reservation = detail.reservation
            val room = detail.room
            return ReservationResponse(
                id = checkNotNull(reservation.id),
                status = reservation.status,
                cancelReason = reservation.cancelReason,
                role = reservation.role,
                room =
                    ReservationRoomResponse(
                        id = checkNotNull(room.id),
                        title = room.title,
                        status = detail.roomStatus,
                        scheduleType = room.scheduleType,
                        startsAt = room.startsAt,
                        endsAt = room.scheduledEndsAt,
                        intervieweeSeats = SeatsResponse(room.seatsOf(ReservationRole.INTERVIEWEE), detail.intervieweeSeatsLeft),
                        interviewerSeats = SeatsResponse(room.seatsOf(ReservationRole.INTERVIEWER), detail.interviewerSeatsLeft),
                    ),
                waitingRoomOpensAt = room.waitingRoomOpensAt,
                cancelableUntil = room.startsAt?.minus(RoomStatus.LOCK_BEFORE_START),
                ticketReward = if (reservation.role == ReservationRole.INTERVIEWER && !room.isOnDemand) 1 else 0,
                createdAt = reservation.createdAt,
            )
        }
    }
}

data class ReservationListResponse(
    val items: List<ReservationResponse>,
)
