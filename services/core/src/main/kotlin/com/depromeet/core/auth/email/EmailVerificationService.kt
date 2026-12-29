package com.depromeet.core.auth.email

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.error.GlobalExceptionHandler
import com.depromeet.core.member.domain.Member
import com.depromeet.core.member.repository.MemberRepository
import org.springframework.boot.context.properties.EnableConfigurationProperties
import org.springframework.context.ApplicationEventPublisher
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Propagation
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Clock
import java.time.Duration
import java.time.LocalDate
import java.time.ZoneId
import java.util.Base64
import java.util.HexFormat
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

data class VerificationToken(
    val value: String,
    val expiresInSeconds: Long,
)

/**
 * 이메일 인증코드 발송·확인과 검증 토큰 소비 (docs/design/auth.md 「이메일 인증」, ADR-0056, ADR-0057).
 * 같은 이메일·용도의 요청은 행을 잠그고 줄을 세운다. 쿨타임, 일일 한도, 오입력 횟수가 동시 요청에도 지켜진다.
 */
@Service
@EnableConfigurationProperties(EmailVerificationProperties::class)
class EmailVerificationService(
    private val repository: EmailVerificationRepository,
    private val memberRepository: MemberRepository,
    private val properties: EmailVerificationProperties,
    private val events: ApplicationEventPublisher,
    private val sendLimiter: EmailSendLimiter,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)
    private val random = SecureRandom()

    private sealed interface ConfirmOutcome {
        data class Verified(
            val token: String,
        ) : ConfirmOutcome

        data object Mismatch : ConfirmOutcome

        data object Expired : ConfirmOutcome
    }

    /**
     * 코드를 만들어 저장하고, 커밋된 뒤 메일을 보내게 한다. 가입된 이메일로 SIGNUP을 요청하면 코드를 만들지 않고 알려 준다.
     * PASSWORD_RESET은 가입 여부를 숨긴다. 가입되지 않은 이메일이면 메일만 보내지 않고 호출한 쪽에는 같은 결과다 (ADR-0068).
     */
    fun send(
        rawEmail: String,
        purpose: EmailVerificationPurpose,
    ) {
        val email = Member.normalizeEmail(rawEmail)
        if (purpose == EmailVerificationPurpose.SIGNUP && memberRepository.findByEmail(email) != null) {
            throw BusinessException(ErrorCode.DUPLICATE_EMAIL)
        }
        transaction.executeWithoutResult {
            repository.insertBlankIfAbsent(email, purpose.name)
            val verification = checkNotNull(repository.findForUpdate(email, purpose))
            // 시각은 행을 잠근 뒤에 잡는다. 잠금을 기다리는 사이 먼저 처리된 요청의 발송 시각보다 앞선 시각으로 쿨타임을 계산하지 않게 한다
            val now = clock.instant()
            val today = LocalDate.ofInstant(now, KST)

            val cooldownEnds = verification.lastSentAt.plus(properties.cooldown)
            if (now.isBefore(cooldownEnds)) {
                val retryAfter = Duration.between(now, cooldownEnds).seconds + 1
                throw BusinessException(
                    ErrorCode.EMAIL_CODE_COOLDOWN,
                    properties =
                        mapOf(GlobalExceptionHandler.RETRY_AFTER_SECONDS to retryAfter),
                )
            }
            if (verification.sentCountOn(today) >= properties.dailyLimit) throw BusinessException(ErrorCode.EMAIL_CODE_DAILY_LIMIT)
            // 주소별 검사를 통과한 뒤에 센다. 넘으면 트랜잭션이 롤백되어 코드도 쿨타임도 남지 않는다
            sendLimiter.acquireForAll()

            val code = newCode()
            verification.issueCode(codeHash(email, purpose, code), now.plus(properties.codeTtl), now, today)

            val mailable = purpose == EmailVerificationPurpose.SIGNUP || memberRepository.findByEmail(email) != null
            if (mailable) events.publishEvent(EmailCodeIssued(email, purpose, code))
        }
    }

    /**
     * 코드가 맞으면 일회용 검증 토큰을 준다. 틀린 횟수는 예외를 던지기 전에 커밋한다. 던진 뒤에 롤백되면 횟수가 세어지지 않아
     * 같은 코드를 무한히 시도할 수 있기 때문이다 (재사용 감지와 같은 방식, ADR-0004).
     * 틀린 횟수가 한도에 이른 뒤에는 맞는 코드도 무효다. 코드를 다시 보내야 한다.
     */
    fun confirm(
        rawEmail: String,
        purpose: EmailVerificationPurpose,
        code: String,
    ): VerificationToken {
        val email = Member.normalizeEmail(rawEmail)
        val outcome =
            checkNotNull(
                transaction.execute {
                    val verification = repository.findForUpdate(email, purpose)
                    val now = clock.instant()
                    when {
                        verification == null ||
                            !now.isBefore(verification.codeExpiresAt) ||
                            verification.failedAttempts >= properties.maxFailedAttempts -> {
                            ConfirmOutcome.Expired
                        }

                        !matches(verification.codeHash, codeHash(email, purpose, code)) -> {
                            verification.recordFailure()
                            ConfirmOutcome.Mismatch
                        }

                        else -> {
                            val token = newToken()
                            verification.verified(sha256(token), now.plus(properties.tokenTtl), now)
                            ConfirmOutcome.Verified(token)
                        }
                    }
                },
            )
        return when (outcome) {
            is ConfirmOutcome.Verified -> VerificationToken(outcome.token, properties.tokenTtl.seconds)
            ConfirmOutcome.Mismatch -> throw BusinessException(ErrorCode.EMAIL_CODE_MISMATCH)
            ConfirmOutcome.Expired -> throw BusinessException(ErrorCode.EMAIL_CODE_EXPIRED)
        }
    }

    /**
     * 검증 토큰을 쓰고 그 이메일을 돌려준다. 가입·재설정을 커밋하는 트랜잭션 안에서 부른다.
     * 그 트랜잭션이 롤백되면 토큰도 다시 쓸 수 있다. 없음, 만료, 이미 사용, 다른 용도, 다른 이메일은 모두 같은 400이다.
     * [expectedEmail]이 있으면 토큰에 묶인 이메일과 같아야 한다.
     */
    @Transactional(propagation = Propagation.MANDATORY)
    fun consume(
        token: String,
        purpose: EmailVerificationPurpose,
        expectedEmail: String? = null,
    ): String {
        val verification = repository.findByTokenHashForUpdate(sha256(token)) ?: throw invalidToken()
        val expiresAt = verification.tokenExpiresAt
        if (verification.purpose != purpose ||
            expiresAt == null ||
            !clock.instant().isBefore(expiresAt) ||
            (expectedEmail != null && verification.email != Member.normalizeEmail(expectedEmail))
        ) {
            throw invalidToken()
        }
        verification.consumeToken()
        return verification.email
    }

    /** 오래된 행을 지운다. 마지막 발송이 이틀 넘게 지났으면 일일 한도에도 쿨타임에도 영향이 없다 */
    @Transactional
    fun deleteStale(): Int = repository.deleteSentBefore(clock.instant().minus(STALE_AFTER))

    private fun newCode(): String = properties.fixedCode.takeIf { it.isNotBlank() } ?: "%06d".format(random.nextInt(CODE_SPACE))

    private fun newToken(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(TOKEN_BYTES).also(random::nextBytes))

    /** 6자리는 경우의 수가 100만 개뿐이라 단순 해시는 바로 역산된다. 서버 비밀값을 섞은 HMAC으로 저장한다 (ADR-0056) */
    private fun codeHash(
        email: String,
        purpose: EmailVerificationPurpose,
        code: String,
    ): String {
        val mac = Mac.getInstance(HMAC)
        mac.init(SecretKeySpec(properties.codeSecret.toByteArray(Charsets.UTF_8), HMAC))
        return HexFormat.of().formatHex(mac.doFinal("$email|${purpose.name}|$code".toByteArray(Charsets.UTF_8)))
    }

    private fun matches(
        stored: String,
        given: String,
    ): Boolean = MessageDigest.isEqual(stored.toByteArray(Charsets.US_ASCII), given.toByteArray(Charsets.US_ASCII))

    private fun sha256(value: String): String =
        HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value.toByteArray(Charsets.UTF_8)))

    private fun invalidToken() = BusinessException(ErrorCode.VERIFICATION_TOKEN_INVALID)

    companion object {
        private const val HMAC = "HmacSHA256"
        private const val CODE_SPACE = 1_000_000
        private const val TOKEN_BYTES = 32
        private val KST = ZoneId.of("Asia/Seoul")
        private val STALE_AFTER = Duration.ofDays(2)
    }
}
