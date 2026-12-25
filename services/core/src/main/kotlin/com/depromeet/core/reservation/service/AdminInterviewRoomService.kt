package com.depromeet.core.reservation.service

import com.depromeet.core.audit.AuditAction
import com.depromeet.core.audit.AuditChange
import com.depromeet.core.audit.AuditEntry
import com.depromeet.core.audit.AuditLogService
import com.depromeet.core.audit.AuditReasonPolicy
import com.depromeet.core.audit.RoomCompensation
import com.depromeet.core.audit.adminActionConflict
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.domain.MemberRef
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.member.service.changePenalty
import com.depromeet.core.reservation.domain.AdminReservationStatus
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.InterviewRoomPolicy
import com.depromeet.core.reservation.domain.ReservationCancelReason
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.RoomCancelReason
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.domain.ScheduleType
import com.depromeet.core.reservation.domain.TicketTransactionType
import com.depromeet.core.reservation.repository.EvaluationRepository
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.repository.ReservationWithMember
import com.fasterxml.jackson.annotation.JsonUnwrapped
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

/** 장애 보상을 할 수 있는지 (OPS-02) */
enum class CompensationStatus {
    NOT_ELIGIBLE,
    AVAILABLE,
    COMPENSATED,
}

data class AdminSeats(
    val total: Int,
    /** 방 취소로 취소된 예약은 세고, 본인이 취소한 예약과 탈퇴 회원은 뺀다 */
    val reserved: Int,
)

/** 운영자가 보는 방 한 줄 */
data class AdminRoom(
    val id: Long,
    val title: String,
    val scheduleType: ScheduleType,
    /** 자유방은 null이다 */
    val startsAt: Instant?,
    /** 자유방의 면접을 시작한 시각 */
    val startedAt: Instant?,
    val opensAt: Instant,
    val status: RoomStatus,
    val cancelReason: RoomCancelReason?,
    val seats: Map<ReservationRole, AdminSeats>,
    /** 중도 이탈은 세지 않는다 */
    val noShowCount: Int,
    val compensationStatus: CompensationStatus,
)

data class AdminRoomDetail(
    @get:JsonUnwrapped
    val room: AdminRoom,
    val canceledAt: Instant?,
    val compensation: RoomCompensation?,
    val participants: List<AdminParticipant>,
)

data class AdminParticipant(
    val member: MemberRef,
    val email: String?,
    val role: ReservationRole,
    val status: AdminReservationStatus,
    val cancelReason: ReservationCancelReason?,
    val attendedAt: Instant?,
    val evaluation: EvaluationProgress?,
)

/** 면접관이 낸 평가표 수와 맡은 면접자 수 */
data class EvaluationProgress(
    val submitted: Int,
    val total: Int,
)

/**
 * 운영자의 면접방 조회와 장애 보상 (docs/design/admin.md).
 * 방과 예약을 따로 읽으므로 조회는 한 스냅숏에서 한다. 아니면 그 사이 방이 취소돼 서로 다른 시점이 섞인다.
 */
