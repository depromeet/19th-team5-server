package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.InterviewRoom
import com.depromeet.core.reservation.domain.Reservation
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.RoomStatus
import com.depromeet.core.reservation.domain.TicketTransactionType
import com.depromeet.core.reservation.repository.InterviewRoomRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.resume.service.CoverLetterService
import com.depromeet.core.resume.service.ExperienceService
import com.depromeet.core.resume.service.PortfolioService
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/** 예약과 그 방, 읽은 시각의 방 상태. 응답의 방 `status`는 이 시각으로 계산한 값이다 */
data class ReservationDetail(
    val reservation: Reservation,
    val room: InterviewRoom,
    val roomStatus: RoomStatus,
    /** 역할별 남은 자리. 정원에서 취소되지 않은 예약을 뺀 값이고 0보다 작지 않다 */
    val intervieweeSeatsLeft: Int,
    val interviewerSeatsLeft: Int,
)

/**
 * 예약·내 예약·예약 취소와 면접권 잔액 (docs/design/reservation.md 「예약과 면접권」).
 *
 * - 예약은 회원 행(`FOR NO KEY UPDATE`) → 방 행(`FOR UPDATE`) 순서로 잠근 뒤 판단한다 (ADR-0036)
 * - 예약 취소는 잠그지 않고 조건부 `UPDATE` 하나로 한다. 취소는 자리와 면접권을 늘리기만 한다
 * - `now`는 잠금을 잡은 뒤에 읽는다. 기다리다 깨어난 요청이 잠금 전 시각으로 마감을 통과하면 안 된다
 * - 라우트 권한은 `MEMBER` 역할만 본다. 나머지는 여기서 명세 순서대로 판단해 각자의 에러 코드를 낸다
 * - 액세스 토큰은 탈퇴 뒤에도 만료까지 유효하므로(ADR-0005) 부르는 회원이 탈퇴했는지 먼저 본다 (401)
 */
