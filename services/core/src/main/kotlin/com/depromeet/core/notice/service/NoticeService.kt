package com.depromeet.core.notice.service

import com.depromeet.core.audit.AuditAction
import com.depromeet.core.audit.AuditChange
import com.depromeet.core.audit.AuditEntry
import com.depromeet.core.audit.AuditLogService
import com.depromeet.core.audit.AuditReasonPolicy
import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.notice.domain.Notice
import com.depromeet.core.notice.domain.NoticePolicy
import com.depromeet.core.notice.repository.NoticeRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock
import java.time.Instant

/** 로비 공지 조회와 운영자 관리 (정책 LOB-09). 자동 만료는 없다. 관리 API를 부른 운영자가 유효한지는 컨트롤러가 본다 */
@Service
class NoticeService(
    private val noticeRepository: NoticeRepository,
    private val memberService: MemberService,
    private val auditLogService: AuditLogService,
    private val clock: Clock,
) {
    @Transactional(readOnly = true)
    fun banner(): Notice? = noticeRepository.findFirstByOrderByPinnedDescCreatedAtDescIdDesc()

    /** 탈퇴한 회원의 토큰은 만료 전이어도 401 INVALID_TOKEN이다 (ADR-0005) */
    @Transactional(readOnly = true)
    fun list(memberId: Long): List<Notice> {
        memberService.getActive(memberId)
        return noticeRepository.findAllByOrderByCreatedAtDescIdDesc()
    }

    @Transactional
    fun create(
        adminId: Long,
        title: String,
        content: String,
        pinned: Boolean,
    ): Notice {
        requireValid(title, content)
        val now = clock.instant()
        val notice = noticeRepository.save(Notice(title, content, pinned, now))
        val changes = listOf(AuditChange("title", null, title), AuditChange("content", null, content), AuditChange("pinned", null, pinned))
        record(adminId, AuditAction.NOTICE_CREATE, notice, changes, now)
        return notice
    }

    /** 넘긴 값만 바꾼다. 바꿀 값이 하나도 없으면 400 */
    @Transactional
    fun change(
        adminId: Long,
        noticeId: Long,
        title: String?,
        content: String?,
        pinned: Boolean?,
    ): Notice {
        if (title == null && content == null && pinned == null) throw BusinessException(ErrorCode.INVALID_REQUEST)
        requireValid(title, content)
        val notice = noticeRepository.findByIdForUpdate(noticeId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        val now = clock.instant()
        val changes =
            AuditChange.changed(
                AuditChange("title", notice.title, title ?: notice.title),
                AuditChange("content", notice.content, content ?: notice.content),
                AuditChange("pinned", notice.pinned, pinned ?: notice.pinned),
            )
        notice.change(title, content, pinned, now)
        if (changes.isNotEmpty()) record(adminId, AuditAction.NOTICE_UPDATE, notice, changes, now)
        return notice
    }

    @Transactional
    fun delete(
        adminId: Long,
        noticeId: Long,
        reason: String,
    ) {
        AuditReasonPolicy.requireValid(reason)
        val notice = noticeRepository.findByIdForUpdate(noticeId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        noticeRepository.delete(notice)
        val changes = listOf(AuditChange("title", notice.title, null), AuditChange("content", notice.content, null))
        record(adminId, AuditAction.NOTICE_DELETE, notice, changes, clock.instant(), reason)
    }

    private fun record(
        adminId: Long,
        action: AuditAction,
        notice: Notice,
        changes: List<AuditChange>,
        now: Instant,
        reason: String? = null,
    ) = auditLogService.record(
        AuditEntry(adminId, action, changes, reason = reason, noticeId = notice.id, noticeTitle = notice.title),
        now,
    )

    private fun requireValid(
        title: String?,
        content: String?,
    ) {
        if (title != null && !NoticePolicy.isValidTitle(title)) throw BusinessException(ErrorCode.INVALID_REQUEST)
        if (content != null && !NoticePolicy.isValidContent(content)) throw BusinessException(ErrorCode.INVALID_REQUEST)
    }
}
