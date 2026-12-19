package com.depromeet.core.terms

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant

/**
 * 회원이 어떤 버전의 약관에 언제 동의했는지. 동의는 쌓기만 하고 고치지 않는다.
 * 재동의는 새 버전의 행이다 (docs/design/auth.md 「가입 동의」).
 */
@Entity
@Table(name = "member_term_agreement")
class TermAgreement(
    memberId: Long,
    termType: TermType,
    termVersion: String,
    agreedAt: Instant,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false, updatable = false)
    var memberId: Long = memberId
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    var termType: TermType = termType
        protected set

    @Column(nullable = false, updatable = false)
    var termVersion: String = termVersion
        protected set

    @Column(nullable = false, updatable = false)
    var agreedAt: Instant = agreedAt
        protected set
}
