package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.EvaluationPolicy
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.Reservation
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.RoomAuthorizationFacts
import com.depromeet.core.reservation.repository.EvaluationRepository
import com.depromeet.core.reservation.repository.InterviewerLikeRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/**
 * 면접자가 면접관에게 보내고 거두는 좋아요 (docs/design/like.md).
 *
 * - 검증 순서: 내 면접자 예약이 아님 404 → 면접관이 대상이 아님 404 → 결과가 아직 안 열림 409 `RESULT_NOT_READY`.
 *   남의 것, 없는 것, 역할이 다른 것, 취소·노쇼·탈퇴한 면접관, 평가표를 내지 않은 면접관은 구분하지 않고 404다
 * - 좋아요 하나는 행 하나이고 유니크 제약이 같은 요청이 겹치는 것을 막는다. 지급이 없어 예약 행을 잠그지 않는다 (ADR-0040과 다른 점)
 * - 보내기와 거두기는 같은 요청을 다시 보내도 오류 없이 같은 결과다
 */
@Service
class LikeService(
    private val likeRepository: InterviewerLikeRepository,
    private val reservationRepository: ReservationRepository,
    private val evaluationRepository: EvaluationRepository,
    private val resultService: ResultService,
    private val memberService: MemberService,
    private val authorizationService: AuthorizationService,
    private val clock: Clock,
) {
    @Transactional
    fun give(
        memberId: Long,
        roles: Set<MemberRole>,
        reservationId: Long,
        interviewerId: Long,
    ) {
        resolve(memberId, roles, reservationId, interviewerId)
        likeRepository.give(reservationId, interviewerId, clock.instant())
    }

    @Transactional
    fun withdraw(
        memberId: Long,
        roles: Set<MemberRole>,
        reservationId: Long,
        interviewerId: Long,
    ) {
        resolve(memberId, roles, reservationId, interviewerId)
        likeRepository.withdraw(reservationId, interviewerId)
    }

    /** 내 면접자 예약과 대상 면접관 예약을 확인하고, 대상 면접관 예약을 돌려준다 */
    private fun resolve(
        memberId: Long,
        roles: Set<MemberRole>,
        reservationId: Long,
        interviewerId: Long,
    ): Reservation {
        memberService.getActive(memberId)
        val found = reservationRepository.findWithRoom(reservationId, memberId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        val mine = found.reservation
        if (mine.role != ReservationRole.INTERVIEWEE || mine.status == ReservationStatus.CANCELED) {
            throw BusinessException(ErrorCode.NOT_FOUND)
        }
        val room = found.room
        val facts = factsOf(room)
        val target = reservationRepository.findById(interviewerId).orElse(null) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        val targetFact = facts.reservations.firstOrNull { it.memberId == target.memberId }
        if (target.roomId != mine.roomId ||
            target.role != ReservationRole.INTERVIEWER ||
            target.status !in LIKEABLE_STATUSES ||
            targetFact == null ||
            targetFact.memberStatus == MemberStatus.WITHDRAWN ||
            !evaluationRepository.existsByInterviewerReservationIdAndIntervieweeReservationId(interviewerId, reservationId)
        ) {
            throw BusinessException(ErrorCode.NOT_FOUND)
        }
        authorizationService.check(
            Permission.LIKE_GIVE,
            AuthorizationContext(memberId, roles, AuthorizationResource.RoomAction(facts, target.memberId)),
        )
        if (!resultService.isResultOpen(reservationId, mine.roomId, room.startsAt, clock.instant())) {
            throw BusinessException(ErrorCode.RESULT_NOT_READY)
        }
        return target
    }

    /** 권한 판단에 넘기는 방 참가 사실. 시각은 방 시작 시각에서 구한다 */
    private fun factsOf(room: InterviewRoom): RoomAuthorizationFacts {
        val id = checkNotNull(room.id)
        return RoomAuthorizationFacts(
            roomId = id,
            reservations = reservationRepository.findRoomFacts(id),
            startsAt = room.startsAt,
            interviewEndsAt = EvaluationPolicy.interviewEndsAt(room.startsAt),
            evaluationDeadline = EvaluationPolicy.deadline(room.startsAt),
        )
    }

    private companion object {
        val LIKEABLE_STATUSES = setOf(ReservationStatus.RESERVED, ReservationStatus.ATTENDED)
    }
}
