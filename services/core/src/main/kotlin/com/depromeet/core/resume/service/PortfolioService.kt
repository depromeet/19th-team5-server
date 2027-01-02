package com.depromeet.core.resume.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.storage.PresignedDownload
import com.depromeet.core.global.storage.PresignedUpload
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.resume.domain.Portfolio
import com.depromeet.core.resume.domain.PortfolioPolicy
import com.depromeet.core.resume.repository.PortfolioRepository
import com.depromeet.core.resume.storage.PortfolioProperties
import com.depromeet.core.resume.storage.PortfolioStorage
import com.depromeet.core.resume.storage.looksLikePdf
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Duration
import java.time.Instant

/** 업로드를 시작한 결과. [upload]의 URL은 서명이 들어 있어 로그에 남기지 않는다 */
data class PortfolioStart(
    val portfolio: Portfolio,
    val upload: PresignedUpload,
)

/**
 * 포트폴리오 시작·완료·목록·읽기 링크·삭제 (docs/design/resume.md 「포트폴리오」, ADR-0044).
 *
 * - 저장소(S3) 호출은 어느 경우에도 DB 트랜잭션과 잠금 밖에서 한다
 * - 시작은 개수를 세고 쓰므로 회원 행을 FOR UPDATE로 잠근다. 완료·삭제는 FOR SHARE다 (ADR-0035)
 * - 서류는 항상 주인 조건을 붙여 찾는다. 남의 것과 없는 것은 같은 404다
 * - 입력 규칙은 트랜잭션 밖에서 먼저 본다. 틀린 입력이면 잠금을 잡지 않는다
 */
