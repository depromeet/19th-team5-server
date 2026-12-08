package com.depromeet.core.reservation.domain

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/** 개설 요청 상태. 접수 → 검토 중 → 방 개설 완료 */
enum class RoomRequestStatus { RECEIVED, IN_REVIEW, OPENED }

/**
 * 면접방 개설 요청 (docs/design/reservation.md 「개설 요청」).
 * 입력 규칙은 [RoomRequestPolicy]가 확인한 뒤에 만든다.
 * 검토 중으로 바꾸는 것은 [startReview], 개설 완료는 방을 등록할 때 [open]으로 한다.
 */
@Entity
@Table(name = "room_request")
class RoomRequest(
    memberId: Long,
    title: String,
    startsAt: Instant,
    reason: String,
    now: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false, updatable = false)
    var memberId: Long = memberId
        protected set

    @Column(nullable = false)
    var title: String = title
        protected set

    @Column(nullable = false)
    var startsAt: Instant = startsAt
        protected set

    @Column(nullable = false)
    var reason: String = reason
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false)
    var status: RoomRequestStatus = RoomRequestStatus.RECEIVED
        protected set

    /** 요청으로 만든 방. [RoomRequestStatus.OPENED]일 때만 있다 */
    @Column
    var roomId: Long? = null
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set

    @Column(nullable = false)
    var updatedAt: Instant = now
        protected set

    /** 접수 상태에서만 검토 중으로 바꾼다. 이미 검토 중이거나 개설된 요청은 그대로 둔다 */
    fun startReview(now: Instant) {
        if (status != RoomRequestStatus.RECEIVED) return
        status = RoomRequestStatus.IN_REVIEW
        updatedAt = now
    }

    fun isOpened(): Boolean = status == RoomRequestStatus.OPENED

    fun open(
        roomId: Long,
        now: Instant,
    ) {
        check(!isOpened()) { "이미 개설된 요청이다" }
        this.roomId = roomId
        status = RoomRequestStatus.OPENED
        updatedAt = now
    }
}
