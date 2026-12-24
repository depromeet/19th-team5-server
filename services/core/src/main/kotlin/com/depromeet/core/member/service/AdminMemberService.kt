package com.depromeet.core.member.service

import com.depromeet.core.audit.AuditAction
import com.depromeet.core.audit.AuditChange
import com.depromeet.core.audit.AuditEntry
import com.depromeet.core.audit.AuditLogService
import com.depromeet.core.audit.AuditReasonPolicy
import com.depromeet.core.audit.adminActionConflict
import com.depromeet.core.global.web.Page
import com.depromeet.core.global.web.PageToken
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.domain.MemberRole
import com.depromeet.core.member.domain.MemberStatus
import org.springframework.jdbc.core.simple.JdbcClient
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.sql.Timestamp
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** 운영자가 보는 회원 한 줄 */
data class AdminMember(
    val memberId: Long,
    val nickname: String?,
    val email: String,
    val role: MemberRole,
    val status: MemberStatus,
    val createdAt: Instant,
)

/** 운영자의 회원 검색, 노쇼 경고 취소, 이용 제한 해제 (docs/design/admin.md) */
@Service
class AdminMemberService(
    private val memberService: MemberService,
    private val auditLogService: AuditLogService,
    private val jdbc: JdbcClient,
    private val clock: Clock,
) {
    /** 가입 최신순. [query]는 닉네임이나 이메일의 일부다. 탈퇴한 회원은 주지 않는다 */
    fun search(
        query: String?,
        status: MemberStatus?,
        pageToken: String?,
    ): Page<AdminMember> {
        val before = PageToken.decode(pageToken)
        val conditions =
            listOfNotNull(
                query?.let { "(strpos(lower(nickname), lower(:query)) > 0 OR strpos(email, lower(:query)) > 0)" to ("query" to it) },
                status?.let { "current_status = :status" to ("status" to it.name) },
            )
        val rows =
            jdbc
                .sql(
                    """
                    SELECT * FROM (
                        SELECT *, CASE WHEN status = 'ACTIVE' AND restricted_until > :now THEN 'RESTRICTED' ELSE status END AS current_status
                        FROM member WHERE status <> 'WITHDRAWN'
                    ) m
                    WHERE (created_at, id) < (:at, :id) ${conditions.joinToString("") { "AND ${it.first} " }}
                    ORDER BY created_at DESC, id DESC
                    LIMIT ${Page.FETCH_SIZE}
                    """,
                ).param("now", Timestamp.from(clock.instant()))
                .param("at", Timestamp.from(before.at))
                .param("id", before.id)
                .params(conditions.associate { it.second })
                .query { rs, _ ->
                    AdminMember(
                        memberId = rs.getLong("id"),
                        nickname = rs.getString("nickname"),
                        email = rs.getString("email"),
                        role = MemberRole.valueOf(rs.getString("role")),
                        status = MemberStatus.valueOf(rs.getString("current_status")),
                        createdAt = rs.getTimestamp("created_at").toInstant(),
                    )
                }.list()
        return Page.of(rows) { PageToken(it.createdAt, it.memberId) }
    }

    @Transactional
    fun cancelWarning(
        adminId: Long,
        memberId: Long,
        requestId: UUID,
        reason: String,
    ) {
        AuditReasonPolicy.requireValid(reason)
        val member = memberService.lockForAdminAction(memberId)
        if (auditLogService.isReplay(requestId, adminId, AuditAction.WARNING_CANCEL, memberId, reason)) return
        val now = clock.instant()
        if (member.warningCountAt(now) == 0) throw adminActionConflict("취소할 경고가 없습니다.")
        val changes = member.changePenalty(now) { cancelWarning(now) }
        auditLogService.record(
            AuditEntry(adminId, AuditAction.WARNING_CANCEL, changes, reason, memberId = memberId, requestId = requestId),
            now,
        )
    }

    @Transactional
    fun liftRestriction(
        adminId: Long,
        memberId: Long,
        reason: String,
    ) {
        AuditReasonPolicy.requireValid(reason)
        val member = memberService.lockForAdminAction(memberId)
        val now = clock.instant()
        if (member.restrictedUntilAt(now) == null) throw adminActionConflict("이용 제한 중인 회원이 아닙니다.")
        val changes = member.changePenalty(now) { liftRestriction(now) }
        auditLogService.record(AuditEntry(adminId, AuditAction.RESTRICTION_LIFT, changes, reason, memberId = memberId), now)
    }
}

/** 경고와 이용 제한을 [change]로 바꾸고, 감사 로그에 남길 바뀐 값을 준다. 회원 행을 잠근 트랜잭션에서 부른다 */
fun Member.changePenalty(
    now: Instant,
    change: Member.() -> Unit,
): List<AuditChange> {
    val warningCountBefore = warningCountAt(now)
    val restrictedUntilBefore = restrictedUntilAt(now)
    change()
    return AuditChange.changed(
        AuditChange("warningCount", warningCountBefore, warningCountAt(now)),
        AuditChange("restrictedUntil", restrictedUntilBefore, restrictedUntilAt(now)),
    )
}
