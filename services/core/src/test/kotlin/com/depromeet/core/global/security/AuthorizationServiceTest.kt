package com.depromeet.core.global.security

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.reservation.domain.ReservationCreationFacts
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationRole.INTERVIEWEE
import com.depromeet.core.reservation.domain.ReservationRole.INTERVIEWER
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.domain.ReservationStatus.ATTENDED
import com.depromeet.core.reservation.domain.ReservationStatus.CANCELED
import com.depromeet.core.reservation.domain.ReservationStatus.NO_SHOW
import com.depromeet.core.reservation.domain.ReservationStatus.RESERVED
import com.depromeet.core.reservation.domain.RoomAuthorizationFacts
import com.depromeet.core.reservation.domain.RoomReservationFact
import org.assertj.core.api.Assertions.assertThat
import org.assertj.core.api.Assertions.assertThatCode
import org.junit.jupiter.api.Nested
import org.junit.jupiter.api.Test
import java.time.Clock
import java.time.Duration
import java.time.Instant
import java.time.ZoneOffset

/**
 * 설계: docs/design/authz.md 「권한 표」, 「테스트」.
 * 표의 줄마다 허용 1개와 거부 경계를 둔다. 시각은 방 시작 시각(START) 기준으로 고정한다.
 */
class AuthorizationServiceTest {
    // ---- 공통 규칙 ----

    @Nested
    inner class `본인` {
        @Test
        fun `자원 주인이면 허용`() = allowed(Permission.MEMBER_READ, self(ME))

        @Test
        fun `다른 회원의 자원이면 거부`() =
            denied(Permission.RESERVATION_READ, AuthorizationContext(ME, resource = AuthorizationResource.Owned(OTHER)))

        @Test
        fun `주체가 없으면 거부`() = denied(Permission.MEMBER_READ, AuthorizationContext(null, resource = AuthorizationResource.Owned(ME)))

        @Test
        fun `자원이 없으면 거부`() = denied(Permission.MEMBER_READ, AuthorizationContext(ME))
    }

    @Nested
    inner class `인증된 주체` {
        @Test
        fun `회원 ID가 있으면 허용`() = allowed(Permission.SESSION_WS_TICKET, AuthorizationContext(ME))

        @Test
        fun `주체가 없으면 거부`() = denied(Permission.SESSION_WS_TICKET, AuthorizationContext(null))

        @Test
        fun `0 이하 ID는 거부`() = denied(Permission.SESSION_WS_TICKET, AuthorizationContext(0))
    }

    @Nested
    inner class `계정 역할` {
        @Test
        fun `PUBLIC은 주체 없이도 허용`() = allowed(Permission.LIKE_READ, AuthorizationContext(null))

        @Test
        fun `방 목록과 상세는 로그인한 회원이면 역할과 무관하게 허용 - ADMIN도 본다`() {
            for (permission in listOf(Permission.ROOM_LIST, Permission.ROOM_READ)) {
                allowed(permission, AuthorizationContext(ME))
                allowed(permission, AuthorizationContext(ME, setOf(MemberRole.MEMBER)))
                allowed(permission, AuthorizationContext(ME, setOf(MemberRole.ADMIN)))
            }
        }

        @Test
        fun `방 목록과 상세는 주체가 없으면 거부`() {
            denied(Permission.ROOM_LIST, AuthorizationContext(null))
            denied(Permission.ROOM_READ, AuthorizationContext(null))
        }

        @Test
        fun `ADMIN 권한은 ADMIN 허용`() = allowed(Permission.ROOM_CREATE, AuthorizationContext(ME, setOf(MemberRole.ADMIN)))

        @Test
        fun `ADMIN 권한은 MEMBER 거부`() = denied(Permission.ROOM_CREATE, AuthorizationContext(ME, setOf(MemberRole.MEMBER)))

        @Test
        fun `MEMBER 권한은 MEMBER 허용`() = allowed(Permission.ROOM_REQUEST_CREATE, AuthorizationContext(ME, setOf(MemberRole.MEMBER)))

        @Test
        fun `MEMBER 권한은 역할 없으면 거부`() = denied(Permission.ROOM_REQUEST_CREATE, AuthorizationContext(ME))
    }

    // ---- resume:read: 문서 「테스트」 표의 시나리오 ----

