package com.depromeet.core.audit

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.text.VisibleText
import com.depromeet.core.member.domain.MemberRef
import io.swagger.v3.oas.annotations.media.Schema
import jakarta.validation.constraints.NotNull
import java.time.Instant
import java.util.UUID

/** 감사 로그에 남기는 운영자 작업 (정책 OPS-07) */
enum class AuditAction {
    ROOM_CANCEL,
    ROOM_CREATE,
    ROOM_START,
    OUTAGE_COMPENSATE,
    TICKET_GRANT,
    TICKET_REVOKE,
    WARNING_CANCEL,
    RESTRICTION_LIFT,
    NOTICE_CREATE,
    NOTICE_UPDATE,
    NOTICE_DELETE,
    CHAT_DELETE,
}

/** 항목 하나의 전후 값. 새로 만들었으면 [before]가, 지웠으면 [after]가 null이다 */
data class AuditChange(
    val field: String,
    val before: Any?,
    val after: Any?,
) {
    companion object {
        const val TICKET_BALANCE = "ticketBalance"

        /** 바뀐 항목만 남긴다 */
        fun changed(vararg changes: AuditChange): List<AuditChange> = changes.filter { it.before != it.after }
    }
}

/** 저장할 작업 한 건. 이메일, 닉네임, 채팅 본문은 넣지 않는다 (ADR-0064) */
data class AuditEntry(
    val adminId: Long,
    val action: AuditAction,
    val changes: List<AuditChange>,
    /** 대상 회원이 탈퇴하면 지운다 (MEM-13) */
    val reason: String? = null,
    val memberId: Long? = null,
    val roomId: Long? = null,
    val noticeId: Long? = null,
    val noticeTitle: String? = null,
    val chatMessageId: Long? = null,
    val chatSentAt: Instant? = null,
    val requestId: UUID? = null,
)

data class AuditedRoom(
    val id: Long,
    val title: String,
    /** 자유방은 null이다 */
    val startsAt: Instant?,
)

data class AuditedNotice(
    val id: Long,
    val title: String,
)

data class AuditedChatMessage(
    val id: Long,
    val sentAt: Instant,
)

/** 조회한 작업 한 건. 대상이 아닌 칸은 null이다 */
data class AuditLog(
    val id: Long,
    val createdAt: Instant,
    val admin: MemberRef,
    val action: AuditAction,
    val member: MemberRef?,
    val room: AuditedRoom?,
    val notice: AuditedNotice?,
    val chatMessage: AuditedChatMessage?,
    val reason: String?,
    val changes: List<AuditChange>,
)

/** 방의 장애 보상 시각과 운영자 */
data class RoomCompensation(
    val at: Instant,
    val admin: MemberRef,
)

/** 작업 사유 입력 규칙 (COM-02). 길이는 개발 임시값이다 */
object AuditReasonPolicy {
    const val MAX = 200

    fun requireValid(raw: String) {
        val valid = raw.isNotBlank() && !VisibleText.hasControlChar(raw, allowNewline = true) && VisibleText.fits(raw, MAX)
        if (!valid) throw BusinessException(ErrorCode.INVALID_REQUEST)
    }
}

/** 지금 상태에서 할 수 없는 운영자 작업. 이유는 [detail]로만 구분한다 */
fun adminActionConflict(detail: String) = BusinessException(ErrorCode.ADMIN_ACTION_CONFLICT, detail)

/** 사유만 받는 운영자 작업의 본문 */
data class ReasonRequest(
    @field:NotNull
    @field:Schema(description = "작업 사유. 보이는 글자 1~200자, 줄바꿈 허용. 회원에게 보이지 않는다", example = "음성 서버 장애로 진행하지 못함")
    val reason: String?,
)