@Service
class AdminInterviewRoomService(
    private val roomRepository: InterviewRoomRepository,
    private val reservationRepository: ReservationRepository,
    private val evaluationRepository: EvaluationRepository,
    private val memberRepository: MemberRepository,
    private val auditLogService: AuditLogService,
    private val clock: Clock,
) {
    /** [date]는 한국 날짜, 없으면 오늘. 오늘 목록에는 다른 날 만든 자유방도 끝나거나 취소될 때까지 나온다 */
    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun list(
        date: LocalDate?,
        status: RoomStatus?,
    ): List<AdminRoom> {
        val now = clock.instant()
        val today = InterviewRoomPolicy.today(now)
        val (from, to) = InterviewRoomPolicy.dayRange(date ?: today)
        val ofDay = roomRepository.findAllOfDay(from, to)
        val carriedOver =
            if (date == null || date == today) {
                roomRepository.findOnDemandCandidates().filter { it.opensAt < from && it.status(now) != RoomStatus.FINISHED }
            } else {
                emptyList()
            }
        val rooms = (carriedOver + ofDay).filter { status == null || it.statusForAdmin(now) == status }
        val roomIds = rooms.map { checkNotNull(it.id) }
        val participants = reservationRepository.findAllWithMember(roomIds).groupBy { it.reservation.roomId }
        val compensations = auditLogService.compensationsOf(roomIds)
        return rooms.map { summaryOf(it, participants[it.id].orEmpty(), compensations[it.id], now) }
    }

    @Transactional(readOnly = true, isolation = Isolation.REPEATABLE_READ)
    fun detail(roomId: Long): AdminRoomDetail {
        val room = roomRepository.findById(roomId).orElse(null) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        val participants = reservationRepository.findAllWithMember(listOf(roomId))
        val compensation = auditLogService.compensationsOf(listOf(roomId))[roomId]
        return AdminRoomDetail(
            room = summaryOf(room, participants, compensation, clock.instant()),
            canceledAt = room.canceledAt,
            compensation = compensation,
            participants = participants.map(::participantOf),
        )
    }

    /**
     * 회원 행을 ID 순으로 잠근 뒤 방 행을 잠근다 (ADR-0036). 끝난 방이라 예약자는 늘지 않는다.
     * 보상 여부는 감사 로그로 판단하므로 바뀐 값이 없는 참가자도 로그를 남긴다.
     */
    @Transactional
    fun compensate(
        adminId: Long,
        roomId: Long,
        reason: String,
    ) {
        AuditReasonPolicy.requireValid(reason)
        reservationRepository.findMemberIds(roomId).forEach { memberRepository.findByIdForReservation(it) }
        val room = roomRepository.findByIdForUpdate(roomId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        val now = clock.instant()
        val participants = reservationRepository.findAllWithMember(listOf(roomId)).filter(::counted)
        when (compensationStatusOf(room, participants, auditLogService.compensationsOf(listOf(roomId))[roomId])) {
            CompensationStatus.COMPENSATED -> throw adminActionConflict("이미 장애 보상을 한 방입니다.")
            CompensationStatus.NOT_ELIGIBLE -> throw adminActionConflict("참가자 전원이 노쇼인 방만 보상할 수 있습니다.")
            CompensationStatus.AVAILABLE -> Unit
        }
        for ((reservation, member) in participants) {
            val memberId = reservation.memberId
            val changes = member.changePenalty(now) { cancelWarning(now) }.toMutableList()
            if (reservation.role == ReservationRole.INTERVIEWEE) {
                val balance = reservationRepository.ticketBalance(memberId).toInt()
                reservationRepository.addTicketTransaction(memberId, TicketTransactionType.ADMIN_GRANT.name, 1, reservation.id, now)
                changes += AuditChange(AuditChange.TICKET_BALANCE, balance, balance + 1)
            }
            auditLogService.record(
                AuditEntry(adminId, AuditAction.OUTAGE_COMPENSATE, changes, reason, memberId = memberId, roomId = roomId),
                now,
            )
        }
    }

    private fun summaryOf(
        room: InterviewRoom,
        all: List<ReservationWithMember>,
        compensation: RoomCompensation?,
        now: Instant,
    ): AdminRoom {
        val participants = all.filter(::counted)
        return AdminRoom(
            id = checkNotNull(room.id),
            title = room.title,
            scheduleType = room.scheduleType,
            startsAt = room.startsAt,
            startedAt = room.startedAt,
            opensAt = room.opensAt,
            status = room.statusForAdmin(now),
            cancelReason = room.cancelReason,
            seats =
                ReservationRole.entries.associateWith { role ->
                    AdminSeats(room.seatsOf(role), participants.count { it.reservation.role == role })
                },
            noShowCount = participants.count(::noShow),
            compensationStatus = compensationStatusOf(room, participants, compensation),
        )
    }

    /** 인원과 보상 조건에서 본인이 취소한 예약은 뺀다 */
    private fun counted(row: ReservationWithMember): Boolean = row.reservation.cancelReason != ReservationCancelReason.MEMBER

    private fun noShow(row: ReservationWithMember): Boolean = AdminReservationStatus.of(row.reservation) == AdminReservationStatus.NO_SHOW

    /** 자유방은 노쇼에 경고가 없고 면접권도 쓰지 않아 보상할 것이 없다 */
    private fun compensationStatusOf(
        room: InterviewRoom,
        participants: List<ReservationWithMember>,
        compensation: RoomCompensation?,
    ): CompensationStatus =
        when {
            compensation != null -> CompensationStatus.COMPENSATED
            !room.isOnDemand && participants.isNotEmpty() && participants.all(::noShow) -> CompensationStatus.AVAILABLE
            else -> CompensationStatus.NOT_ELIGIBLE
        }

    private fun participantOf(row: ReservationWithMember): AdminParticipant {
        val (reservation, member) = row
        val evaluates =
            reservation.role == ReservationRole.INTERVIEWER &&
                (reservation.status == ReservationStatus.RESERVED || reservation.status == ReservationStatus.ATTENDED)
        return AdminParticipant(
            member = MemberRef(reservation.memberId, member.nickname),
            email = member.email,
            role = reservation.role,
            status = AdminReservationStatus.of(reservation),
            cancelReason = reservation.cancelReason,
            attendedAt = reservation.attendedAt,
            evaluation =
                if (evaluates) {
                    val targets = evaluationRepository.findTargets(reservation.roomId, checkNotNull(reservation.id))
                    EvaluationProgress(submitted = targets.count { it.submitted }, total = targets.size)
                } else {
                    null
                },
        )
    }
}
