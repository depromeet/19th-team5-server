package com.depromeet.core.terms

import org.springframework.data.jpa.repository.JpaRepository

interface TermAgreementRepository : JpaRepository<TermAgreement, Long> {
    fun existsByMemberIdAndTermTypeAndTermVersion(
        memberId: Long,
        termType: TermType,
        termVersion: String,
    ): Boolean
}