    @Nested
    inner class `자소서 열람` {
        @Test
        fun `본인은 시각과 무관하게 허용`() =
            allowed(Permission.RESUME_READ, resume(viewer = TARGET, room = null), at = START.minus(Duration.ofDays(3)))

        @Test
        fun `같은 방 면접관, 시작 61분 전 거부`() = denied(Permission.RESUME_READ, resume(room = room()), at = START.minusMinutes(61))

        @Test
        fun `같은 방 면접관, 시작 60분 전(경계) 허용`() = allowed(Permission.RESUME_READ, resume(room = room()), at = START.minusMinutes(60))

        @Test
        fun `같은 방 면접관, 시작 59분 전 허용`() = allowed(Permission.RESUME_READ, resume(room = room()), at = START.minusMinutes(59))

        @Test
        fun `같은 방 면접관, 평가 마감 시각(경계) 허용`() = allowed(Permission.RESUME_READ, resume(room = room()), at = EVALUATION_DEADLINE)

        @Test
        fun `같은 방 면접관, 평가 마감 뒤 거부`() = denied(Permission.RESUME_READ, resume(room = room()), at = EVALUATION_DEADLINE.plusSeconds(1))

        @Test
        fun `예약을 취소한 면접관 거부`() =
            denied(Permission.RESUME_READ, resume(room = room(fact(ME, INTERVIEWER, CANCELED))), at = START.minusMinutes(30))

        @Test
        fun `면접관 예약을 취소하고 같은 방에 면접자로 다시 예약한 회원 거부`() =
            denied(
                Permission.RESUME_READ,
                resume(room = room(fact(ME, INTERVIEWER, CANCELED), fact(ME, INTERVIEWEE, RESERVED))),
                at = START.minusMinutes(30),
            )

        @Test
        fun `다른 방 면접관 거부`() =
            denied(
                Permission.RESUME_READ,
                resume(room = room(fact(ME, INTERVIEWER, RESERVED, roomId = OTHER_ROOM))),
                at = START.minusMinutes(30),
            )

        @Test
        fun `노쇼 처리된 면접관 거부`() =
            denied(Permission.RESUME_READ, resume(room = room(fact(ME, INTERVIEWER, NO_SHOW))), at = START.minusMinutes(30))

        @Test
        fun `탈퇴한 면접관 거부`() =
            denied(
                Permission.RESUME_READ,
                resume(room = room(fact(ME, INTERVIEWER, RESERVED, memberStatus = MemberStatus.WITHDRAWN))),
                at = START.minusMinutes(30),
            )

        @Test
        fun `대상이 그 방 면접자가 아니면 거부`() =
            denied(
                Permission.RESUME_READ,
                resume(room = room(fact(ME, INTERVIEWER), fact(TARGET, INTERVIEWER))),
                at = START.minusMinutes(30),
            )

        @Test
        fun `참가 상태 ATTENDED 면접관 허용`() =
            allowed(Permission.RESUME_READ, resume(room = room(fact(ME, INTERVIEWER, ATTENDED))), at = START.plusMinutes(10))

        @Test
        fun `자소서가 아닌 자원으로 부르면 거부`() = denied(Permission.RESUME_READ, AuthorizationContext(ME, resource = AuthorizationResource.Owned(ME)))
    }

    // ---- 예약 ----

    @Nested
    inner class `예약 생성` {
        @Test
        fun `조건을 모두 갖추고 시작 60분 전(경계) 허용`() = allowed(Permission.RESERVATION_CREATE, creation(), at = START.minusMinutes(60))

        @Test
        fun `시작 59분 전 거부`() = denied(Permission.RESERVATION_CREATE, creation(), at = START.minusMinutes(59))

        @Test
        fun `이용 제한 회원 거부`() = denied(Permission.RESERVATION_CREATE, creation(status = MemberStatus.RESTRICTED), at = BOOKABLE)

        @Test
        fun `온보딩 전 거부`() = denied(Permission.RESERVATION_CREATE, creation(onboarded = false), at = BOOKABLE)

        @Test
        fun `서류가 하나도 없는 면접자 거부`() = denied(Permission.RESERVATION_CREATE, creation(role = INTERVIEWEE, hasProfile = false), at = BOOKABLE)

        @Test
        fun `서류가 없어도 면접관은 허용`() = allowed(Permission.RESERVATION_CREATE, creation(role = INTERVIEWER, hasProfile = false), at = BOOKABLE)

        @Test
        fun `사실의 회원과 주체가 다르면 거부`() = denied(Permission.RESERVATION_CREATE, creation(memberId = OTHER), at = BOOKABLE)

        @Test
        fun `MEMBER 역할이 없으면 거부`() = denied(Permission.RESERVATION_CREATE, creation(roles = emptySet()), at = BOOKABLE)
    }

