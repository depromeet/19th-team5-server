package com.depromeet.core.notification.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.notification.domain.RoomCancelReason
import com.depromeet.core.notification.repository.NotificationRepository
import com.depromeet.core.notification.repository.NotificationWithRoom
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Duration
import java.time.Instant

data class NotificationList(
    val unreadCount: Int,
    val items: List<NotificationWithRoom>,
)

/** 인앱 알림 (docs/design/notification.md, 정책 NTF-01) */
@Service
class NotificationService(
    private val repository: NotificationRepository,
    private val memberService: MemberService,
    private val authorizationService: AuthorizationService,
    private val clock: Clock,
    private val events: ApplicationEventPublisher,
) {
    @Transactional(readOnly = true)
    fun list(
        memberId: Long,
        roles: Set<MemberRole>,
    ): NotificationList {
        authorize(Permission.NOTIFICATION_READ, memberId, roles)
        val items = repository.findRecent(memberId, cutoff(clock.instant()))
        return NotificationList(items.count { it.notification.readAt == null }, items)
    }

    /** 스트림을 열 수 있는 회원인지 확인한다. 연결이 열린 동안 트랜잭션을 잡지 않도록 따로 부른다 */
    @Transactional(readOnly = true)
    fun checkReadable(
        memberId: Long,
        roles: Set<MemberRole>,
    ) {
        authorize(Permission.NOTIFICATION_READ, memberId, roles)
    }

    @Transactional
    fun markRead(
        memberId: Long,
        roles: Set<MemberRole>,
        notificationId: Long,
    ) {
        authorize(Permission.NOTIFICATION_UPDATE, memberId, roles)
        val now = clock.instant()
        if (repository.markRead(notificationId, memberId, now, cutoff(now)) == 0) throw BusinessException(ErrorCode.NOT_FOUND)
    }

    /** 방을 취소하고 예약 상태를 바꾼 트랜잭션 안에서 부른다. 알림 저장이 실패하면 취소도 롤백된다 (ADR-0061) */
    @Transactional(propagation = Propagation.MANDATORY)
    fun notifyRoomCanceled(
        roomId: Long,
        reason: RoomCancelReason,
        now: Instant,
    ): Int {
        val memberIds = repository.insertRoomCanceled(roomId, reason.name, now)
        events.publishCreated(memberIds)
        return memberIds.size
    }

    /** 탈퇴 트랜잭션 안에서 부른다 */
    @Transactional(propagation = Propagation.MANDATORY)
    fun deleteAllOf(memberId: Long) {
        repository.deleteAllByMember(memberId)
    }

    private fun authorize(
        permission: Permission,
        memberId: Long,
        roles: Set<MemberRole>,
    ) {
        memberService.getActive(memberId)
        authorizationService.check(permission, AuthorizationContext(memberId, roles, AuthorizationResource.Owned(memberId)))
    }

    private fun cutoff(now: Instant): Instant = now - RETENTION

    companion object {
        /** 보관 기간 (NTF-01) */
        val RETENTION: Duration = Duration.ofDays(30)
    }
}
