package com.depromeet.core.terms

/** 동의를 받는 약관 종류. 늘리면 마이그레이션의 `ck_member_term_agreement_type`과 `terms/<종류>/` 디렉터리도 함께 늘린다 */
enum class TermType {
    /** 개인정보 수집·이용 (policy.md `AUTH-02`) */
    PRIVACY,
}
