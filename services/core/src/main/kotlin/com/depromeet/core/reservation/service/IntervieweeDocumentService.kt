package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.security.AuthorizationContext
import com.depromeet.core.global.security.AuthorizationResource
import com.depromeet.core.global.security.AuthorizationService
import com.depromeet.core.global.security.Permission
import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.EvaluationPolicy
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.RoomAuthorizationFacts
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.resume.domain.CoverLetter
import com.depromeet.core.resume.domain.Experience
import com.depromeet.core.resume.domain.Portfolio
import com.depromeet.core.resume.service.CoverLetterService
import com.depromeet.core.resume.service.ExperienceService
import com.depromeet.core.resume.service.PortfolioService
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import java.time.Clock
import java.time.Instant

/** 면접관이 보는 면접자 한 명의 서류. [reservationId]는 면접자 예약 ID라서 회원 ID가 나가지 않는다 */
data class IntervieweeDocuments(
    val reservationId: Long,
    val nickname: String,
    val careerLevel: CareerLevel?,
    val participation: ParticipationCounts,
    val coverLetters: List<CoverLetter>,
    val experiences: List<Experience>,
    val portfolios: List<PortfolioDocument>,
)

/** 면접관이 보는 포트폴리오. 읽기 링크([url])는 서명이 들어 있어 로그에 남기지 않는다 */
data class PortfolioDocument(
    val fileName: String,
    val sizeBytes: Long,
    val url: String,
    val expiresAt: Instant,
)

/**
 * 면접관의 면접자 서류 열람 (docs/design/evaluation.md 「서류 열람」).
 *
 * 검증 순서(명세): 없는 방 404 → 이 방 면접관이 아님 403 → 열람 시간 밖 409 `DOCUMENTS_NOT_OPEN` → 200.
 * 시간 구간 밖은 권한 규칙 `RESUME_READ`가 403으로 막지만 명세는 409라서 구간을 먼저 보고 바꾼다.
 */
@Service
class IntervieweeDocumentService(
    private val reservationRepository: ReservationRepository,
    private val roomRepository: InterviewRoomRepository,
    private val experienceService: ExperienceService,
    private val coverLetterService: CoverLetterService,
    private val portfolioService: PortfolioService,
    private val memberService: MemberService,
    private val participationService: ParticipationService,
    private val authorizationService: AuthorizationService,
    private val clock: Clock,
) {
    private val log = LoggerFactory.getLogger(javaClass)

    fun list(
        memberId: Long,
        roles: Set<MemberRole>,
        roomId: Long,
    ): List<IntervieweeDocuments> {
        // 시간 검사와 면접자별 권한 검사가 같은 시각을 쓴다. 따로 읽으면 마감 정각에 걸린 요청이 403으로 바뀔 수 있다
        val now = clock.instant()
        memberService.getActive(memberId)
        val room = roomRepository.findById(roomId).orElseThrow { BusinessException(ErrorCode.NOT_FOUND) }
        val facts = factsOf(room)
        authorizationService.check(
            Permission.RESUME_LIST,
            AuthorizationContext(memberId, roles, AuthorizationResource.Room(facts)),
            now,
        )
        if (!EvaluationPolicy.isDocumentsOpenAt(room.startsAt, now)) throw BusinessException(ErrorCode.DOCUMENTS_NOT_OPEN)

        val profiles = reservationRepository.findIntervieweeProfiles(checkNotNull(room.id))
        val participations = participationService.ofAll(profiles.map { it.memberId })
        // 권한 검사를 모두 통과한 뒤에만 포트폴리오를 읽는다. 면접자 수와 상관없이 쿼리 한 번이다
        profiles.forEach {
            authorizationService.check(
                Permission.RESUME_READ,
                AuthorizationContext(memberId, roles, AuthorizationResource.Resume(it.memberId, facts, it.memberId)),
                now,
            )
        }
        val portfolios = portfolioService.findAllOf(profiles.map { it.memberId })
        return profiles.map {
            IntervieweeDocuments(
                reservationId = it.reservationId,
                nickname = checkNotNull(it.nickname),
                careerLevel = it.careerLevel,
                participation = participations.getValue(it.memberId),
                coverLetters = coverLetterService.findAllOf(it.memberId),
                experiences = experienceService.findAllOf(it.memberId),
                portfolios = portfolios[it.memberId].orEmpty().mapNotNull { portfolio -> documentOf(portfolio, facts.evaluationDeadline) },
            )
        }
    }

    /**
     * 읽기 링크를 만들지 못한 포트폴리오는 목록에서 뺀다. 한 파일 때문에 다른 서류까지 못 보게 하지 않는다.
     * 로그에는 포트폴리오 ID와 예외 종류만 남긴다(링크와 예외 메시지는 남기지 않는다)
     */
    private fun documentOf(
        portfolio: Portfolio,
        deadline: Instant,
    ): PortfolioDocument? =
        try {
            portfolioService.fileLinkOf(portfolio, deadline)?.let { link ->
                PortfolioDocument(portfolio.fileName, portfolio.sizeBytes, link.url, link.expiresAt)
            }
        } catch (e: Exception) {
            log.warn("포트폴리오 {}의 읽기 링크를 만들지 못해 목록에서 뺍니다: {}", portfolio.id, e.javaClass.simpleName)
            null
        }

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
}
