package com.depromeet.core.global.security

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.RoomAuthorizationFacts
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant

/** 모든 core 권한 규칙을 판정하는 단일 진입점. */
@Service
class AuthorizationService(
    private val clock: Clock,
) {
    /**
     * [now]는 시간 구간을 보는 규칙의 판정 시각이다. 호출하는 쪽이 앞서 같은 시각으로 구간을 이미 확인했다면 그 값을 넘겨,
     * 두 검사 사이에 구간 끝을 넘겨 결과가 어긋나지 않게 한다. 생략하면 지금 시각이다.
     */
    fun check(
        permission: Permission,
        context: AuthorizationContext,
        now: Instant = clock.instant(),
    ) {
        val allowed =
            when (permission.rule) {
                AuthorizationRule.SELF -> {
                    isSelf(context)
                }

                AuthorizationRule.AUTHENTICATED -> {
                    context.subjectId.isValidMemberId()
                }

                AuthorizationRule.PUBLIC -> {
                    true
                }

                AuthorizationRule.ADMIN -> {
                    hasRole(context, MemberRole.ADMIN)
                }

                AuthorizationRule.MEMBER -> {
                    hasRole(context, MemberRole.MEMBER)
                }

                AuthorizationRule.RESUME_READ -> {
                    canReadResume(context, now)
                }

                AuthorizationRule.DOCUMENT_VIEWER -> {
                    roomFacts(context)?.let { isDocumentViewer(it, context.subjectId) } == true
                }

                AuthorizationRule.ROOM_INTERVIEWER -> {
                    hasReservationRole(context, context.subjectId, ReservationRole.INTERVIEWER)
                }

                AuthorizationRule.ROOM_JOIN -> {
                    canJoinRoom(context, now)
                }

                AuthorizationRule.INTERVIEWEE_TO_INTERVIEWER -> {
                    hasReservationRole(context, context.subjectId, ReservationRole.INTERVIEWEE) &&
                        hasReservationRole(context, roomAction(context)?.targetMemberId, ReservationRole.INTERVIEWER)
                }

                AuthorizationRule.EVALUATION_SUBMIT -> {
                    canSubmitEvaluation(context, now)
                }
            }

        if (!allowed) throw BusinessException(ErrorCode.FORBIDDEN)
    }

    private fun canReadResume(
        context: AuthorizationContext,
        now: Instant,
    ): Boolean {
        val resource = context.resource as? AuthorizationResource.Resume ?: return false
        if (isOwner(context.subjectId, resource.ownerId)) return true
        val room = resource.room ?: return false
        return isDocumentViewer(room, context.subjectId) &&
            hasReservationRole(room, resource.targetMemberId, ReservationRole.INTERVIEWEE) &&
            !now.isBefore(room.waitingRoomOpensAt) &&
            (room.evaluationDeadline == null || !now.isAfter(room.evaluationDeadline))
    }

    /** 서류를 보는 면접관. 중도 이탈해도 평가 마감까지 유지한다 (DOC-05). 이 예외는 서류 열람에만 쓴다 */
    private fun isDocumentViewer(
        room: RoomAuthorizationFacts,
        memberId: Long?,
    ): Boolean =
        hasReservationRole(room, memberId, ReservationRole.INTERVIEWER) ||
            room.reservations.any {
                it.roomId == room.roomId &&
                    it.memberId == memberId &&
                    it.role == ReservationRole.INTERVIEWER &&
                    it.droppedOutAt != null &&
                    it.memberStatus != MemberStatus.WITHDRAWN
            }

    private fun canJoinRoom(
        context: AuthorizationContext,
        now: Instant,
    ): Boolean {
        val room = roomFacts(context) ?: return false
        return isRoomParticipant(room, context.subjectId) &&
            !now.isBefore(room.waitingRoomOpensAt) &&
            (room.interviewEndsAt == null || !now.isAfter(room.interviewEndsAt))
    }

    private fun canSubmitEvaluation(
        context: AuthorizationContext,
        now: Instant,
    ): Boolean {
        val action = roomAction(context) ?: return false
        val endsAt = action.facts.interviewEndsAt ?: return false
        val deadline = action.facts.evaluationDeadline ?: return false
        return hasReservationRole(action.facts, context.subjectId, ReservationRole.INTERVIEWER) &&
            hasReservationRole(action.facts, action.targetMemberId, ReservationRole.INTERVIEWEE) &&
            !now.isBefore(endsAt) &&
            !now.isAfter(deadline)
    }

    private fun isSelf(context: AuthorizationContext): Boolean = isOwner(context.subjectId, context.resource.ownerId())

    private fun isOwner(
        subjectId: Long?,
        ownerId: Long?,
    ): Boolean = subjectId.isValidMemberId() && ownerId == subjectId

    private fun hasRole(
        context: AuthorizationContext,
        role: MemberRole,
    ): Boolean = role in context.memberRoles

    private fun isRoomParticipant(
        room: RoomAuthorizationFacts,
        memberId: Long?,
    ): Boolean = roomRole(room, memberId) != null

    private fun hasReservationRole(
        context: AuthorizationContext,
        memberId: Long?,
        role: ReservationRole,
    ): Boolean = roomFacts(context)?.let { hasReservationRole(it, memberId, role) } == true

    private fun hasReservationRole(
        room: RoomAuthorizationFacts,
        memberId: Long?,
        role: ReservationRole,
    ): Boolean = roomRole(room, memberId) == role

    private fun roomRole(
        room: RoomAuthorizationFacts,
        memberId: Long?,
    ): ReservationRole? {
        if (memberId == null) return null
        return room.reservations
            .firstOrNull {
                it.roomId == room.roomId &&
                    it.memberId == memberId &&
                    it.reservationStatus.isParticipating() &&
                    it.memberStatus != MemberStatus.WITHDRAWN
            }?.role
    }

    private fun ReservationStatus.isParticipating(): Boolean = this == ReservationStatus.RESERVED || this == ReservationStatus.ATTENDED

    private fun roomFacts(context: AuthorizationContext): RoomAuthorizationFacts? =
        when (val resource = context.resource) {
            is AuthorizationResource.Room -> resource.facts
            is AuthorizationResource.RoomAction -> resource.facts
            else -> null
        }

    private fun roomAction(context: AuthorizationContext): AuthorizationResource.RoomAction? =
        context.resource as? AuthorizationResource.RoomAction

    private fun AuthorizationResource.ownerId(): Long? =
        when (this) {
            is AuthorizationResource.Owned -> ownerId
            is AuthorizationResource.Resume -> ownerId
            else -> null
        }

    private fun Long?.isValidMemberId(): Boolean = this != null && this > 0
}
