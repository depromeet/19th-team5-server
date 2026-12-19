package com.depromeet.core.auth.email

import jakarta.persistence.LockModeType
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Lock
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant

interface EmailVerificationRepository : JpaRepository<EmailVerification, Long> {
    /** 같은 이메일·용도의 발송과 확인을 줄 세운다. 쿨타임, 일일 한도, 오입력 횟수를 읽고 쓰기 전에 잠근다 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from EmailVerification v where v.email = :email and v.purpose = :purpose")
    fun findForUpdate(
        email: String,
        purpose: EmailVerificationPurpose,
    ): EmailVerification?

    /** 검증 토큰을 쓰는 요청이 겹쳐도 하나만 통과하게 행을 잠근다 */
    @Lock(LockModeType.PESSIMISTIC_WRITE)
    @Query("select v from EmailVerification v where v.tokenHash = :tokenHash")
    fun findByTokenHashForUpdate(tokenHash: String): EmailVerification?

    /**
     * 처음 보내는 이메일에 빈 행을 만든다. 이미 있으면 아무것도 하지 않아, 동시에 온 두 요청이 같은 행을 잠그게 된다.
     * 빈 행은 쿨타임과 일일 한도에 걸리지 않고(마지막 발송이 1970년), 코드가 이미 만료된 상태라 확인에도 쓸 수 없다.
     */
    @Modifying
    @Query(
        value = """
            INSERT INTO email_verification (email, purpose, code_hash, code_expires_at, failed_attempts, last_sent_at, send_day, send_count_today)
            VALUES (:email, :purpose, '', TIMESTAMPTZ 'epoch', 0, TIMESTAMPTZ 'epoch', DATE '1970-01-01', 0)
            ON CONFLICT (email, purpose) DO NOTHING
        """,
        nativeQuery = true,
    )
    fun insertBlankIfAbsent(
        email: String,
        purpose: String,
    ): Int

    @Modifying
    @Query("delete from EmailVerification v where v.lastSentAt < :before")
    fun deleteSentBefore(before: Instant): Int
}
