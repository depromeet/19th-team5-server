package com.depromeet.core.lobby.service

import com.depromeet.core.audit.AuditAction
import com.depromeet.core.audit.AuditChange
import com.depromeet.core.audit.AuditEntry
import com.depromeet.core.audit.AuditLogService
import com.depromeet.core.audit.AuditReasonPolicy
import com.depromeet.core.audit.adminActionConflict
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.web.Page
import com.depromeet.core.global.web.PageToken
import com.depromeet.core.global.web.startInKorea
import com.depromeet.core.lobby.domain.LobbyChatPolicy
import com.depromeet.core.member.domain.MemberRef
import com.depromeet.core.member.domain.MemberStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.time.LocalDate

/** 채팅 검색 조건. 날짜는 한국 날짜이고 두 날짜를 모두 포함한다. null이면 거르지 않는다 */
data class ChatSearch(
    val from: LocalDate,
    val to: LocalDate,
    /** 작성자 닉네임이나 이메일의 일부 */
    val author: String?,
    val text: String?,
    val deleted: Boolean?,
)

/** 운영자가 보는 메시지 한 건. 삭제한 메시지도 본문을 준다 */
data class AdminChatMessage(
    val messageId: Long,
    val sentAt: Instant,
    val sender: MemberRef,
    /** 탈퇴했으면 null */
    val senderEmail: String?,
    val text: String,
    val deleted: Boolean,
    val replyTarget: AdminChatReplyTarget?,
)

data class AdminChatReplyTarget(
    val messageId: Long,
    val sender: MemberRef,
    val text: String,
    val deleted: Boolean,
)

/** 운영자의 월드 채팅 검색과 삭제 (OPS-06, docs/design/admin.md). 보관 기간이 지난 메시지는 없는 것으로 본다 */
@Service
class AdminChatService(
    private val auditLogService: AuditLogService,
    private val jdbc: JdbcClient,
    private val clock: Clock,
) {
    /** 최신순 */
    fun search(
        search: ChatSearch,
        pageToken: String?,
    ): Page<AdminChatMessage> {
        if (search.from > search.to) throw BusinessException(ErrorCode.INVALID_REQUEST)
        val before = PageToken.decode(pageToken)
        val conditions =
            listOfNotNull(
                search.author?.let {
                    "(strpos(lower(s.nickname), lower(:author)) > 0 OR strpos(s.email, lower(:author)) > 0)" to
                        ("author" to it)
                },
                search.text?.let { "strpos(lower(c.text), lower(:text)) > 0" to ("text" to it) },
                search.deleted?.let { "(c.deleted_at IS NOT NULL) = :deleted" to ("deleted" to it) },
            )
        val rows =
            jdbc
                .sql(
                    """
                    SELECT c.id, c.created_at, c.text, c.deleted_at, s.id AS sender_id, s.status AS sender_status, s.nickname AS sender_nickname,
                        s.email AS sender_email, t.id AS target_id, t.text AS target_text, t.deleted_at AS target_deleted_at,
                        ts.id AS target_sender_id, ts.status AS target_sender_status, ts.nickname AS target_sender_nickname
                    FROM lobby_chat_message c
                    JOIN member s ON s.id = c.sender_member_id
                    LEFT JOIN lobby_chat_message t ON t.id = c.reply_target_message_id AND t.created_at >= :cutoff
                    LEFT JOIN member ts ON ts.id = t.sender_member_id
                    WHERE c.created_at >= :cutoff AND c.created_at >= :from AND c.created_at < :to AND (c.created_at, c.id) < (:at, :id)
                        ${conditions.joinToString("") { "AND ${it.first} " }}
                    ORDER BY c.created_at DESC, c.id DESC
                    LIMIT ${Page.FETCH_SIZE}
                    """,
                ).param("cutoff", Timestamp.from(cutoff()))
                .param("from", Timestamp.from(search.from.startInKorea()))
                .param("to", Timestamp.from(search.to.plusDays(1).startInKorea()))
                .param("at", Timestamp.from(before.at))
                .param("id", before.id)
                .params(conditions.associate { it.second })
                .query { rs, _ -> messageOf(rs) }
                .list()
        return Page.of(rows) { PageToken(it.sentAt, it.messageId) }
    }

    /**
     * 작성자 회원 행을 먼저 `FOR SHARE`로 잠근다 (ADR-0035와 같다). 잠그지 않으면 탈퇴가 사유를 지운 직후에 새 사유가 들어가 계속 남는다.
     * 이미 탈퇴한 작성자면 [reason]을 저장하지 않는다 (OPS-07).
     */
    @Transactional
    fun delete(
        adminId: Long,
        messageId: Long,
        reason: String?,
    ) {
        val (senderId, sentAt) =
            jdbc
                .sql("SELECT sender_member_id, created_at FROM lobby_chat_message WHERE id = :id AND created_at >= :cutoff")
                .param("id", messageId)
                .param("cutoff", Timestamp.from(cutoff()))
                .query { rs, _ -> rs.getLong("sender_member_id") to rs.getTimestamp("created_at").toInstant() }
                .optional()
                .orElseThrow { BusinessException(ErrorCode.NOT_FOUND) }
        val senderStatus =
            jdbc
                .sql("SELECT status FROM member WHERE id = :id FOR SHARE")
                .param("id", senderId)
                .query(String::class.java)
                .single()
        val withdrawn = senderStatus == MemberStatus.WITHDRAWN.name
        if (!withdrawn) AuditReasonPolicy.requireValid(reason ?: throw BusinessException(ErrorCode.INVALID_REQUEST))

        val now = clock.instant()
        val deleted =
            jdbc
                .sql("UPDATE lobby_chat_message SET deleted_at = :now WHERE id = :id AND deleted_at IS NULL")
                .param("now", Timestamp.from(now))
                .param("id", messageId)
                .update()
        if (deleted == 0) throw adminActionConflict("이미 삭제된 메시지입니다.")
        auditLogService.record(
            AuditEntry(
                adminId,
                AuditAction.CHAT_DELETE,
                listOf(AuditChange("deleted", before = false, after = true)),
                reason.takeUnless { withdrawn },
                memberId = senderId,
                chatMessageId = messageId,
                chatSentAt = sentAt,
            ),
            now,
        )
    }

    private fun cutoff(): Instant = clock.instant() - LobbyChatPolicy.RETENTION

    private fun messageOf(rs: ResultSet): AdminChatMessage {
        val targetId = rs.getLong("target_id").takeUnless { rs.wasNull() }
        return AdminChatMessage(
            messageId = rs.getLong("id"),
            sentAt = rs.getTimestamp("created_at").toInstant(),
            sender = rs.member("sender"),
            senderEmail = rs.getString("sender_email"),
            text = rs.getString("text"),
            deleted = rs.getTimestamp("deleted_at") != null,
            replyTarget =
                targetId?.let {
                    AdminChatReplyTarget(
                        it,
                        rs.member("target_sender"),
                        rs.getString("target_text"),
                        rs.getTimestamp("target_deleted_at") != null,
                    )
                },
        )
    }

    private fun ResultSet.member(prefix: String) =
        MemberRef.of(getLong("${prefix}_id"), MemberStatus.valueOf(getString("${prefix}_status")), getString("${prefix}_nickname"))
}
