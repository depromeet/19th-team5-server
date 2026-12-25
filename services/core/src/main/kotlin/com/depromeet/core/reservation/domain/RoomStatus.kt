package com.depromeet.core.reservation.domain

import java.time.Duration
import java.time.Instant

/**
 * 방 상태 (docs/design/reservation.md 「방 상태 계산」, 정책 RSV-05). 저장하지 않고 요청 시각으로 계산한다.
 * 기준 시각 `startsAt`은 예약 시각이자 대기실 오픈 시각이다. 면접 시작은 그 20분 뒤다.
 */
enum class RoomStatus {
    OPEN,
    LOCKED,
    WAITING,
    IN_PROGRESS,
    FINISHED,
    CANCELED,
    ;

    companion object {
        /** 이 시각부터 예약·취소가 잠긴다 */
        val LOCK_BEFORE_START: Duration = Duration.ofHours(1)

        /** 대기실 준비 시간. 예약 시각(대기실 오픈)부터 면접 시작까지 */
        val PREPARATION_LENGTH: Duration = Duration.ofMinutes(20)

        /** 면접 길이. 면접 시작부터 자동 종료까지. 조기 종료(INT-08)는 이 시각을 앞당길 뿐 뒤로 미루지 않는다 */
        val INTERVIEW_LENGTH: Duration = Duration.ofMinutes(30)

        /** 방이 쓰는 구간 길이. 예약 시각부터 면접 종료까지다. 겹침 예약 판정에 쓴다 (RSV-09) */
        val SLOT_LENGTH: Duration = PREPARATION_LENGTH + INTERVIEW_LENGTH

        /** 경계 시각은 뒤 상태에 넣는다. 취소를 가장 먼저 본다 */
        fun of(
            startsAt: Instant,
            canceledAt: Instant?,
            now: Instant,
        ): RoomStatus =
            when {
                canceledAt != null -> CANCELED
                now < startsAt - LOCK_BEFORE_START -> OPEN
                now < startsAt -> LOCKED
                now < startsAt + PREPARATION_LENGTH -> WAITING
                now < startsAt + SLOT_LENGTH -> IN_PROGRESS
                else -> FINISHED
            }

        /** 시연용 자유방. 운영자가 시작하기 전에는 [endsAt]이 null이다. 조기 종료하면 바로 끝난 방이다 */
        fun ofOnDemand(
            endsAt: Instant?,
            finishedAt: Instant?,
            canceledAt: Instant?,
            now: Instant,
        ): RoomStatus =
            when {
                canceledAt != null -> CANCELED
                endsAt == null -> OPEN
                finishedAt != null || now >= endsAt -> FINISHED
                else -> IN_PROGRESS
            }
    }
}
