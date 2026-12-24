package com.depromeet.core.reservation.service

import com.depromeet.core.audit.AuditAction
import com.depromeet.core.audit.AuditChange
import com.depromeet.core.audit.AuditEntry
import com.depromeet.core.audit.AuditLogService
import com.depromeet.core.audit.AuditReasonPolicy
import com.depromeet.core.audit.adminActionConflict
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.notification.service.NotificationService
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.InterviewRoomPolicy
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.RoomCancelReason
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.domain.RoomType
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.repository.RoomRequestRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import kotlin.math.max

/** 방 등록 요청. 값은 아직 검사하지 않았다 */
data class NewRoom(
    val title: String,
    val roomType: RoomType,
    val startsAt: Instant,
    val opensAt: Instant?,
    val intervieweeSeats: Int,
    val interviewerSeats: Int,
    /** 개설 요청으로 만드는 방이면 그 요청. 방이 만들어지면 요청은 `OPENED`가 된다 */
    val roomRequestId: Long? = null,
)

/** 방과 그 방의 지금 상태, 역할별 남은 자리, 부른 회원의 취소되지 않은 예약 ID(없으면 null) */
data class RoomView(
    val room: InterviewRoom,
    val status: RoomStatus,
    val intervieweeSeatsLeft: Int,
    val interviewerSeatsLeft: Int,
    val myReservationId: Long? = null,
)

/**
 * 면접방 등록·취소·목록·상세 (docs/design/reservation.md).
 *
 * - 방 상태는 요청 시각(주입한 [Clock])으로 계산한다. 저장하는 것은 취소 시각뿐이다
 * - 입력 규칙은 [InterviewRoomPolicy]. 틀리면 400 `INVALID_REQUEST`
 * - 액세스 토큰은 탈퇴 뒤에도 만료까지 유효하므로(ADR-0005) 부르는 회원이 탈퇴했는지 먼저 본다 (401)
 * - 등록과 취소를 부른 운영자가 유효한지는 컨트롤러가 본다
 */
