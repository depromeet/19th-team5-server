package com.depromeet.core.global.security

import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.reservation.domain.RoomAuthorizationFacts

/** 공통 접근 규칙. */
enum class AuthorizationRule {
    SELF,
    AUTHENTICATED,
    PUBLIC,
    ADMIN,
    MEMBER,
    RESUME_READ,
    DOCUMENT_VIEWER,
    ROOM_INTERVIEWER,
    ROOM_JOIN,
    INTERVIEWEE_TO_INTERVIEWER,
    EVALUATION_SUBMIT,
}

/**
 * 권한 키와 적용할 공통 규칙. docs/design/authz.md 권한 표에서 검사 칸에 core가 있는 행만 둔다.
 * realtime이 검사하거나 검사 위치가 미정인 행은 넣지 않는다.
 */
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
    RESUME_LIST("resume:list", AuthorizationRule.DOCUMENT_VIEWER),
    ROOM_LIST("room:list", AuthorizationRule.AUTHENTICATED),
    ROOM_READ("room:read", AuthorizationRule.AUTHENTICATED),
    ROOM_CREATE("room:create", AuthorizationRule.ADMIN),
    ROOM_CANCEL("room:cancel", AuthorizationRule.ADMIN),
    ROOM_START("room:start", AuthorizationRule.ADMIN),
    ROOM_REQUEST_CREATE("room-request:create", AuthorizationRule.MEMBER),
    ROOM_REQUEST_LIST("room-request:list", AuthorizationRule.ADMIN),
    ROOM_REQUEST_REVIEW("room-request:review", AuthorizationRule.ADMIN),
    RESERVATION_CREATE("reservation:create", AuthorizationRule.MEMBER),
    RESERVATION_READ("reservation:read", AuthorizationRule.MEMBER),
    RESERVATION_CANCEL("reservation:cancel", AuthorizationRule.MEMBER),
    QUESTION_ARCHIVE("question:archive", AuthorizationRule.MEMBER),
    QUESTION_READ("question:read", AuthorizationRule.ROOM_INTERVIEWER),
    QUESTION_WRITE("question:write", AuthorizationRule.ROOM_INTERVIEWER),
    ROOM_JOIN("room.join", AuthorizationRule.ROOM_JOIN),
    EVALUATION_READ("evaluation:read", AuthorizationRule.ROOM_INTERVIEWER),
    EVALUATION_SUBMIT("evaluation:submit", AuthorizationRule.EVALUATION_SUBMIT),
    LIKE_GIVE("like:give", AuthorizationRule.INTERVIEWEE_TO_INTERVIEWER),
    LIKE_READ("like:read", AuthorizationRule.PUBLIC),
    FEEDBACK_READ("feedback:read", AuthorizationRule.SELF),
    SERVICE_REVIEW_WRITE("service-review:write", AuthorizationRule.MEMBER),
    INTERVIEW_RECORD_READ("interview-record:read", AuthorizationRule.SELF),
    RECORDING_UPLOAD("recording:upload", AuthorizationRule.SELF),
    NOTIFICATION_READ("notification:read", AuthorizationRule.SELF),
    NOTIFICATION_UPDATE("notification:update", AuthorizationRule.SELF),
    LOBBY_CHAT_READ("lobby-chat:read", AuthorizationRule.AUTHENTICATED),
    NOTICE_LIST("notice:list", AuthorizationRule.AUTHENTICATED),
    NOTICE_WRITE("notice:write", AuthorizationRule.ADMIN),
    ADMIN_ROOM_READ("admin-room:read", AuthorizationRule.ADMIN),
    ROOM_COMPENSATE("room:compensate", AuthorizationRule.ADMIN),
    ADMIN_MEMBER_READ("admin-member:read", AuthorizationRule.ADMIN),
    TICKET_ADJUST("ticket:adjust", AuthorizationRule.ADMIN),
    WARNING_CANCEL("warning:cancel", AuthorizationRule.ADMIN),
    RESTRICTION_LIFT("restriction:lift", AuthorizationRule.ADMIN),
    ADMIN_CHAT_READ("admin-chat:read", AuthorizationRule.ADMIN),
    CHAT_DELETE("chat:delete", AuthorizationRule.ADMIN),
    AUDIT_LOG_READ("audit-log:read", AuthorizationRule.ADMIN),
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
