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
    fun check(
        permission: Permission,
        context: AuthorizationContext,
    ) {
        val now = clock.instant()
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

                AuthorizationRule.RESERVATION_CREATE -> {
                    canCreateReservation(context, now)
                }

                AuthorizationRule.RESERVATION_CANCEL -> {
                    canCancelReservation(context, now)
                }

                AuthorizationRule.ROOM_INTERVIEWER -> {
                    hasReservationRole(context, context.subjectId, ReservationRole.INTERVIEWER)
                }

                AuthorizationRule.ROOM_INTERVIEWEE -> {
                    hasReservationRole(context, context.subjectId, ReservationRole.INTERVIEWEE)
                }

                AuthorizationRule.ROOM_PARTICIPANT -> {
                    isRoomParticipant(context, context.subjectId)
                }

                AuthorizationRule.ROOM_JOIN -> {
                    canJoinRoom(context, now)
                }

                AuthorizationRule.INTERVIEWER_TO_INTERVIEWEE -> {
                    hasReservationRole(context, context.subjectId, ReservationRole.INTERVIEWER) &&
                        hasReservationRole(context, roomAction(context)?.targetMemberId, ReservationRole.INTERVIEWEE)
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
        return hasReservationRole(room, context.subjectId, ReservationRole.INTERVIEWER) &&
            hasReservationRole(room, resource.targetMemberId, ReservationRole.INTERVIEWEE) &&
            !now.isBefore(room.startsAt.minusSeconds(ONE_HOUR_SECONDS)) &&
            !now.isAfter(room.evaluationDeadline)
    }

    private fun canCreateReservation(
        context: AuthorizationContext,
        now: Instant,
    ): Boolean {
        val facts = (context.resource as? AuthorizationResource.ReservationCreation)?.facts ?: return false
        return context.subjectId == facts.memberId &&
            hasRole(context, MemberRole.MEMBER) &&
            facts.memberStatus == MemberStatus.ACTIVE &&
            facts.onboardingCompleted &&
            !now.isAfter(facts.startsAt.minusSeconds(ONE_HOUR_SECONDS)) &&
            (facts.role != ReservationRole.INTERVIEWEE || facts.hasInterviewProfile)
    }

    private fun canCancelReservation(
        context: AuthorizationContext,
        now: Instant,
    ): Boolean {
        val reservation = context.resource as? AuthorizationResource.Reservation ?: return false
        return isOwner(context.subjectId, reservation.ownerId) &&
            now.isBefore(reservation.startsAt.minusSeconds(ONE_HOUR_SECONDS))
    }

    private fun canJoinRoom(
        context: AuthorizationContext,
        now: Instant,
    ): Boolean {
        val room = roomFacts(context) ?: return false
        return isRoomParticipant(room, context.subjectId) &&
            !now.isBefore(room.startsAt.minusSeconds(ROOM_OPEN_SECONDS)) &&
            !now.isAfter(room.interviewEndsAt)
    }

    private fun canSubmitEvaluation(
        context: AuthorizationContext,
        now: Instant,
    ): Boolean {
        val action = roomAction(context) ?: return false
        return hasReservationRole(action.facts, context.subjectId, ReservationRole.INTERVIEWER) &&
            hasReservationRole(action.facts, action.targetMemberId, ReservationRole.INTERVIEWEE) &&
            !now.isBefore(action.facts.interviewEndsAt) &&
            !now.isAfter(action.facts.evaluationDeadline)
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
        context: AuthorizationContext,
        memberId: Long?,
    ): Boolean = roomFacts(context)?.let { isRoomParticipant(it, memberId) } == true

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
            is AuthorizationResource.Reservation -> ownerId
            else -> null
        }

    private fun Long?.isValidMemberId(): Boolean = this != null && this > 0

    private companion object {
        const val ONE_HOUR_SECONDS = 60 * 60L
        const val ROOM_OPEN_SECONDS = 15 * 60L
    }
}