    @Nested
    inner class `예약 취소` {
        @Test
        fun `본인, 시작 61분 전 허용`() = allowed(Permission.RESERVATION_CANCEL, reservation(ME), at = START.minusMinutes(61))

        @Test
        fun `본인, 시작 60분 전(경계) 거부`() = denied(Permission.RESERVATION_CANCEL, reservation(ME), at = START.minusMinutes(60))

        @Test
        fun `남의 예약 거부`() = denied(Permission.RESERVATION_CANCEL, reservation(OTHER), at = START.minusMinutes(61))
    }

    // ---- 방 ----

    @Nested
    inner class `질문 작성` {
        @Test
        fun `같은 방 면접관 허용`() = allowed(Permission.QUESTION_WRITE, roomCtx(room()))

        @Test
        fun `같은 방 면접자 거부`() = denied(Permission.QUESTION_WRITE, roomCtx(room(fact(ME, INTERVIEWEE))))

        @Test
        fun `취소한 면접관 거부`() = denied(Permission.QUESTION_WRITE, roomCtx(room(fact(ME, INTERVIEWER, CANCELED))))
    }

    @Nested
    inner class `방 입장` {
        @Test
        fun `참가자, 시작 15분 전(경계) 허용`() = allowed(Permission.ROOM_JOIN, roomCtx(room()), at = START.minusMinutes(15))

        @Test
        fun `참가자, 시작 15분 1초 전 거부`() = denied(Permission.ROOM_JOIN, roomCtx(room()), at = START.minusMinutes(15).minusSeconds(1))

        @Test
        fun `참가자, 면접 종료 시각(경계) 허용`() = allowed(Permission.ROOM_JOIN, roomCtx(room()), at = INTERVIEW_ENDS_AT)

        @Test
        fun `참가자, 면접 종료 뒤 거부`() = denied(Permission.ROOM_JOIN, roomCtx(room()), at = INTERVIEW_ENDS_AT.plusSeconds(1))

        @Test
        fun `예약이 없는 회원 거부`() = denied(Permission.ROOM_JOIN, roomCtx(room(fact(OTHER, INTERVIEWER))), at = START)
    }

    @Nested
    inner class `평가표 제출` {
        @Test
        fun `면접 종료 시각(경계) 허용`() = allowed(Permission.EVALUATION_SUBMIT, action(room()), at = INTERVIEW_ENDS_AT)

        @Test
        fun `면접 종료 전 거부`() = denied(Permission.EVALUATION_SUBMIT, action(room()), at = INTERVIEW_ENDS_AT.minusSeconds(1))

        @Test
        fun `평가 마감(경계) 허용`() = allowed(Permission.EVALUATION_SUBMIT, action(room()), at = EVALUATION_DEADLINE)

        @Test
        fun `평가 마감 뒤 거부`() = denied(Permission.EVALUATION_SUBMIT, action(room()), at = EVALUATION_DEADLINE.plusSeconds(1))

        @Test
        fun `대상이 면접관이면 거부`() =
            denied(Permission.EVALUATION_SUBMIT, action(room(fact(ME, INTERVIEWER), fact(TARGET, INTERVIEWER))), at = INTERVIEW_ENDS_AT)

        @Test
        fun `면접자가 제출하면 거부`() =
            denied(Permission.EVALUATION_SUBMIT, action(room(fact(ME, INTERVIEWEE), fact(TARGET, INTERVIEWEE))), at = INTERVIEW_ENDS_AT)
    }

    @Nested
    inner class `좋아요` {
        @Test
        fun `면접자가 같은 방 면접관에게 허용`() = allowed(Permission.LIKE_GIVE, action(room(fact(ME, INTERVIEWEE), fact(TARGET, INTERVIEWER))))

        @Test
        fun `면접자가 다른 면접자에게 거부`() = denied(Permission.LIKE_GIVE, action(room(fact(ME, INTERVIEWEE), fact(TARGET, INTERVIEWEE))))

        @Test
        fun `면접관이 면접관에게 거부`() = denied(Permission.LIKE_GIVE, action(room(fact(ME, INTERVIEWER), fact(TARGET, INTERVIEWER))))

        @Test
        fun `대상이 없으면 거부`() = denied(Permission.LIKE_GIVE, roomCtx(room(fact(ME, INTERVIEWEE), fact(TARGET, INTERVIEWER))))
    }

