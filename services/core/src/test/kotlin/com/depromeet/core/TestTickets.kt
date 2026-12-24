package com.depromeet.core

import org.springframework.jdbc.core.JdbcTemplate

/** SQL로 넣은 회원에게 가입 면접권 내역을 넣는다 */
fun JdbcTemplate.insertSignupTickets(memberId: Long) {
    update("INSERT INTO ticket_transaction (member_id, type, amount, created_at) VALUES (?, 'SIGNUP', 2, now())", memberId)
}

/** SQL로 넣은 예약이 취소되지 않은 면접자 예약이면 쓴 면접권 내역을 넣는다 */
fun JdbcTemplate.insertReserveTicket(reservationId: Long) {
    update(
        "INSERT INTO ticket_transaction (member_id, type, amount, reservation_id, created_at) " +
            "SELECT member_id, 'RESERVE', -1, id, now() FROM reservation WHERE id = ? AND role = 'INTERVIEWEE' AND status <> 'CANCELED'",
        reservationId,
    )
}
