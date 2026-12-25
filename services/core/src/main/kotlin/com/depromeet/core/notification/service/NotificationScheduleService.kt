package com.depromeet.core.notification.service

import com.depromeet.core.notification.domain.NotificationType
import com.depromeet.core.notification.repository.NotificationRepository
import com.depromeet.core.notification.repository.ResultCandidate
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.service.ResultService
import org.slf4j.LoggerFactory
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 시간이 되면 만드는 알림 (docs/design/notification.md 「시간 알림과 결과 도착」, 정책 NTF-02). 구간이 지나면 만들지 않는다 */
@Service
class NotificationScheduleService(
    private val repository: NotificationRepository,
    private val resultService: ResultService,
    private val clock: Clock,
    private val events: ApplicationEventPublisher,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    /** 만든 행 수를 준다. 유형마다 따로 커밋해 하나가 실패해도 나머지는 만든다. 실패한 유형은 다음 주기에 다시 한다 */
    fun createTimed(): Int {
        val now = clock.instant()
        return insert(NotificationType.RESERVATION_LOCKED) {
            repository.insertReservationLocked(now, now + WAITING_ROOM_NOTICE, now + RoomStatus.LOCK_BEFORE_START)
        } +
            insert(NotificationType.WAITING_ROOM_SOON) {
                repository.insertWaitingRoomSoon(now, now, now + WAITING_ROOM_NOTICE)
            } +
            insert(NotificationType.DOCUMENTS_ARRIVED) {
                repository.insertDocumentsArrived(now, now - RoomStatus.PREPARATION_LENGTH, now)
            }
    }

    /**
     * 결과가 열린 면접자에게 만든다. 판정은 결과 봉투와 같은 [ResultService.isResultOpen]을 쓰고 쓰기 트랜잭션 밖에서 한다.
     * 방마다 따로 커밋해 한 방이 실패해도 나머지는 만든다
     */
    fun createResults(): Int {
        val now = clock.instant()
        return repository
            .findResultCandidates(now - RESULT_WINDOW, now)
            .groupBy { checkNotNull(it.room.id) }
            .entries
            .sumOf { (roomId, candidates) -> createResults(roomId, candidates, now) }
    }

    private fun createResults(
        roomId: Long,
        candidates: List<ResultCandidate>,
        now: Instant,
    ): Int =
        runCatching {
            val opened = candidates.filter { resultService.isResultOpen(it.reservationId, roomId, it.room.scheduledEndsAt, now) }
            createAndPublish { opened.flatMap { repository.insertResultArrived(it.reservationId, now) } }
        }.onFailure { log.error("방 {}의 결과 도착 알림을 만들지 못했다", roomId, it) }
            .getOrDefault(0)

    /** 한 트랜잭션에서 만들고 신호를 발행한다. 만든 수를 준다 */
    private fun createAndPublish(action: () -> List<Long>): Int =
        checkNotNull(
            transaction.execute {
                val memberIds = action()
                events.publishCreated(memberIds)
                memberIds.size
            },
        )

    /** 보관 기간이 지난 알림을 지운다 (NTF-01) */
    fun deleteExpired(): Int =
        checkNotNull(
            transaction.execute { repository.deleteCreatedAtOrBefore(clock.instant() - NotificationService.RETENTION) },
        )

    private fun insert(
        type: NotificationType,
        action: () -> List<Long>,
    ): Int =
        runCatching { createAndPublish(action) }
            .onFailure { log.error("{} 알림을 만들지 못했다", type, it) }
            .getOrDefault(0)

    private companion object {
        /** 대기실 입장 안내 시점 (NTF-02) */
        val WAITING_ROOM_NOTICE: Duration = Duration.ofMinutes(10)

        /** 결과 도착을 찾는 범위. 이보다 오래된 방은 보내지 않는다 */
        val RESULT_WINDOW: Duration = Duration.ofDays(3)

        val log = LoggerFactory.getLogger(NotificationScheduleService::class.java)
    }
}
