package com.depromeet.core.resume.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.resume.domain.Experience
import com.depromeet.core.resume.domain.ExperienceContent
import com.depromeet.core.resume.domain.ExperiencePolicy
import com.depromeet.core.resume.repository.ExperienceRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.YearMonth

/** 수정 요청에서 「보냄」을 나타낸다. 값이 null이어도 보낸 것이다 (`"endMonth": null` = 재직 중으로 바꿈) */
data class Change<T>(
    val value: T,
)

/** 수정할 칸만 담는다. null인 칸은 보내지 않은 칸이다 */
data class ExperiencePatch(
    val title: String? = null,
    val role: String? = null,
    val description: String? = null,
    val startMonth: YearMonth? = null,
    val endMonth: Change<YearMonth?>? = null,
) {
    fun isEmpty(): Boolean = title == null && role == null && description == null && startMonth == null && endMonth == null

    /** 보낸 글자 칸만 먼저 본다. 기간은 기존 값과 합쳐야 알 수 있어 잠근 뒤에 본다 */
    fun hasValidTexts(): Boolean =
        (title == null || ExperiencePolicy.isValidTitle(title)) &&
            (role == null || ExperiencePolicy.isValidRole(role)) &&
            (description == null || ExperiencePolicy.isValidDescription(description))

    fun applyTo(current: ExperienceContent): ExperienceContent =
        ExperienceContent(
            title = title ?: current.title,
            role = role ?: current.role,
            description = description ?: current.description,
            startMonth = startMonth ?: current.startMonth,
            endMonth = if (endMonth != null) endMonth.value else current.endMonth,
        )
}

/**
 * 경험·경력 등록·조회·수정·삭제 (docs/design/resume.md).
 *
 * - 쓰는 트랜잭션은 맨 앞에서 회원 행을 FOR SHARE로 잠그고 탈퇴했는지 본다 (ADR-0035)
 * - 서류는 항상 주인 조건을 붙여 찾는다. 남의 서류와 없는 서류는 같은 404다
 * - 입력 규칙은 트랜잭션 밖에서 먼저 본다. 틀린 입력이면 잠금을 잡지 않는다. 수정은 바뀐 뒤의 값 전체를 다시 본다
 */
@Service
class ExperienceService(
    private val experienceRepository: ExperienceRepository,
    private val memberService: MemberService,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun list(memberId: Long): List<Experience> {
        memberService.findActive(memberId) ?: throw BusinessException(ErrorCode.INVALID_TOKEN)
        return experienceRepository.findAllByMemberIdOrderByStartMonthDescIdDesc(memberId)
    }

    /** 면접관이 면접자 서류를 볼 때. 권한은 부르는 쪽이 이미 확인했다 */
    fun findAllOf(memberId: Long): List<Experience> = experienceRepository.findAllByMemberIdOrderByStartMonthDescIdDesc(memberId)

    fun create(
        memberId: Long,
        content: ExperienceContent,
    ): Experience {
        validate(content)
        return checkNotNull(
            transaction.execute {
                memberService.lockForDocumentWrite(memberId)
                experienceRepository.save(Experience(memberId, content, clock.instant()))
            },
        )
    }

    fun update(
        memberId: Long,
        experienceId: Long,
        patch: ExperiencePatch,
    ): Experience {
        if (patch.isEmpty() || !patch.hasValidTexts()) throw BusinessException(ErrorCode.INVALID_REQUEST)
        return checkNotNull(
            transaction.execute {
                memberService.lockForDocumentWrite(memberId)
                val experience =
                    experienceRepository.findByIdAndMemberIdForUpdate(experienceId, memberId)
                        ?: throw BusinessException(ErrorCode.NOT_FOUND)
                val changed = patch.applyTo(experience.content)
                validate(changed)
                experience.change(changed, clock.instant())
                experience
            },
        )
    }

    fun delete(
        memberId: Long,
        experienceId: Long,
    ) {
        transaction.executeWithoutResult {
            memberService.lockForDocumentWrite(memberId)
            if (experienceRepository.deleteByIdAndMemberId(experienceId, memberId) == 0) {
                throw BusinessException(ErrorCode.NOT_FOUND)
            }
        }
    }

    /** 탈퇴 트랜잭션 안에서, 회원 행을 FOR UPDATE로 잠근 뒤에 부른다 (ADR-0035) */
    fun deleteAllOf(memberId: Long) {
        experienceRepository.deleteAllByMemberId(memberId)
    }

    /** 면접자 예약 자격(RSV-08)에 쓴다. 지금은 경험만 본다 */
    fun hasAny(memberId: Long): Boolean = experienceRepository.existsByMemberId(memberId)

    private fun validate(content: ExperienceContent) {
        val valid =
            ExperiencePolicy.isValidTitle(content.title) &&
                ExperiencePolicy.isValidRole(content.role) &&
                ExperiencePolicy.isValidDescription(content.description) &&
                ExperiencePolicy.isValidPeriod(content.startMonth, content.endMonth, ExperiencePolicy.thisMonth(clock))
        if (!valid) throw BusinessException(ErrorCode.INVALID_REQUEST)
    }
}
