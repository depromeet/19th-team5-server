package com.depromeet.core.reservation.service

import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.RoomCapacityPolicy
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import org.slf4j.LoggerFactory
import org.springframework.data.domain.PageRequest
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration

/** 한 방을 검사한 결과 */
enum class CapacityCheckResult {
    /** 인원이 충분해 진행한다 */
    RUNNABLE,

    /** 인원 미달로 방과 예약을 취소했다 */
    CANCELED,

    /** 건드리지 않았다: 없는 방, 이미 검사했거나 취소된 방, 아직 마감 전인 방 */
    SKIPPED,
}

/**
 * 예약 마감 시점 인원 미달 방 자동 취소 (docs/design/reservation.md 「인원 미달 자동 취소」, 정책 INT-04, TKT-02).
 *
 * - 마감(시작 1시간 전)이 지난 방을 한 번씩 검사한다. 면접자 또는 면접관이 0명이거나 1:1이면 방을 취소하고 예약을 모두 `ROOM_CANCELED`로 바꾼다
 * - 면접권은 예약 행에서 계산하므로(ADR-0037) 면접자 예약이 `CANCELED`가 되면 그것이 곧 1장 환불이다. 면접관은 보상을 받지 않았으므로 바뀌는 것이 없다
 * - 방 행을 잠그고 판단한다. 운영자 취소와 같은 방을 동시에 처리해도 한 번만 취소된다
 * - 마감 직전에 시작한 본인 취소(잠그지 않고 조건부 `UPDATE`, ADR-0036)가 인원을 센 뒤에 커밋되지 않도록 마감 [GRACE] 뒤부터 검사한다
 * - 인원은 탈퇴한 회원을 뺀 [ReservationRepository.countTaken]으로 센다 (MEM-14)
 */
@Service
class RoomCapacityService(
    private val roomRepository: InterviewRoomRepository,
    private val reservationRepository: ReservationRepository,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    /** 검사할 방을 [BATCH_SIZE]개씩 처리한다. 한 방이 실패해도 나머지는 계속한다. 취소한 방 수를 준다 */
    fun checkDueRooms(): Int {
        var canceled = 0
        while (true) {
            val startsBefore = clock.instant() + RoomStatus.LOCK_BEFORE_START - GRACE
            val ids = roomRepository.findIdsAwaitingCapacityCheck(startsBefore, PageRequest.of(0, BATCH_SIZE))
            if (ids.isEmpty()) return canceled
            var progressed = false
            for (id in ids) {
                val result = runCatching { check(id) }.onFailure { log.error("방 인원 검사에 실패했다: roomId={}", id, it) }.getOrNull()
                if (result == CapacityCheckResult.CANCELED) canceled++
                if (result != null) progressed = true
            }
            // 모두 실패했으면 같은 방을 다시 읽어 무한히 돌지 않도록 끝낸다. 다음 주기에 다시 시도한다
            if (!progressed || ids.size < BATCH_SIZE) return canceled
        }
    }

    fun check(roomId: Long): CapacityCheckResult =
        checkNotNull(
            transaction.execute {
                val room = roomRepository.findByIdForUpdate(roomId) ?: return@execute CapacityCheckResult.SKIPPED
                val now = clock.instant()
                if (room.canceledAt != null || room.capacityCheckedAt != null) return@execute CapacityCheckResult.SKIPPED
                if (now < room.startsAt - RoomStatus.LOCK_BEFORE_START + GRACE) return@execute CapacityCheckResult.SKIPPED

                val interviewees = reservationRepository.countTaken(roomId, ReservationRole.INTERVIEWEE.name).toInt()
                val interviewers = reservationRepository.countTaken(roomId, ReservationRole.INTERVIEWER.name).toInt()
                room.markCapacityChecked(now)
                if (RoomCapacityPolicy.canRun(interviewees, interviewers)) {
                    CapacityCheckResult.RUNNABLE
                } else {
                    room.cancel(now)
                    reservationRepository.cancelAllOfRoom(roomId, now)
                    CapacityCheckResult.CANCELED
                }
            },
        )

    private companion object {
        const val BATCH_SIZE = 50
        val GRACE: Duration = Duration.ofSeconds(5)
        val log = LoggerFactory.getLogger(RoomCapacityService::class.java)
    }
}
