package com.depromeet.core.reservation.domain

/** 키워드가 속한 그룹. 한 코드는 한 그룹에만 속한다 */
enum class EvaluationKeywordGroup { GOOD, IMPROVEMENT }

/**
 * 평가표 키워드 (정책 EVL-02, docs/design/evaluation.md 「키워드」). 목록은 프론트도 같은 고정 목록을 가진다.
 * 코드 이름은 개발에서 붙인 값(개발 임시값)이라 프론트와 맞춰야 한다. 라벨은 정책 문구 그대로이며 결과 봉투가 쓴다.
 */
enum class EvaluationKeyword(
    val group: EvaluationKeywordGroup,
    val label: String,
) {
    SPECIFIC_EXAMPLE(EvaluationKeywordGroup.GOOD, "구체적인 사례"),
    LOGICAL_ANSWER(EvaluationKeywordGroup.GOOD, "논리적인 답변"),
    CLEAR_DELIVERY(EvaluationKeywordGroup.GOOD, "명확한 전달"),
    CONFIDENT_ATTITUDE(EvaluationKeywordGroup.GOOD, "자신감 있는 태도"),
    JOB_UNDERSTANDING(EvaluationKeywordGroup.GOOD, "직무 이해도"),

    TOO_LONG(EvaluationKeywordGroup.IMPROVEMENT, "답변이 길어요"),
    LACKS_EVIDENCE(EvaluationKeywordGroup.IMPROVEMENT, "근거가 부족해요"),
    TOO_FAST(EvaluationKeywordGroup.IMPROVEMENT, "말이 빨라요"),
    LATE_CONCLUSION(EvaluationKeywordGroup.IMPROVEMENT, "결론이 늦어요"),

    /** 아쉬운 점이 없다는 뜻이라 다른 아쉬운 점과 함께 고를 수 없다 */
    NONE(EvaluationKeywordGroup.IMPROVEMENT, "없어요"),
}