    @Test
    fun `모든 권한 키는 겹치지 않는다`() {
        val keys = Permission.entries.map { it.key }
        assertThat(keys).doesNotHaveDuplicates()
    }

    // ---- 도우미 ----

    private fun allowed(
        permission: Permission,
        context: AuthorizationContext,
        at: Instant = START.minusMinutes(30),
    ) {
        assertThatCode { service(at).check(permission, context) }.doesNotThrowAnyException()
    }

    private fun denied(
        permission: Permission,
        context: AuthorizationContext,
        at: Instant = START.minusMinutes(30),
    ) {
        val thrown = runCatching { service(at).check(permission, context) }.exceptionOrNull()
        assertThat(thrown).isInstanceOf(BusinessException::class.java)
        assertThat((thrown as BusinessException).errorCode).isEqualTo(ErrorCode.FORBIDDEN)
    }

    private fun service(now: Instant) = AuthorizationService(Clock.fixed(now, ZoneOffset.UTC))

    private fun self(id: Long) = AuthorizationContext(id, resource = AuthorizationResource.Owned(id))

    private fun fact(
        memberId: Long,
        role: ReservationRole,
        status: ReservationStatus = RESERVED,
        roomId: Long = ROOM,
        memberStatus: MemberStatus = MemberStatus.ACTIVE,
    ) = RoomReservationFact(roomId, memberId, role, status, memberStatus)

    /** 기본: 나는 면접관, TARGET은 면접자 */
    private fun room(vararg facts: RoomReservationFact = arrayOf(fact(ME, INTERVIEWER), fact(TARGET, INTERVIEWEE))) =
        RoomAuthorizationFacts(ROOM, facts.toList(), START, INTERVIEW_ENDS_AT, EVALUATION_DEADLINE)

    private fun withTarget(room: RoomAuthorizationFacts) =
        if (room.reservations.any { it.memberId == TARGET }) {
            room
        } else {
            room.copy(
                reservations =
                    room.reservations + fact(TARGET, INTERVIEWEE),
            )
        }

    private fun resume(
        viewer: Long = ME,
        room: RoomAuthorizationFacts?,
    ) = AuthorizationContext(
        viewer,
        resource = AuthorizationResource.Resume(ownerId = TARGET, room = room?.let(::withTarget), targetMemberId = TARGET),
    )

    private fun roomCtx(room: RoomAuthorizationFacts) = AuthorizationContext(ME, resource = AuthorizationResource.Room(room))

    private fun action(room: RoomAuthorizationFacts) =
        AuthorizationContext(ME, resource = AuthorizationResource.RoomAction(room, targetMemberId = TARGET))

    private fun reservation(ownerId: Long) = AuthorizationContext(ME, resource = AuthorizationResource.Reservation(ownerId, START))

    private fun creation(
        memberId: Long = ME,
        roles: Set<MemberRole> = setOf(MemberRole.MEMBER),
        status: MemberStatus = MemberStatus.ACTIVE,
        onboarded: Boolean = true,
        role: ReservationRole = INTERVIEWEE,
        hasProfile: Boolean = true,
    ) = AuthorizationContext(
        ME,
        roles,
        AuthorizationResource.ReservationCreation(ReservationCreationFacts(memberId, status, onboarded, START, role, hasProfile)),
    )

    private fun Instant.minusMinutes(m: Long) = minus(Duration.ofMinutes(m))

    private fun Instant.plusMinutes(m: Long) = plus(Duration.ofMinutes(m))

    private companion object {
        const val ME = 1L
        const val TARGET = 2L
        const val OTHER = 3L
        const val ROOM = 10L
        const val OTHER_ROOM = 11L
        val START: Instant = Instant.parse("2026-12-10T11:00:00Z")
        val INTERVIEW_ENDS_AT: Instant = START.plus(Duration.ofMinutes(30))
        val EVALUATION_DEADLINE: Instant = INTERVIEW_ENDS_AT.plus(Duration.ofMinutes(5))

        /** 예약 마감(시작 1시간 전)보다 앞선 시각. 거부가 시간 조건이 아니라 해당 조건 때문인지 보게 한다 */
        val BOOKABLE: Instant = START.minus(Duration.ofHours(2))
    }
}
