package com.depromeet.core.resume.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.resume.domain.CoverLetter
import com.depromeet.core.resume.domain.CoverLetterPolicy
import com.depromeet.core.resume.repository.CoverLetterRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/**
 * 자기소개서 등록·조회·수정·삭제 (docs/design/resume.md `cover_letter`).
 *
 * - 쓰는 트랜잭션은 맨 앞에서 회원 행을 FOR SHARE로 잠그고 탈퇴했는지 본다 (ADR-0035). 개수 제한이 없어 다른 잠금은 없다
 * - 서류는 항상 주인 조건을 붙여 찾는다. 남의 서류와 없는 서류는 같은 404다
 * - 입력 규칙은 트랜잭션 밖에서 먼저 본다. 틀린 입력이면 잠금을 잡지 않는다
 */
@Service
class CoverLetterService(
    private val coverLetterRepository: CoverLetterRepository,
    private val memberService: MemberService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun list(memberId: Long): List<CoverLetter> {
        memberService.findActive(memberId) ?: throw BusinessException(ErrorCode.INVALID_TOKEN)
        return coverLetterRepository.findAllByMemberIdOrderByIdDesc(memberId)
    }

    /** 면접관이 면접자 서류를 볼 때. 권한은 부르는 쪽이 이미 확인했다 */
    fun findAllOf(memberId: Long): List<CoverLetter> = coverLetterRepository.findAllByMemberIdOrderByIdDesc(memberId)

    fun create(
        memberId: Long,
        title: String,
        content: String,
    ): CoverLetter {
        validate(title, content)
        return checkNotNull(
            transaction.execute {
                memberService.lockForDocumentWrite(memberId)
                coverLetterRepository.save(CoverLetter(memberId, title, content, clock.instant()))
            },
        )
    }

    /** 보낸 칸만 바꾼다. [title], [content]가 null이면 보내지 않은 칸이다. 둘 다 null이면 400 */
    fun update(
        memberId: Long,
        coverLetterId: Long,
        title: String?,
        content: String?,
    ): CoverLetter {
        if (title == null && content == null) throw BusinessException(ErrorCode.INVALID_REQUEST)
        validate(title, content)
        return checkNotNull(
            transaction.execute {
                memberService.lockForDocumentWrite(memberId)
                val coverLetter =
                    coverLetterRepository.findByIdAndMemberId(coverLetterId, memberId)
                        ?: throw BusinessException(ErrorCode.NOT_FOUND)
                coverLetter.change(title, content, clock.instant())
                coverLetter
            },
        )
    }

    fun delete(
        memberId: Long,
        coverLetterId: Long,
    ) {
        transaction.executeWithoutResult {
            memberService.lockForDocumentWrite(memberId)
            if (coverLetterRepository.deleteByIdAndMemberId(coverLetterId, memberId) == 0) {
                throw BusinessException(ErrorCode.NOT_FOUND)
            }
        }
    }

    /** 탈퇴 트랜잭션 안에서, 회원 행을 FOR UPDATE로 잠근 뒤에 부른다 (ADR-0035) */
    fun deleteAllOf(memberId: Long) {
        coverLetterRepository.deleteAllByMemberId(memberId)
    }

    /** 면접자 예약 자격(RSV-08)에 쓴다 */
    fun hasAny(memberId: Long): Boolean = coverLetterRepository.existsByMemberId(memberId)

    private fun validate(
        title: String?,
        content: String?,
    ) {
        val valid =
            (title == null || CoverLetterPolicy.isValidTitle(title)) &&
                (content == null || CoverLetterPolicy.isValidContent(content))
        if (!valid) throw BusinessException(ErrorCode.INVALID_REQUEST)
    }
}
