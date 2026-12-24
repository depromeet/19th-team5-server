package com.depromeet.core.reservation.domain

/** 면접권이 늘거나 준 원인 (docs/design/reservation.md 「면접권」) */
enum class TicketTransactionType {
    CARRYOVER,
    SIGNUP,
    RESERVE,
    REFUND,
    REFUND_REVERSAL,
    REWARD,
    ADMIN_GRANT,
    ADMIN_REVOKE,
}
