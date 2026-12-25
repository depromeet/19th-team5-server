package com.depromeet.core.notification.web

import com.depromeet.core.notification.domain.NotificationType
import com.depromeet.core.notification.repository.NotificationWithRoom
import com.depromeet.core.notification.service.NotificationList
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.RoomCancelReason
import com.depromeet.core.reservation.domain.ScheduleType
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant

@Schema(description = "알림 한 건. 시각은 RFC 3339 UTC. 화면 문구와 이동할 화면은 `type`으로 정한다")
data class NotificationResponse(
    @field:Schema(example = "31")
    val notificationId: Long,
    val type: NotificationType,
    @field:Schema(example = "12")
    val roomId: Long,
    @field:Schema(description = "받는 사람의 예약", example = "88")
    val reservationId: Long,
    @field:Schema(example = "저녁 인성 면접")
    val roomTitle: String,
    val scheduleType: ScheduleType,
    @field:Schema(description = "방 시작 시각. 자유방은 null", example = "2026-12-24T11:00:00Z", nullable = true)
    val startsAt: Instant?,
    @field:Schema(description = "방 취소 알림에만 있다", nullable = true)
    val cancelReason: RoomCancelReason?,
    @field:Schema(description = "면접자의 방 취소 알림에만 있다. 면접권을 돌려받았는지. 면접권을 쓰지 않는 자유방은 null", nullable = true)
    val ticketRefunded: Boolean?,
    val read: Boolean,
    val createdAt: Instant,
) {
    companion object {
        fun from(item: NotificationWithRoom): NotificationResponse {
            val notification = item.notification
            return NotificationResponse(
                notificationId = checkNotNull(notification.id),
                type = notification.type,
                roomId = notification.roomId,
                reservationId = notification.reservationId,
                roomTitle = item.room.title,
                scheduleType = item.room.scheduleType,
                startsAt = item.room.startsAt,
                cancelReason = item.room.cancelReason.takeIf { notification.type == NotificationType.ROOM_CANCELED },
                ticketRefunded = ticketRefunded(item),
                read = notification.readAt != null,
                createdAt = notification.createdAt,
            )
        }

        /** 저장하지 않고 지금 예약 상태로 정한다. 취소 뒤에 이탈 보고가 오면 환불이 되돌려진다 (INT-11) */
        private fun ticketRefunded(item: NotificationWithRoom): Boolean? =
            item.reservation
                .takeIf {
                    item.notification.type == NotificationType.ROOM_CANCELED && it.role == ReservationRole.INTERVIEWEE &&
                        !item.room.isOnDemand
                }?.let { it.status == ReservationStatus.CANCELED }
    }
}

@Schema(description = "만든 지 30일 이내의 알림. 최신순, 없으면 빈 배열")
data class NotificationListResponse(
    val unreadCount: Int,
    val items: List<NotificationResponse>,
) {
    companion object {
        fun from(list: NotificationList) = NotificationListResponse(list.unreadCount, list.items.map(NotificationResponse::from))
    }
}