@Service
class ReservationService(
    private val reservationRepository: ReservationRepository,
    private val roomRepository: InterviewRoomRepository,
    private val memberRepository: MemberRepository,
    private val memberService: MemberService,
    private val experienceService: ExperienceService,
    private val coverLetterService: CoverLetterService,
    private val portfolioService: PortfolioService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    /**
     * 검증 순서(명세): 온보딩 전 409 → 이용 제한 403 → 없는·공개 전 방 404 → 마감 409 `RESERVATION_LOCKED`
     * → 겹침 409 `ALREADY_RESERVED` → 자리 409 `ROOM_FULL` → (면접자) 서류 409 → (면접자) 면접권 409.
     * 여러 조건이 겹쳐도 먼저 나온 하나만 준다.
     * 자유방은 겹침 대신 끝나지 않은 다른 자유방 예약이 있는지 보고, 서류와 면접권은 보지 않는다 (RSV-12).
     */
    fun create(
        memberId: Long,
        roomId: Long,
        role: ReservationRole,
    ): ReservationDetail =
        checkNotNull(
            transaction.execute {
                val member =
                    memberRepository.findByIdForReservation(memberId)?.takeIf { it.status != MemberStatus.WITHDRAWN }
                        ?: throw BusinessException(ErrorCode.INVALID_TOKEN)
                if (member.nickname == null) throw BusinessException(ErrorCode.NOT_ONBOARDED)
                if (member.statusAt(clock.instant()) == MemberStatus.RESTRICTED) throw BusinessException(ErrorCode.MEMBER_RESTRICTED)

                val room = roomRepository.findByIdForUpdate(roomId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
                val now = clock.instant()
                if (!room.isOpenedAt(now)) throw BusinessException(ErrorCode.NOT_FOUND)
                val roomStatus = room.status(now)
                if (roomStatus != RoomStatus.OPEN) throw BusinessException(ErrorCode.RESERVATION_LOCKED)

                val overlapping =
                    room.startsAt?.let {
                        reservationRepository.existsOverlapping(memberId, it - RoomStatus.SLOT_LENGTH, it + RoomStatus.SLOT_LENGTH)
                    } ?: reservationRepository.existsUnfinishedOnDemand(memberId, now - RoomStatus.INTERVIEW_LENGTH)
                if (overlapping) throw BusinessException(ErrorCode.ALREADY_RESERVED)
                if (reservationRepository.countTaken(roomId, role.name) >= room.seatsOf(role)) {
                    throw BusinessException(ErrorCode.ROOM_FULL)
                }
                val usesTicket = role == ReservationRole.INTERVIEWEE && !room.isOnDemand
                if (usesTicket) {
                    if (!experienceService.hasAny(memberId) && !coverLetterService.hasAny(memberId) && !portfolioService.hasAny(memberId)) {
                        throw BusinessException(
                            ErrorCode.PROFILE_INCOMPLETE,
                            properties = mapOf(REQUIRED_ONE_OF to REQUIRED_DOCUMENTS),
                        )
                    }
                    if (reservationRepository.ticketBalance(memberId) < 1) throw BusinessException(ErrorCode.NOT_ENOUGH_TICKETS)
                }

                val reservation = reservationRepository.save(Reservation(roomId, memberId, role, now))
                if (usesTicket) {
                    reservationRepository.addTicketTransaction(
                        memberId,
                        TicketTransactionType.RESERVE.name,
                        -1,
                        checkNotNull(reservation.id),
                        now,
                    )
                }
                detailOf(reservation, room, roomStatus) { reservationRepository.countTaken(roomId, it.name) }
            },
        )

    /** 내 예약. 방 시작 시각(자유방은 만든 시각) 순, 같으면 예약 id 순. [status]가 없으면 모든 상태 */
    fun list(
        memberId: Long,
        status: ReservationStatus?,
    ): List<ReservationDetail> {
        memberService.getActive(memberId)
        val now = clock.instant()
        val found = reservationRepository.findAllWithRoom(memberId, status?.let { listOf(it) } ?: ReservationStatus.entries)
        if (found.isEmpty()) return emptyList()
        val taken =
            roomRepository
                .seatCounts(found.map { checkNotNull(it.room.id) }.distinct())
                .associate { (it.roomId to it.role) to it.taken }
        return found
            .map { f -> detailOf(f.reservation, f.room, f.room.status(now)) { taken[checkNotNull(f.room.id) to it.name] ?: 0L } }
            .sortedWith(compareBy({ it.room.waitingRoomOpensAt }, { it.reservation.id }))
    }

    /** 남의 예약과 없는 예약은 같은 404 */
    fun detail(
        memberId: Long,
        reservationId: Long,
    ): ReservationDetail {
        memberService.getActive(memberId)
        val now = clock.instant()
        val found = reservationRepository.findWithRoom(reservationId, memberId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        return detailOf(found.reservation, found.room, found.room.status(now)) {
            reservationRepository.countTaken(checkNotNull(found.room.id), it.name)
        }
    }

    /**
     * 취소. 이미 취소된 예약은 아무것도 하지 않고 성공한다(운영자가 방을 먼저 취소한 경우 포함).
     * 시작 1시간 전 정각부터와 `RESERVED`가 아닌 예약은 409 `RESERVATION_LOCKED`다.
     * 자유방은 운영자가 시작하기 전까지 출석한 예약도 취소할 수 있다.
     * 면접자 예약이면 `CANCELED`가 되는 것과 함께 면접권 1장의 환불 내역이 남는다 (ADR-0063).
     */
    fun cancel(
        memberId: Long,
        reservationId: Long,
    ) {
        memberService.getActive(memberId)
        transaction.executeWithoutResult {
            val reservation =
                reservationRepository.findByIdAndMemberId(reservationId, memberId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
            if (reservation.status == ReservationStatus.CANCELED) return@executeWithoutResult
            // 방 행을 잠근 뒤 시각을 읽는다. 마감 뒤 인원 검사(RoomCapacityService)가 같은 잠금을 쓰므로,
            // 검사가 인원을 센 뒤에 커밋되는 취소가 없다. 잠금을 못 얻어 늦어진 취소는 마감 뒤이므로 409가 된다 (ADR-0049)
            val room = roomRepository.findByIdForUpdate(reservation.roomId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
            val now = clock.instant()
            if (room.isOnDemand) {
                if (room.startedAt != null) throw BusinessException(ErrorCode.RESERVATION_LOCKED)
                reservationRepository.cancelOnDemandByMember(checkNotNull(reservation.id), now)
                return@executeWithoutResult
            }
            val locked = now >= room.startsAt!! - RoomStatus.LOCK_BEFORE_START || reservation.status != ReservationStatus.RESERVED
            if (locked) throw BusinessException(ErrorCode.RESERVATION_LOCKED)
            // 0행이면 위 확인 뒤에 운영자가 방을 취소한 것이다. 이미 취소된 것이므로 성공이다
            reservationRepository.cancelByMember(checkNotNull(reservation.id), now)
        }
    }

    /** 가입 면접권 2장 (TKT-01). 회원을 저장한 트랜잭션에서 부른다 */
    fun grantSignupTickets(memberId: Long) {
        reservationRepository.addTicketTransaction(memberId, TicketTransactionType.SIGNUP.name, 2, null, clock.instant())
    }

    /** `GET /members/me`의 `ticketBalance` */
    fun ticketBalance(memberId: Long): Int = reservationRepository.ticketBalance(memberId).toInt()

    private fun detailOf(
        reservation: Reservation,
        room: InterviewRoom,
        roomStatus: RoomStatus,
        taken: (ReservationRole) -> Long,
    ): ReservationDetail {
        fun left(role: ReservationRole) = maxOf(0, room.seatsOf(role) - taken(role).toInt())
        return ReservationDetail(reservation, room, roomStatus, left(ReservationRole.INTERVIEWEE), left(ReservationRole.INTERVIEWER))
    }

    private companion object {
        const val REQUIRED_ONE_OF = "requiredOneOf"

        /** 포트폴리오는 업로드를 완료한 것만 서류로 센다. 업로드 중(`PENDING`)은 세지 않는다 */
        val REQUIRED_DOCUMENTS = listOf("EXPERIENCE", "COVER_LETTER", "PORTFOLIO")
    }
}
