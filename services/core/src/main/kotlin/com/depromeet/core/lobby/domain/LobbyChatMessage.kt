package com.depromeet.core.lobby.domain

import com.depromeet.core.global.text.VisibleText
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.domain.MemberStatus
import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Duration
import java.time.Instant
import java.util.UUID

/**
 * 3D 로비 전체 통합 월드 채팅 메시지 한 건 (docs/design/lobby.md, 정책 LOB-04 ~ LOB-07, MEM-13).
 * 발신자 닉네임은 중복 저장하지 않고 `member` 조인으로 읽으며, 탈퇴 회원은 `"탈퇴한 사용자"`로 표시한다.
 */
@Entity
@Table(name = "lobby_chat_message")
class LobbyChatMessage(
    senderMemberId: Long,
    text: String,
    replyTargetMessageId: Long?,
    requestId: UUID,
    now: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false, updatable = false)
    var senderMemberId: Long = senderMemberId
        protected set

    @Column(nullable = false, updatable = false)
    var text: String = text
        protected set

    @Column
    var replyTargetMessageId: Long? = replyTargetMessageId
        protected set

    @Column(nullable = false, updatable = false, unique = true)
    var requestId: UUID = requestId
        protected set

    @Column(nullable = false, updatable = false)
    var createdAt: Instant = now
        protected set
}

/** 로비 월드 채팅 규칙 (정책 LOB-05 ~ LOB-07, COM-02, MEM-13) */
object LobbyChatPolicy {
    const val TEXT_MAX = 200
    const val RECENT_LIMIT = 50

    /** 운영자가 지운 원본의 인용문 (LOB-07) */
    const val DELETED_TEXT = "삭제된 메시지"
    val RETENTION: Duration = Duration.ofDays(30)

    /** 1~200 확장 자소 클러스터, 한 줄(제어 문자 불가), 공백만 불가 */
    fun isValidText(raw: String): Boolean =
        raw.isNotBlank() && !VisibleText.hasControlChar(raw, allowNewline = false) && VisibleText.fits(raw, TEXT_MAX)

    /** 탈퇴 회원이거나 닉네임이 없으면 `"탈퇴한 사용자"`를 돌려준다 */
    fun displayNickname(
        status: String?,
        nickname: String?,
    ): String =
        if (status == MemberStatus.WITHDRAWN.name || nickname.isNullOrBlank()) {
            Member.WITHDRAWN_NICKNAME
        } else {
            nickname
        }
}