@Service
class InterviewRoomService(
    private val repository: InterviewRoomRepository,
    private val roomRequestRepository: RoomRequestRepository,
    private val reservationRepository: ReservationRepository,
    private val memberService: MemberService,
    private val notificationService: NotificationService,
    private val auditLogService: AuditLogService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun create(
        adminId: Long,
        request: NewRoom,
    ): RoomView {
        val now = clock.instant()
        val startsAt = InterviewRoomPolicy.toStoredPrecision(request.startsAt)
        val opensAt = InterviewRoomPolicy.toStoredPrecision(request.opensAt ?: InterviewRoomPolicy.defaultOpensAt(startsAt))
        val valid =
            InterviewRoomPolicy.isFixedSlot(startsAt) &&
                InterviewRoomPolicy.isValidTitle(request.title) &&
                InterviewRoomPolicy.isValidSeats(request.intervieweeSeats) &&
                InterviewRoomPolicy.isValidSeats(request.interviewerSeats) &&
                InterviewRoomPolicy.isValidStart(startsAt, now) &&
                InterviewRoomPolicy.isValidOpensAt(opensAt, startsAt)
        if (!valid) throw BusinessException(ErrorCode.INVALID_REQUEST)

        return checkNotNull(
            transaction.execute {
                // 개설 요청으로 만드는 방이면 요청 행을 잠그고 확인한다. 같은 요청에 방 두 개가 붙지 않는다
                val roomRequest =
                    request.roomRequestId?.let {
                        roomRequestRepository.findByIdForUpdate(it) ?: throw BusinessException(ErrorCode.NOT_FOUND)
                    }
                if (roomRequest?.isOpened() == true) throw BusinessException(ErrorCode.ROOM_REQUEST_ALREADY_OPENED)

                val room =
                    repository.save(
                        InterviewRoom(
                            request.title,
                            request.roomType,
                            startsAt,
                            opensAt,
                            request.intervieweeSeats,
                            request.interviewerSeats,
                            now,
                        ),
                    )
                roomRequest?.open(checkNotNull(room.id), now)
                auditLogService.record(
                    AuditEntry(
                        adminId,
                        AuditAction.ROOM_CREATE,
                        AuditChange.changed(
                            AuditChange("title", null, room.title),
                            AuditChange("roomType", null, room.roomType),
                            AuditChange("startsAt", null, room.startsAt),
                            AuditChange("opensAt", null, room.opensAt),
                            AuditChange("intervieweeSeats", null, room.intervieweeSeats),
                            AuditChange("interviewerSeats", null, room.interviewerSeats),
                            AuditChange("roomRequestId", null, request.roomRequestId),
                        ),
                        roomId = room.id,
                    ),
                    now,
                )
                view(room, emptyMap(), now)
            },
        )
    }

    /**
     * 방 행을 잠그고 취소한다. 이미 취소된 방과 시작한 방은 409.
     * 같은 트랜잭션에서 그 방의 `RESERVED` 예약을 모두 `ROOM_CANCELED`로 바꾼다. 면접자는 환불 내역도 함께 남는다.
     */
    fun cancel(
        adminId: Long,
        roomId: Long,
        reason: String,
    ) {
        AuditReasonPolicy.requireValid(reason)
        transaction.executeWithoutResult {
            val room = repository.findByIdForUpdate(roomId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
            val now = clock.instant()
            if (room.canceledAt != null) throw adminActionConflict("이미 취소된 방입니다.")
            if (now >= room.startsAt) throw BusinessException(ErrorCode.RESERVATION_LOCKED)
            val before = room.statusForAdmin(now)
            room.cancel(RoomCancelReason.OPERATOR, now)
            reservationRepository.cancelAllOfRoom(roomId, now)
            notificationService.notifyRoomCanceled(roomId, now)
            auditLogService.record(
                AuditEntry(
                    adminId,
                    AuditAction.ROOM_CANCEL,
                    listOf(AuditChange("status", before, RoomStatus.CANCELED)),
                    reason = reason,
                    roomId = roomId,
                ),
                now,
            )
        }
    }

    /** [date]는 한국 날짜, 없으면 오늘. 공개됐고 취소되지 않은 방을 준다. 정원이 찬 방과 예약 마감이 지난 방도 준다(RSV-06). 예약 가능 여부는 `status`와 남은 자리로 본다 */
    fun list(
        memberId: Long,
        date: LocalDate?,
    ): List<RoomView> {
        memberService.getActive(memberId)
        val now = clock.instant()
        val (from, to) = InterviewRoomPolicy.dayRange(date ?: InterviewRoomPolicy.today(now))
        val rooms = repository.findListed(from, to, now)
        if (rooms.isEmpty()) return emptyList()
        val taken = takenBy(rooms)
        val mine = myReservationIds(memberId, rooms)
        return rooms.map { view(it, taken, now, mine[checkNotNull(it.id)]) }
    }

    /** 공개 전이거나 없는 방은 구분하지 않고 404. 취소된 방과 마감된 방, 가득 찬 방은 200이다 */
    fun detail(
        memberId: Long,
        roomId: Long,
    ): RoomView {
        memberService.getActive(memberId)
        val now = clock.instant()
        val room = repository.findById(roomId).orElse(null)?.takeIf { it.isOpenedAt(now) } ?: throw BusinessException(ErrorCode.NOT_FOUND)
        return view(room, takenBy(listOf(room)), now, myReservationIds(memberId, listOf(room))[roomId])
    }

    private fun myReservationIds(
        memberId: Long,
        rooms: List<InterviewRoom>,
    ): Map<Long, Long> =
        reservationRepository.findMyReservationIds(memberId, rooms.map { checkNotNull(it.id) }).associate {
            it.roomId to
                it.id
        }

    private fun takenBy(rooms: List<InterviewRoom>): Map<Pair<Long, String>, Long> =
        repository.seatCounts(rooms.map { checkNotNull(it.id) }).associate { (it.roomId to it.role) to it.taken }

    private fun view(
        room: InterviewRoom,
        taken: Map<Pair<Long, String>, Long>,
        now: Instant,
        myReservationId: Long? = null,
    ): RoomView {
        fun left(role: ReservationRole): Int = max(0, room.seatsOf(role) - (taken[checkNotNull(room.id) to role.name] ?: 0L).toInt())
        return RoomView(
            room = room,
            status = room.status(now),
            intervieweeSeatsLeft = left(ReservationRole.INTERVIEWEE),
            interviewerSeatsLeft = left(ReservationRole.INTERVIEWER),
            myReservationId = myReservationId,
        )
    }
}
