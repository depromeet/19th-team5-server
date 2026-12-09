package com.depromeet.core.reservation.domain

/** 키워드가 속한 그룹. 한 코드는 한 그룹에만 속한다 */
enum class EvaluationKeywordGroup { GOOD, IMPROVEMENT }

/**
 * 평가표 키워드 (EVL-07, docs/design/evaluation.md 「키워드」). 목록은 프론트도 같은 고정 목록을 가진다.
 * 코드 이름은 개발에서 붙인 값(개발 임시값)이라 프론트와 맞춰야 한다. 라벨은 결과 봉투가 쓴다.
 */
enum class EvaluationKeyword(
    val group: EvaluationKeywordGroup,
    val label: String,
) {
    QUESTION_UNDERSTANDING(EvaluationKeywordGroup.GOOD, "질문 이해"),
    LOGICAL_STRUCTURE(EvaluationKeywordGroup.GOOD, "논리적 구성"),
    SPECIFIC_EXAMPLE(EvaluationKeywordGroup.GOOD, "구체적 사례"),
    JOB_KNOWLEDGE(EvaluationKeywordGroup.GOOD, "직무 지식"),
    KEY_DELIVERY(EvaluationKeywordGroup.GOOD, "핵심 전달"),
    LISTENING_COMMUNICATION(EvaluationKeywordGroup.GOOD, "경청·소통"),

    QUESTION_INTENT(EvaluationKeywordGroup.IMPROVEMENT, "질문 의도 파악"),
    ANSWER_STRUCTURE(EvaluationKeywordGroup.IMPROVEMENT, "답변 구조화"),
    EXAMPLE_SPECIFICITY(EvaluationKeywordGroup.IMPROVEMENT, "사례 구체화"),
    JOB_KNOWLEDGE_GAP(EvaluationKeywordGroup.IMPROVEMENT, "직무 지식 보강"),
    KEY_SUMMARY(EvaluationKeywordGroup.IMPROVEMENT, "핵심 요약"),
    SPEAKING_PACE(EvaluationKeywordGroup.IMPROVEMENT, "말하기 속도 조절"),
}
