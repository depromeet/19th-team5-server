package com.depromeet.core.reservation.domain

/** 운영자에게 보여 주는 예약 상태. DB에서는 중도 이탈도 `NO_SHOW`라 [Reservation.droppedOutAt]으로 나눈다 */
enum class AdminReservationStatus {
    RESERVED,
    ATTENDED,
    NO_SHOW,
    DROPPED_OUT,
    CANCELED,
    ;

    companion object {
        fun of(reservation: Reservation): AdminReservationStatus =
            when (reservation.status) {
                ReservationStatus.RESERVED -> RESERVED
                ReservationStatus.ATTENDED -> ATTENDED
                ReservationStatus.NO_SHOW -> if (reservation.droppedOutAt == null) NO_SHOW else DROPPED_OUT
                ReservationStatus.CANCELED -> CANCELED
            }
    }
}
