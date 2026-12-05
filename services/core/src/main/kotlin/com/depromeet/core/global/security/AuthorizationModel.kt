package com.depromeet.core.global.security

import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.reservation.domain.ReservationCreationFacts
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.RoomAuthorizationFacts
import java.time.Instant

/** 공통 접근 규칙. */
enum class AuthorizationRule {
    SELF,
    AUTHENTICATED,
    PUBLIC,
    ADMIN,
    MEMBER,
    RESUME_READ,
    RESERVATION_CREATE,
    RESERVATION_CANCEL,
    ROOM_INTERVIEWER,
    ROOM_INTERVIEWEE,
    ROOM_PARTICIPANT,
    ROOM_JOIN,
    INTERVIEWER_TO_INTERVIEWEE,
    INTERVIEWEE_TO_INTERVIEWER,
    EVALUATION_SUBMIT,
}

/** 권한 키와 적용할 공통 규칙. */
enum class Permission(
    val key: String,
    val rule: AuthorizationRule,
) {
    MEMBER_READ("member:read", AuthorizationRule.SELF),
    PROFILE_COMPLETE("profile:complete", AuthorizationRule.SELF),
    PROFILE_UPDATE("profile:update", AuthorizationRule.SELF),
    PASSWORD_CHANGE("password:change", AuthorizationRule.SELF),
    MEMBER_WITHDRAW("member:withdraw", AuthorizationRule.SELF),
    SESSION_WS_TICKET("session:ws-ticket", AuthorizationRule.AUTHENTICATED),
    RESUME_WRITE("resume:write", AuthorizationRule.SELF),
    RESUME_READ("resume:read", AuthorizationRule.RESUME_READ),
    ROOM_LIST("room:list", AuthorizationRule.PUBLIC),
    ROOM_READ("room:read", AuthorizationRule.PUBLIC),
    ROOM_CREATE("room:create", AuthorizationRule.ADMIN),
    ROOM_CANCEL("room:cancel", AuthorizationRule.ADMIN),
    ROOM_REQUEST_CREATE("room-request:create", AuthorizationRule.MEMBER),
    ROOM_REQUEST_LIST("room-request:list", AuthorizationRule.ADMIN),
    RESERVATION_CREATE("reservation:create", AuthorizationRule.RESERVATION_CREATE),
    RESERVATION_READ("reservation:read", AuthorizationRule.SELF),
    RESERVATION_CANCEL("reservation:cancel", AuthorizationRule.RESERVATION_CANCEL),
    QUESTION_WRITE("question:write", AuthorizationRule.ROOM_INTERVIEWER),
    ROOM_JOIN("room.join", AuthorizationRule.ROOM_JOIN),
    ROOM_SET_READY("room.setReady", AuthorizationRule.ROOM_PARTICIPANT),
    RECORDING_CHOOSE("recording:choose", AuthorizationRule.ROOM_PARTICIPANT),
    INTERVIEW_SIT("interview.sit", AuthorizationRule.ROOM_INTERVIEWEE),
    INTERVIEW_ASK_QUESTION("interview.askQuestion", AuthorizationRule.INTERVIEWER_TO_INTERVIEWEE),
    ROOM_LEAVE("room.leave", AuthorizationRule.ROOM_PARTICIPANT),
    EVALUATION_SUBMIT("evaluation:submit", AuthorizationRule.EVALUATION_SUBMIT),
    LIKE_GIVE("like:give", AuthorizationRule.INTERVIEWEE_TO_INTERVIEWER),
    LIKE_READ("like:read", AuthorizationRule.PUBLIC),
    FEEDBACK_READ("feedback:read", AuthorizationRule.SELF),
    INTERVIEW_RECORD_READ("interview-record:read", AuthorizationRule.SELF),
    CHAT_SEND("chat:send", AuthorizationRule.MEMBER),
    CHAT_REPORT("chat:report", AuthorizationRule.MEMBER),
    NOTICE_WRITE("notice:write", AuthorizationRule.ADMIN),
    NOTIFICATION_READ("notification:read", AuthorizationRule.SELF),
}

/** 권한 판단 대상. 권한마다 필요한 정보를 분리해 잘못된 조합을 줄인다. */
sealed interface AuthorizationResource {
    data object None : AuthorizationResource

    data class Owned(
        val ownerId: Long,
    ) : AuthorizationResource

    data class Resume(
        val ownerId: Long,
        val room: RoomAuthorizationFacts? = null,
        val targetMemberId: Long? = null,
    ) : AuthorizationResource

    data class Reservation(
        val ownerId: Long,
        val startsAt: Instant,
    ) : AuthorizationResource

    data class ReservationCreation(
        val facts: ReservationCreationFacts,
    ) : AuthorizationResource

    data class Room(
        val facts: RoomAuthorizationFacts,
    ) : AuthorizationResource

    data class RoomAction(
        val facts: RoomAuthorizationFacts,
        val targetMemberId: Long? = null,
    ) : AuthorizationResource
}

/** 주체와 서버에서 조회한 자원 사실을 담는다. 이 값은 요청 본문으로 직접 만들지 않는다. */
data class AuthorizationContext(
    val subjectId: Long?,
    val memberRoles: Set<MemberRole> = emptySet(),
    val resource: AuthorizationResource = AuthorizationResource.None,
)