@Service
class PortfolioService(
    private val portfolioRepository: PortfolioRepository,
    private val memberService: MemberService,
    private val storage: PortfolioStorage,
    private val properties: PortfolioProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager)

    fun start(
        memberId: Long,
        fileName: String,
        sizeBytes: Long,
    ): PortfolioStart {
        if (!PortfolioPolicy.isPlainFileName(fileName) || sizeBytes < 1) throw BusinessException(ErrorCode.INVALID_REQUEST)
        if (!PortfolioPolicy.isPdfName(fileName)) throw BusinessException(ErrorCode.INVALID_FILE_TYPE)
        if (!PortfolioPolicy.isValidSize(sizeBytes, properties.maxFileBytes)) throw BusinessException(ErrorCode.PORTFOLIO_TOO_LARGE)

        val (portfolio, expiredKeys) =
            checkNotNull(
                transaction.execute {
                    memberService.lockForCountedDocumentWrite(memberId)
                    val now = clock.instant()
                    // 만료된 PENDING은 상한에 세지 않고 이 요청이 정리한다. 객체는 커밋 뒤에 지운다
                    val expired = portfolioRepository.findExpiredPending(memberId, now)
                    if (expired.isNotEmpty()) portfolioRepository.deleteAll(expired)
                    portfolioRepository.flush()
                    if (portfolioRepository.countByMemberId(memberId) >= properties.maxCount) {
                        throw BusinessException(ErrorCode.PORTFOLIO_LIMIT_REACHED)
                    }
                    val created =
                        portfolioRepository.save(
                            Portfolio(memberId, fileName, sizeBytes, PortfolioPolicy.objectKey(), now, properties.pendingTtl),
                        )
                    created to expired.flatMap { keysOf(it.objectKey) }
                },
            )
        storage.deleteQuietly(expiredKeys)
        return PortfolioStart(portfolio, storage.presignUpload(PortfolioPolicy.uploadKey(portfolio.objectKey), portfolio.sizeBytes))
    }

    fun complete(
        memberId: Long,
        portfolioId: Long,
    ): Portfolio {
        // 탈퇴하면 행이 모두 지워져 404가 먼저 나오므로, 탈퇴한 회원의 토큰은 여기서 401로 거절한다
        memberService.findActive(memberId) ?: throw BusinessException(ErrorCode.INVALID_TOKEN)
        val pending = portfolioRepository.findByIdAndMemberId(portfolioId, memberId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        if (pending.isComplete) return pending
        if (pending.isExpiredPending(clock.instant())) throw BusinessException(ErrorCode.NOT_FOUND)

        val uploadKey = PortfolioPolicy.uploadKey(pending.objectKey)
        val stored =
            storage.inspect(uploadKey)
                ?: return completedByAnotherRequest(memberId, portfolioId) ?: throw BusinessException(ErrorCode.PORTFOLIO_UPLOAD_INCOMPLETE)
        if (stored.sizeBytes != pending.sizeBytes || !stored.looksLikePdf) {
            // 그 사이 다른 요청이 완료했다면 완료된 행과 객체는 그대로 둔다. 아직 PENDING일 때만 지운다
            val deleted =
                checkNotNull(
                    transaction.execute {
                        memberService.lockForDocumentWrite(memberId)
                        portfolioRepository.deletePendingByIdAndMemberId(portfolioId, memberId)
                    },
                )
            if (deleted == 0) return completedByAnotherRequest(memberId, portfolioId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
            log.info("포트폴리오 {} 검증 실패: 선언 크기와 다르거나 PDF가 아니어서 지웁니다", portfolioId)
            storage.deleteQuietly(keysOf(pending.objectKey))
            throw BusinessException(ErrorCode.INVALID_FILE_TYPE)
        }

        // 검증한 그 버전을 업로드 URL로 쓸 수 없는 키로 복사한다. 이후 같은 URL로 다시 올려도 읽는 객체는 바뀌지 않는다.
        // 검증과 복사 사이에 바뀌었으면 복사하지 않고, 클라이언트가 다시 완료를 부르게 한다
        if (!storage.copyIfUnchanged(uploadKey, pending.objectKey, stored.etag)) {
            return completedByAnotherRequest(memberId, portfolioId) ?: throw BusinessException(ErrorCode.PORTFOLIO_UPLOAD_INCOMPLETE)
        }

        val completed =
            checkNotNull(
                transaction.execute {
                    memberService.lockForDocumentWrite(memberId)
                    val updated = portfolioRepository.markComplete(portfolioId, memberId, clock.instant())
                    // 0건이면 이미 완료됐거나(같은 요청이 겹침), 그 사이 지워졌거나, 검사하는 사이 만료됐다. 다시 읽어 구분한다
                    val current =
                        portfolioRepository.findByIdAndMemberId(portfolioId, memberId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
                    // 그대로 PENDING이면 만료된 것이다. 만료된 업로드는 완료를 받지 않는다. 복사한 객체는 다음 시작이나 삭제가 정리한다
                    if (updated == 0 && !current.isComplete) throw BusinessException(ErrorCode.NOT_FOUND)
                    current
                },
            )
        storage.deleteQuietly(listOf(uploadKey))
        return completed
    }

    /** 겹친 완료 요청이 먼저 끝냈으면 그 결과. 같은 요청을 다시 보내도 같은 200이어야 한다 */
    private fun completedByAnotherRequest(
        memberId: Long,
        portfolioId: Long,
    ): Portfolio? = portfolioRepository.findByIdAndMemberId(portfolioId, memberId)?.takeIf { it.isComplete }

    /** 완료된 것만, 나중에 올린 것 먼저 */
    fun list(memberId: Long): List<Portfolio> {
        memberService.findActive(memberId) ?: throw BusinessException(ErrorCode.INVALID_TOKEN)
        return portfolioRepository.findCompleteOf(memberId)
    }

    /** 면접관이 면접자 서류를 볼 때. 회원마다 완료된 것만, 나중에 올린 것 먼저. 권한은 부르는 쪽이 이미 확인했다 */
    fun findAllOf(memberIds: Collection<Long>): Map<Long, List<Portfolio>> =
        if (memberIds.isEmpty()) emptyMap() else portfolioRepository.findCompleteOfAll(memberIds).groupBy { it.memberId }

    /** 완료된 포트폴리오의 읽기 링크. 권한은 부르는 쪽이 이미 확인했다. 링크는 로그에 남기지 않는다 */
    fun fileLinkOf(
        portfolio: Portfolio,
        deadline: Instant?,
    ): PresignedDownload? {
        check(portfolio.isComplete) { "완료되지 않은 포트폴리오" }
        if (deadline != null && Duration.between(clock.instant(), deadline).seconds < 1) return null
        val key = anonymousKey(portfolio)
        val ttl = listOfNotNull(properties.downloadUrlTtl, deadline?.let { Duration.between(clock.instant(), it) }).min()
        if (ttl.seconds < 1) return null
        // 서명 도중 초 경계를 넘은 링크도 반환하지 않는다.
        return storage.presignDownload(key, portfolio.fileName, Duration.ofSeconds(ttl.seconds)).takeIf {
            deadline == null ||
                it.expiresAt <= deadline
        }
    }

    /** 기존 회원 ID 경로는 최초 열람 때 옮긴다. 복사는 잠금 밖에서 하고 삭제·탈퇴와 키 교체는 회원 잠금으로 직렬화한다. */
    private fun anonymousKey(portfolio: Portfolio): String {
        val oldKey = portfolio.objectKey
        if (oldKey.startsWith("portfolios/") && '/' !in oldKey.removePrefix("portfolios/")) return oldKey
        check(oldKey.startsWith("portfolios/${portfolio.memberId}/"))
        val id = checkNotNull(portfolio.id)
        val newKey = PortfolioPolicy.objectKey()
        val source = checkNotNull(storage.inspect(oldKey))
        check(storage.copyIfUnchanged(oldKey, newKey, source.etag))
        return checkNotNull(
            transaction.execute {
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun afterCompletion(status: Int) {
                            if (status == TransactionSynchronization.STATUS_ROLLED_BACK) storage.deleteQuietly(listOf(newKey))
                        }
                    },
                )
                memberService.lockForCountedDocumentWrite(portfolio.memberId)
                val replaced = portfolioRepository.replaceCompleteKey(id, portfolio.memberId, oldKey, newKey) == 1
                TransactionSynchronizationManager.registerSynchronization(
                    object : TransactionSynchronization {
                        override fun afterCommit() = storage.deleteQuietly(if (replaced) keysOf(oldKey) else listOf(newKey))
                    },
                )
                if (replaced) newKey else portfolioRepository.findByIdAndMemberId(id, portfolio.memberId)?.objectKey
            },
        ).also { check(it != oldKey) }
    }

    /** 완료된 것만 읽을 수 있다. 읽기 URL은 5분짜리다 */
    fun fileLink(
        memberId: Long,
        portfolioId: Long,
    ): PresignedDownload {
        memberService.findActive(memberId) ?: throw BusinessException(ErrorCode.INVALID_TOKEN)
        val portfolio =
            portfolioRepository.findByIdAndMemberId(portfolioId, memberId)?.takeIf { it.isComplete }
                ?: throw BusinessException(ErrorCode.NOT_FOUND)
        return storage.presignDownload(portfolio.objectKey, portfolio.fileName)
    }

    /** 완료와 업로드 중 모두 지울 수 있다. 행을 지운 뒤 객체를 지운다 */
    fun delete(
        memberId: Long,
        portfolioId: Long,
    ) {
        val objectKeys =
            checkNotNull(
                transaction.execute {
                    memberService.lockForDocumentWrite(memberId)
                    val portfolio =
                        portfolioRepository.findByIdAndMemberId(portfolioId, memberId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
                    portfolioRepository.deleteByIdAndMemberId(portfolioId, memberId)
                    keysOf(portfolio.objectKey)
                },
            )
        storage.deleteQuietly(objectKeys)
    }

    /**
     * 탈퇴 트랜잭션 안에서, 회원 행을 FOR UPDATE로 잠근 뒤에 부른다 (ADR-0035).
     * 행은 지금 지우고, 객체는 커밋된 뒤에 지운다. 롤백되면 객체는 그대로 둔다.
     */
    fun deleteAllOf(memberId: Long) {
        val keys = portfolioRepository.findAllByMemberId(memberId).flatMap { keysOf(it.objectKey) }
        portfolioRepository.deleteAllByMemberId(memberId)
        if (keys.isEmpty()) return
        check(TransactionSynchronizationManager.isSynchronizationActive()) { "탈퇴 트랜잭션 안에서 불러야 한다" }
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCommit() = storage.deleteQuietly(keys)
            },
        )
    }

    /** 한 포트폴리오가 저장소에 가질 수 있는 키: 완료 키와 업로드 키. 지울 때는 둘 다 지운다 */
    private fun keysOf(objectKey: String): List<String> = listOf(objectKey, PortfolioPolicy.uploadKey(objectKey))

    /** 면접자 예약 자격(RSV-08)에 쓴다. 업로드 중은 서류가 아니다 */
    fun hasAny(memberId: Long): Boolean = portfolioRepository.existsCompleteOf(memberId)
}
