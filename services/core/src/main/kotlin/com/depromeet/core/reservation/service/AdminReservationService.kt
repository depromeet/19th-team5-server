package com.depromeet.core.reservation.service

import com.depromeet.core.audit.AuditAction
import com.depromeet.core.audit.AuditChange
import com.depromeet.core.audit.AuditEntry
import com.depromeet.core.audit.AuditLogService
import com.depromeet.core.audit.AuditReasonPolicy
import com.depromeet.core.audit.AuditedRoom
import com.depromeet.core.audit.adminActionConflict
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.web.Page
import com.depromeet.core.global.web.PageToken
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.AdminReservationStatus
import com.depromeet.core.reservation.domain.ReservationCancelReason
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.TicketTransactionType
import com.depromeet.core.reservation.repository.ReservationRepository
import org.springframework.data.domain.PageRequest
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** 회원의 예약 한 줄 */
data class AdminReservation(
    val reservationId: Long,
    val roomId: Long,
    val roomTitle: String,
    val startsAt: Instant?,
    val role: ReservationRole,
    val status: AdminReservationStatus,
    val cancelReason: ReservationCancelReason?,
)

/** 면접권 내역 한 줄. [balance]는 이 줄까지 더한 잔액이다 */
data class AdminTicketTransaction(
    val id: Long,
    val createdAt: Instant,
    val type: TicketTransactionType,
    val amount: Int,
    val balance: Int,
    val room: AuditedRoom?,
)

enum class TicketAdjustType {
    GRANT,
    REVOKE,
}

/** 운영자가 보는 회원의 예약 이력·면접권 내역과 면접권 지급·회수 (docs/design/admin.md) */
@Service
class AdminReservationService(
    private val reservationRepository: ReservationRepository,
    private val memberService: MemberService,
    private val auditLogService: AuditLogService,
    private val jdbc: JdbcClient,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun history(
        memberId: Long,
        pageToken: String?,
    ): Page<AdminReservation> {
        memberService.getForAdmin(memberId)
        val before = PageToken.decode(pageToken)
        val rows = reservationRepository.findHistory(memberId, before.at, before.id, PageRequest.of(0, Page.FETCH_SIZE))
        return Page.of(rows) { PageToken(it.room.waitingRoomOpensAt, checkNotNull(it.reservation.id)) }.map { (reservation, room) ->
            AdminReservation(
                reservationId = checkNotNull(reservation.id),
                roomId = reservation.roomId,
                roomTitle = room.title,
                startsAt = room.startsAt,
                role = reservation.role,
                status = AdminReservationStatus.of(reservation),
                cancelReason = reservation.cancelReason,
            )
        }
    }

    /** 저장한 순서(ID)의 역순. 잔액을 같은 순서로 더하므로 시각이 아니라 ID로 자른다 */
    @Transactional(readOnly = true)
    fun ticketTransactions(
        memberId: Long,
        pageToken: String?,
    ): Page<AdminTicketTransaction> {
        memberService.getForAdmin(memberId)
        val rows =
            jdbc
                .sql(
                    """
                    SELECT t.*, r.id AS room_id, r.title, r.starts_at
                    FROM (
                        SELECT id, created_at, type, amount, reservation_id, sum(amount) OVER (ORDER BY id) AS balance
                        FROM ticket_transaction WHERE member_id = :memberId
                    ) t
                    LEFT JOIN reservation v ON v.id = t.reservation_id
                    LEFT JOIN interview_room r ON r.id = v.room_id
                    WHERE t.id < :beforeId
                    ORDER BY t.id DESC
                    LIMIT ${Page.FETCH_SIZE}
                    """,
                ).param("memberId", memberId)
                .param("beforeId", PageToken.decode(pageToken).id)
                .query { rs, _ ->
                    val roomId = rs.getLong("room_id").takeUnless { rs.wasNull() }
                    AdminTicketTransaction(
                        id = rs.getLong("id"),
                        createdAt = rs.getTimestamp("created_at").toInstant(),
                        type = TicketTransactionType.valueOf(rs.getString("type")),
                        amount = rs.getInt("amount"),
                        balance = rs.getInt("balance"),
                        room = roomId?.let { AuditedRoom(it, rs.getString("title"), rs.getTimestamp("starts_at")?.toInstant()) },
                    )
                }.list()
        return Page.of(rows) { PageToken(it.createdAt, it.id) }
    }

    /** 회원 행을 잠근 뒤 잔액을 읽는다. 다른 회수나 예약이 그 사이 잔액을 줄이지 못한다 */
    @Transactional
    fun adjustTickets(
        adminId: Long,
        memberId: Long,
        requestId: UUID,
        type: TicketAdjustType,
        count: Int,
        reason: String,
    ) {
        if (count !in 1..ADJUST_MAX) throw BusinessException(ErrorCode.INVALID_REQUEST)
        AuditReasonPolicy.requireValid(reason)
        memberService.lockForAdminAction(memberId)
        val (action, transactionType, amount) =
            when (type) {
                TicketAdjustType.GRANT -> Triple(AuditAction.TICKET_GRANT, TicketTransactionType.ADMIN_GRANT, count)
                TicketAdjustType.REVOKE -> Triple(AuditAction.TICKET_REVOKE, TicketTransactionType.ADMIN_REVOKE, -count)
            }
        if (auditLogService.isReplay(requestId, adminId, action, memberId, reason, amount)) return

        val balance = reservationRepository.ticketBalance(memberId).toInt()
        if (balance + amount < 0) throw adminActionConflict("회수할 면접권이 부족합니다. 지금 잔액은 ${balance}장입니다.")
        val now = clock.instant()
        reservationRepository.addTicketTransaction(memberId, transactionType.name, amount, null, now)
        auditLogService.record(
            AuditEntry(
                adminId,
                action,
                listOf(AuditChange(AuditChange.TICKET_BALANCE, balance, balance + amount)),
                reason,
                memberId = memberId,
                requestId = requestId,
            ),
            now,
        )
    }

    private companion object {
        /** 한 번에 지급·회수하는 장수. 개발 임시값이다 */
        const val ADJUST_MAX = 10
    }
}
