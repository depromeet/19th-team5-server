package com.depromeet.core.notification.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/** 알림 유형 (정책 NTF-02) */
enum class NotificationType {
    RESERVATION_LOCKED,
    WAITING_ROOM_SOON,
    DOCUMENTS_ARRIVED,
    RESULT_ARRIVED,
    ROOM_CANCELED,
}

/** 방 취소 알림에 보여 주는 사유 */
enum class RoomCancelReason {
    OPERATOR,
    UNDERSTAFFED,
}

/** 회원 한 명이 받은 알림 (docs/design/notification.md). 행은 INSERT ... SELECT로 만들어 엔티티는 읽기에만 쓴다 */
@Entity
@Table(name = "notification")
class Notification protected constructor() {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false, updatable = false)
    var memberId: Long = 0
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    lateinit var type: NotificationType
        protected set

    @Column(nullable = false, updatable = false)
    var roomId: Long = 0
        protected set

    @Column(nullable = false, updatable = false)
    var reservationId: Long = 0
        protected set

    @Enumerated(EnumType.STRING)
    @Column(updatable = false)
    var cancelReason: RoomCancelReason? = null
        protected set

    @Column
    var readAt: Instant? = null
        protected set

    @Column(nullable = false, updatable = false)
    lateinit var createdAt: Instant
        protected set
}
