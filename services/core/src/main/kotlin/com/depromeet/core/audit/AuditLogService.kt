package com.depromeet.core.audit

import com.depromeet.core.global.web.Page
import com.depromeet.core.global.web.PageToken
import com.depromeet.core.global.web.startInKorea
import com.depromeet.core.member.domain.MemberRef
import com.depromeet.core.member.domain.MemberStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import tools.jackson.databind.json.JsonMapper
import tools.jackson.module.kotlin.readValue
import java.sql.ResultSet
import java.sql.Timestamp
import java.time.Instant
import java.time.LocalDate
import java.util.UUID

/** 감사 로그 조회 조건. null이면 거르지 않는다 */
data class AuditLogFilter(
    val from: LocalDate? = null,
    val to: LocalDate? = null,
    val adminId: Long? = null,
    val action: AuditAction? = null,
    val memberId: Long? = null,
)

/**
 * 운영자 작업의 감사 로그 (docs/design/admin.md 「감사 로그」, ADR-0064).
 * 쓰기는 모두 작업의 트랜잭션 안에서 한다. 로그를 남기지 못하면 작업도 되돌아간다.
 */
@Service
class AuditLogService(
    private val jdbc: JdbcClient,
    private val jsonMapper: JsonMapper,
) {
    /** 다른 트랜잭션이 같은 `requestId`를 먼저 저장했으면 409로 작업을 되돌린다 */
    @Transactional(propagation = Propagation.MANDATORY)
    fun record(
        entry: AuditEntry,
        now: Instant,
    ) {
        val inserted =
            jdbc
                .sql(
                    """
                    INSERT INTO audit_log (admin_id, action, member_id, room_id, notice_id, notice_title, chat_message_id, chat_sent_at,
                        reason, changes, request_id, created_at)
                    VALUES (:adminId, :action, :memberId, :roomId, :noticeId, :noticeTitle, :chatMessageId, :chatSentAt,
                        :reason, CAST(:changes AS JSONB), :requestId, :now)
                    ON CONFLICT (request_id) DO NOTHING
                    """,
                ).param("adminId", entry.adminId)
                .param("action", entry.action.name)
                .param("memberId", entry.memberId)
                .param("roomId", entry.roomId)
                .param("noticeId", entry.noticeId)
                .param("noticeTitle", entry.noticeTitle)
                .param("chatMessageId", entry.chatMessageId)
                .param("chatSentAt", entry.chatSentAt?.let(Timestamp::from))
                .param("reason", entry.reason)
                .param("changes", jsonMapper.writeValueAsString(entry.changes))
                .param("requestId", entry.requestId)
                .param("now", Timestamp.from(now))
                .update()
        if (inserted == 0) throw requestIdReused()
    }

    /**
     * 같은 요청을 이미 처리했으면 true, 처음이면 false. 같은 `requestId`인데 내용이 다르면 409다.
     * 대상 회원 행을 잠근 뒤 부른다. 그래야 같은 요청이 동시에 와도 뒤의 것이 앞의 로그를 본다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun isReplay(
        requestId: UUID,
        adminId: Long,
        action: AuditAction,
        memberId: Long,
        reason: String,
        ticketAmount: Int? = null,
    ): Boolean {
        val sameContent =
            jdbc
                .sql("SELECT admin_id, action, member_id, reason, changes FROM audit_log WHERE request_id = :requestId")
                .param("requestId", requestId)
                .query { rs, _ ->
                    rs.getLong("admin_id") == adminId && rs.getString("action") == action.name && rs.getLong("member_id") == memberId &&
                        rs.getString("reason") == reason && (ticketAmount == null || ticketAmountOf(changesOf(rs)) == ticketAmount)
                }.optional()
                .orElse(null) ?: return false
        if (!sameContent) throw requestIdReused()
        return true
    }

    /** 탈퇴 트랜잭션 안에서 부른다. 사유는 자유 입력이라 개인정보가 들어갈 수 있다 (MEM-13) */
    @Transactional(propagation = Propagation.MANDATORY)
    fun clearReasonsOf(memberId: Long) {
        jdbc.sql("UPDATE audit_log SET reason = NULL WHERE member_id = :memberId").param("memberId", memberId).update()
    }

    fun countOf(memberId: Long): Int =
        jdbc
            .sql("SELECT count(*) FROM audit_log WHERE member_id = :memberId")
            .param("memberId", memberId)
            .query(Int::class.java)
            .single()

    /** 장애 보상을 한 방만 담는다. 참가자마다 한 건이지만 시각과 운영자는 같다 */
    fun compensationsOf(roomIds: Collection<Long>): Map<Long, RoomCompensation> {
        if (roomIds.isEmpty()) return emptyMap()
        return jdbc
            .sql(
                """
                SELECT DISTINCT ON (a.room_id) a.room_id, a.created_at, a.admin_id, d.status AS admin_status, d.nickname AS admin_nickname
                FROM audit_log a JOIN member d ON d.id = a.admin_id
                WHERE a.room_id IN (:roomIds) AND a.action = 'OUTAGE_COMPENSATE'
                """,
            ).param("roomIds", roomIds)
            .query { rs, _ -> rs.getLong("room_id") to RoomCompensation(rs.instant("created_at"), rs.member("admin")) }
            .list()
            .toMap()
    }

    /** 최신순 */
    fun search(
        filter: AuditLogFilter,
        pageToken: String?,
    ): Page<AuditLog> {
        val after = PageToken.decode(pageToken)
        val conditions =
            listOfNotNull(
                filter.from?.let { "a.created_at >= :from" to ("from" to Timestamp.from(it.startInKorea())) },
                filter.to?.let { "a.created_at < :to" to ("to" to Timestamp.from(it.plusDays(1).startInKorea())) },
                filter.adminId?.let { "a.admin_id = :adminId" to ("adminId" to it) },
                filter.action?.let { "a.action = :action" to ("action" to it.name) },
                filter.memberId?.let { "a.member_id = :memberId" to ("memberId" to it) },
            )
        val rows =
            jdbc
                .sql(
                    """
                    SELECT a.*, d.status AS admin_status, d.nickname AS admin_nickname, m.status AS member_status, m.nickname AS member_nickname,
                        r.title AS room_title, r.starts_at AS room_starts_at
                    FROM audit_log a
                    JOIN member d ON d.id = a.admin_id
                    LEFT JOIN member m ON m.id = a.member_id
                    LEFT JOIN interview_room r ON r.id = a.room_id
                    WHERE (a.created_at, a.id) < (:at, :id) ${conditions.joinToString("") { "AND ${it.first} " }}
                    ORDER BY a.created_at DESC, a.id DESC
                    LIMIT ${Page.FETCH_SIZE}
                    """,
                ).param("at", Timestamp.from(after.at))
                .param("id", after.id)
                .params(conditions.associate { it.second })
                .query { rs, _ -> auditLogOf(rs) }
                .list()
        return Page.of(rows) { PageToken(it.createdAt, it.id) }
    }

    private fun auditLogOf(rs: ResultSet) =
        AuditLog(
            id = rs.getLong("id"),
            createdAt = rs.instant("created_at"),
            admin = rs.member("admin"),
            action = AuditAction.valueOf(rs.getString("action")),
            member = rs.longOrNull("member_id")?.let { rs.member("member") },
            room =
                rs
                    .longOrNull(
                        "room_id",
                    )?.let { AuditedRoom(it, rs.getString("room_title"), rs.getTimestamp("room_starts_at")?.toInstant()) },
            notice = rs.longOrNull("notice_id")?.let { AuditedNotice(it, rs.getString("notice_title")) },
            chatMessage = rs.longOrNull("chat_message_id")?.let { AuditedChatMessage(it, rs.instant("chat_sent_at")) },
            reason = rs.getString("reason"),
            changes = changesOf(rs),
        )

    private fun changesOf(rs: ResultSet): List<AuditChange> = jsonMapper.readValue(rs.getString("changes"))

    private fun ticketAmountOf(changes: List<AuditChange>): Int =
        changes.single { it.field == AuditChange.TICKET_BALANCE }.let { it.after as Int - it.before as Int }

    private fun requestIdReused() = adminActionConflict("이미 다른 작업에 쓴 requestId입니다.")

    private fun ResultSet.instant(column: String): Instant = getTimestamp(column).toInstant()

    private fun ResultSet.longOrNull(column: String): Long? = getLong(column).takeUnless { wasNull() }

    private fun ResultSet.member(prefix: String) =
        MemberRef.of(getLong("${prefix}_id"), MemberStatus.valueOf(getString("${prefix}_status")), getString("${prefix}_nickname"))
}
