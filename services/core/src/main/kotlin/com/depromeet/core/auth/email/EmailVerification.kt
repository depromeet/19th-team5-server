package com.depromeet.core.auth.email

import jakarta.persistence.Column
import jakarta.persistence.Entity
import jakarta.persistence.EnumType
import jakarta.persistence.Enumerated
import jakarta.persistence.GeneratedValue
import jakarta.persistence.GenerationType
import jakarta.persistence.Id
import jakarta.persistence.Table
import java.time.Instant
import java.time.LocalDate

/** 이메일·용도마다 한 행. 규칙은 docs/design/auth.md 「이메일 인증」이다. 변경은 [EmailVerificationService]가 행을 잠그고 한다 */
@Entity
@Table(name = "email_verification")
class EmailVerification(
    email: String,
    purpose: EmailVerificationPurpose,
) {
    @Id
    @GeneratedValue(strategy = GenerationType.IDENTITY)
    var id: Long? = null
        protected set

    @Column(nullable = false, updatable = false)
    var email: String = email
        protected set

    @Enumerated(EnumType.STRING)
    @Column(nullable = false, updatable = false)
    var purpose: EmailVerificationPurpose = purpose
        protected set

    @Column(nullable = false)
    var codeHash: String = ""
        protected set

    @Column(nullable = false)
    var codeExpiresAt: Instant = Instant.EPOCH
        protected set

    @Column(nullable = false)
    var failedAttempts: Int = 0
        protected set

    @Column(nullable = false)
    var lastSentAt: Instant = Instant.EPOCH
        protected set

    @Column(nullable = false)
    var sendDay: LocalDate = LocalDate.EPOCH
        protected set

    @Column(nullable = false)
    var sendCountToday: Int = 0
        protected set

    @Column
    var tokenHash: String? = null
        protected set

    @Column
    var tokenExpiresAt: Instant? = null
        protected set

    /** [day]에 이미 보낸 횟수. 날짜가 바뀌었으면 0이다 */
    fun sentCountOn(day: LocalDate): Int = if (sendDay == day) sendCountToday else 0

    /** 새 코드를 보낸다. 이전 코드와 검증 토큰은 무효가 되고 틀린 횟수는 0으로 돌아간다 */
    fun issueCode(
        codeHash: String,
        expiresAt: Instant,
        now: Instant,
        day: LocalDate,
    ) {
        sendCountToday = sentCountOn(day) + 1
        sendDay = day
        this.codeHash = codeHash
        codeExpiresAt = expiresAt
        failedAttempts = 0
        lastSentAt = now
        tokenHash = null
        tokenExpiresAt = null
    }

    fun recordFailure() {
        failedAttempts += 1
    }

    /** 코드 확인에 성공했다. 코드는 한 번만 쓰이고, 검증 토큰을 남긴다 */
    fun verified(
        tokenHash: String,
        tokenExpiresAt: Instant,
        now: Instant,
    ) {
        codeExpiresAt = now
        this.tokenHash = tokenHash
        this.tokenExpiresAt = tokenExpiresAt
    }

    /** 일회용 검증 토큰을 쓴다. 일일 발송 횟수는 지우지 않으려고 행은 남긴다 */
    fun consumeToken() {
        tokenHash = null
        tokenExpiresAt = null
    }
}
