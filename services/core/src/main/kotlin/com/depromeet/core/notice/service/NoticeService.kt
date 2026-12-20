package com.depromeet.core.notice.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.notice.domain.Notice
import com.depromeet.core.notice.domain.NoticePolicy
import com.depromeet.core.notice.repository.NoticeRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import java.time.Clock

/** 로비 공지 조회와 운영자 관리 (정책 LOB-09). 자동 만료는 없다 */
@Service
class NoticeService(
    private val noticeRepository: NoticeRepository,
    private val memberService: MemberService,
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
        memberService.getActive(adminId)
        requireValid(title, content)
        return noticeRepository.save(Notice(title, content, pinned, clock.instant()))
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
        memberService.getActive(adminId)
        if (title == null && content == null && pinned == null) throw BusinessException(ErrorCode.INVALID_REQUEST)
        requireValid(title, content)
        val notice = noticeRepository.findById(noticeId).orElseThrow { BusinessException(ErrorCode.NOT_FOUND) }
        notice.change(title, content, pinned, clock.instant())
        return notice
    }

    @Transactional
    fun delete(
        adminId: Long,
        noticeId: Long,
    ) {
        memberService.getActive(adminId)
        val notice = noticeRepository.findById(noticeId).orElseThrow { BusinessException(ErrorCode.NOT_FOUND) }
        noticeRepository.delete(notice)
    }

    private fun requireValid(
        title: String?,
        content: String?,
    ) {
        if (title != null && !NoticePolicy.isValidTitle(title)) throw BusinessException(ErrorCode.INVALID_REQUEST)
        if (content != null && !NoticePolicy.isValidContent(content)) throw BusinessException(ErrorCode.INVALID_REQUEST)
    }
}
