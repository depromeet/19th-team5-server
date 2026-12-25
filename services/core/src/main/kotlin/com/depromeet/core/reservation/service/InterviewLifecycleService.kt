package com.depromeet.core.reservation.service

import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.notification.service.NotificationService
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.NoShowPolicy
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.RoomCancelReason
import com.depromeet.core.reservation.domain.RoomCapacityPolicy
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.domain.TicketTransactionType
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant

/** realtime이 알린 일을 처리한 결과 */
enum class LifecycleResult {
    OK,

    /** 없는 방, 공개 전 방, 그 방에 예약이 없는 회원 */
    NOT_FOUND,

    /** 이미 취소됐거나 끝난 방, 이미 노쇼로 확정된 예약 */
    CLOSED,
}

/**
 * 면접방에서 일어난 일을 예약에 남긴다 (docs/design/reservation.md 「면접 수명 주기」).
 * 출석·중도 이탈·종료·취소는 realtime이 알리고, 대기실에 끝내 들어오지 않은 노쇼는 core가 시각으로 확정한다.
 *
 * - 모든 쓰기는 방 행을 잠근 뒤 한다. 노쇼 경고를 쌓는 트랜잭션은 회원 행을 먼저 잠근다 (ADR-0036)
 * - 정규방의 노쇼 확정은 [closeDueRooms] 한 곳에서만 한다. 방이 취소됐어도 미출석자는 노쇼다
 * - 자유방은 끝날 때 경고 없이 노쇼로 남긴다 (RSV-12). 종료 보고가 오면 [finish]에서, 오지 않으면 [closeDueRooms]에서 한다
 */
