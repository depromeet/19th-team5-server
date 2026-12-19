package com.depromeet.core.reservation.service

import com.depromeet.core.reservation.domain.EvaluationKeyword
import com.depromeet.core.reservation.repository.EvaluationRepository
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional

/** 면접자로 많이 받은 키워드 하나와 받은 횟수 */
data class ReceivedKeyword(
    val keyword: EvaluationKeyword,
    val count: Int,
)

/**
 * 회원이 면접자로 받은 키워드 순위 (docs/design/evaluation.md 「내가 받은 키워드」).
 * 평가표는 면접관이 면접자에게만 내므로 면접관으로 받는 키워드는 없다.
 */
@Service
class ReceivedKeywordService(
    private val evaluationRepository: EvaluationRepository,
) {
    fun top(memberId: Long): List<ReceivedKeyword> = topAll(listOf(memberId)).getValue(memberId)

    /**
     * 여러 회원을 한 쿼리로 센다. 받은 횟수가 많은 순서로 최대 [LIMIT]개를 준다.
     * 횟수가 같으면 좋았던 점이 먼저고, 같은 그룹은 키워드 목록 순서다. 받은 게 없는 회원은 빈 목록이다.
     */
    @Transactional(readOnly = true)
    fun topAll(memberIds: Collection<Long>): Map<Long, List<ReceivedKeyword>> {
        if (memberIds.isEmpty()) return emptyMap()
        val byMember = evaluationRepository.countReceivedKeywords(memberIds).groupBy { it.memberId }
        return memberIds.associateWith { memberId ->
            byMember[memberId]
                .orEmpty()
                .map { ReceivedKeyword(EvaluationKeyword.valueOf(it.code), it.count.toInt()) }
                .sortedWith(compareByDescending<ReceivedKeyword> { it.count }.thenBy { it.keyword.group }.thenBy { it.keyword })
                .take(LIMIT)
        }
    }

    companion object {
        const val LIMIT = 5
    }
}