@Service
open class InterviewLifecycleService(
    private val roomRepository: InterviewRoomRepository,
    private val reservationRepository: ReservationRepository,
    private val memberRepository: MemberRepository,
    private val notificationService: NotificationService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    /** 한 번에 읽는 방 수. 테스트에서 작게 바꾼다 */
    protected open val batchSize: Int get() = BATCH_SIZE

    /** 대기실 최초 입장. 이미 출석한 예약이면 처음 시각을 두고 성공한다 */
    fun recordAttendance(
        roomId: Long,
        memberId: Long,
        attendTime: Instant,
    ): LifecycleResult =
        inTransaction {
            val room = roomRepository.findByIdForUpdate(roomId)
            val now = clock.instant()
            if (room == null || !room.isOpenedAt(now)) return@inTransaction LifecycleResult.NOT_FOUND
            val ended = room.scheduledEndsAt?.let { now >= it } == true
            if (room.canceledAt != null || room.finishedAt != null || ended) {
                return@inTransaction LifecycleResult.CLOSED
            }
            val reservation =
                reservationRepository
                    .findActiveReservation(roomId, memberId)
                    ?.takeIf { memberRepository.findById(memberId).get().status != MemberStatus.WITHDRAWN }
                    ?: return@inTransaction LifecycleResult.NOT_FOUND
            when (reservation.status) {
                ReservationStatus.RESERVED -> {
                    reservationRepository.markAttended(checkNotNull(reservation.id), attendTime, now)
                    LifecycleResult.OK
                }

                ReservationStatus.ATTENDED -> {
                    LifecycleResult.OK
                }

                ReservationStatus.NO_SHOW, ReservationStatus.CANCELED -> {
                    LifecycleResult.CLOSED
                }
            }
        }

    /** 5분 유예가 끝난 중도 이탈. 노쇼와 같이 처리한다. 방이 취소된 뒤에 와도 받는다 (INT-11) */
    fun reportDropout(
        roomId: Long,
        memberId: Long,
        dropoutTime: Instant,
    ): LifecycleResult =
        inTransaction {
            memberRepository.findByIdForReservation(memberId) ?: return@inTransaction LifecycleResult.NOT_FOUND
            roomRepository.findByIdForUpdate(roomId) ?: return@inTransaction LifecycleResult.NOT_FOUND
            val reservation =
                reservationRepository.findForDropout(roomId, memberId) ?: return@inTransaction LifecycleResult.NOT_FOUND
            // 다시 온 보고이거나 이미 노쇼인 예약은 경고를 더 쌓지 않는다
            if (reservation.status != ReservationStatus.NO_SHOW) {
                val now = clock.instant()
                reservationRepository.markDroppedOut(checkNotNull(reservation.id), dropoutTime, now)
                if (reservation.status == ReservationStatus.CANCELED && reservation.role == ReservationRole.INTERVIEWEE) {
                    reservationRepository.addTicketTransaction(
                        memberId,
                        TicketTransactionType.REFUND_REVERSAL.name,
                        -1,
                        checkNotNull(reservation.id),
                        now,
                    )
                }
                warn(memberId, now)
            }
            LifecycleResult.OK
        }

    /** 정상·조기 종료. 평가표 제출이 [finishTime]부터 열린다 (EVL-01). 이미 끝난 방은 처음 시각을 둔다 */
    fun finish(
        roomId: Long,
        finishTime: Instant,
    ): LifecycleResult =
        inTransaction {
            val room = roomRepository.findByIdForUpdate(roomId) ?: return@inTransaction LifecycleResult.NOT_FOUND
            if (room.canceledAt != null) return@inTransaction LifecycleResult.CLOSED
            val now = clock.instant()
            room.finish(finishTime, now)
            if (room.isOnDemand) recordNoShows(room, now)
            LifecycleResult.OK
        }

    /**
     * 노쇼 판정 인원 미달이나 진행 중 한쪽 역할 0명으로 realtime이 취소한 방. 출석한 예약을 취소해 면접권을 돌려준다 (TKT-02).
     * 운영자 취소와 달리 시작 뒤에 온다. 이미 취소된 방은 성공이다.
     */
    fun cancel(
        roomId: Long,
        cancelTime: Instant,
    ): LifecycleResult =
        inTransaction {
            val room = roomRepository.findByIdForUpdate(roomId) ?: return@inTransaction LifecycleResult.NOT_FOUND
            room.cancel(RoomCancelReason.UNDERSTAFFED, cancelTime)
            val now = clock.instant()
            reservationRepository.cancelAttendedOfRoom(roomId, now)
            notificationService.notifyRoomCanceled(roomId, now)
            LifecycleResult.OK
        }

    /**
     * 노쇼 판정 시각이 지난 방을 하나씩 확정한다. 한 방이 실패해도 나머지는 계속하고, 실패한 방은 다음 주기에 다시 한다.
     * 확정한 방 수를 준다. 커서는 [RoomCapacityService.checkDueRooms]와 같다.
     */
    fun closeDueRooms(): Int {
        var closed = closeDueOnDemandRooms()
        var afterStartsAt = Instant.EPOCH
        var afterId = 0L
        while (true) {
            val startsBefore = clock.instant() - NoShowPolicy.DEADLINE - NoShowPolicy.RECORD_MARGIN
            val rooms = roomRepository.findAwaitingAttendanceCheck(startsBefore, afterStartsAt, afterId, PageRequest.of(0, batchSize))
            if (rooms.isEmpty()) return closed
            for (room in rooms) {
                runCatching { closeRoom(room.id) }
                    .onSuccess { closed++ }
                    .onFailure { log.error("노쇼 확정에 실패했다: roomId={}", room.id, it) }
            }
            if (rooms.size < batchSize) return closed
            afterStartsAt = rooms.last().startsAt
            afterId = rooms.last().id
        }
    }

    /** 종료 보고가 오지 않은 자유방. 예정 종료에서 여유를 두고 확정한다 */
    private fun closeDueOnDemandRooms(): Int {
        val startedBefore = clock.instant() - RoomStatus.INTERVIEW_LENGTH - NoShowPolicy.RECORD_MARGIN
        return roomRepository.findOnDemandAwaitingAttendanceCheck(startedBefore).count { roomId ->
            runCatching {
                transaction.executeWithoutResult {
                    recordNoShows(checkNotNull(roomRepository.findByIdForUpdate(roomId)), clock.instant())
                }
            }.onFailure { log.error("자유방의 노쇼 확정에 실패했다: roomId={}", roomId, it) }
                .isSuccess
        }
    }

    /** 자유방의 미출석자를 경고 없이 노쇼로 남긴다. 방 행을 잠근 채 부른다 */
    private fun recordNoShows(
        room: InterviewRoom,
        now: Instant,
    ) {
        if (room.attendanceCheckedAt != null) return
        room.markAttendanceChecked(now)
        reservationRepository.markNoShows(checkNotNull(room.id), now)
    }

    /** 한 방의 노쇼를 한 트랜잭션에서 확정한다. 이미 확정한 방이면 아무것도 하지 않는다 */
    open fun closeRoom(roomId: Long) {
        transaction.executeWithoutResult {
            // 예약은 시작 1시간 전에 잠겨 예약자는 늘지 않는다. 그래서 방을 잠그기 전에 읽은 목록으로 회원 행을 먼저 잠근다
            reservationRepository.findMemberIds(roomId).forEach { memberRepository.findByIdForReservation(it) }
            val room = checkNotNull(roomRepository.findByIdForUpdate(roomId))
            if (room.attendanceCheckedAt != null) return@executeWithoutResult
            val now = clock.instant()
            room.markAttendanceChecked(now)
            var canceledHere = false
            if (room.canceledAt == null) {
                val interviewees = reservationRepository.countAttended(roomId, ReservationRole.INTERVIEWEE.name).toInt()
                val interviewers = reservationRepository.countAttended(roomId, ReservationRole.INTERVIEWER.name).toInt()
                if (!RoomCapacityPolicy.canRun(interviewees, interviewers)) {
                    room.cancel(RoomCancelReason.UNDERSTAFFED, now)
                    reservationRepository.cancelAttendedOfRoom(roomId, now)
                    canceledHere = true
                }
            }
            reservationRepository.markNoShows(roomId, now).forEach { warn(it, now) }
            // 노쇼까지 확정한 뒤에 만든다. 노쇼 예약은 면접권을 돌려받지 않는다
            if (canceledHere) notificationService.notifyRoomCanceled(roomId, now)
        }
    }

    private fun warn(
        memberId: Long,
        now: Instant,
    ) = memberRepository.addNoShowWarning(memberId, now, now + NoShowPolicy.RESTRICTION)

    private fun inTransaction(block: () -> LifecycleResult): LifecycleResult = checkNotNull(transaction.execute { block() })

    private companion object {
        const val BATCH_SIZE = 50
        val log = LoggerFactory.getLogger(InterviewLifecycleService::class.java)
    }
}
