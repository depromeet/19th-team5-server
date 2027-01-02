package com.depromeet.core.lobby.service

import com.depromeet.core.lobby.domain.LobbyChatPolicy
import com.depromeet.core.lobby.repository.LobbyChatMessageRecord
import com.depromeet.core.lobby.repository.LobbyChatMessageRepository
import com.depromeet.core.member.domain.MemberStatus
import com.depromeet.core.member.repository.MemberRepository
import com.depromeet.core.member.service.MemberService
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.annotation.Transactional
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock
import java.time.Instant
import java.util.UUID

/** 답장 원본 스냅샷 (LOB-07, MEM-13) */
data class SavedChatReply(
    val messageId: Long,
    val senderNickname: String,
    val text: String,
)

/** 저장·조회된 월드 채팅 메시지 한 건 */
data class SavedChatMessage(
    val messageId: Long,
    val senderMemberId: Long,
    val senderNickname: String,
    /** 탈퇴한 발신자는 null (MEM-13) */
    val senderAvatarId: Int?,
    val text: String,
    val createdAt: Instant,
    val replyTarget: SavedChatReply?,
)

/** 월드 채팅 저장 결과 */
sealed interface CreateChatMessageResult {
    data class Saved(
        val message: SavedChatMessage,
    ) : CreateChatMessageResult

    /** 탈퇴·미존재·온보딩 미완료 회원 */
    data object SenderNotAllowed : CreateChatMessageResult

    /** 답장 원본 미존재, 운영자 삭제 또는 30일 보관 만료 */
    data object ReplyTargetNotFound : CreateChatMessageResult

    /** 다른 회원이 이미 사용한 request_id 재사용 */
    data object RequestIdConflict : CreateChatMessageResult
}

/**
 * 로비 전체 통합 월드 채팅의 저장·이력 조회·만료 삭제를 맡는다 (docs/design/lobby.md, LOB-04 ~ LOB-07, MEM-13).
 */
@Service
class LobbyChatService(
    private val memberRepository: MemberRepository,
    private val memberService: MemberService,
    private val chatMessageRepository: LobbyChatMessageRepository,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val transaction = TransactionTemplate(transactionManager)

    fun create(
        memberId: Long,
        text: String,
        replyTargetMessageId: Long?,
        requestId: UUID,
    ): CreateChatMessageResult =
        checkNotNull(
            transaction.execute {
                val existing = chatMessageRepository.findByRequestIdWithDetails(requestId)
                if (existing != null) {
                    return@execute existingResult(memberId, existing)
                }

                val sender = memberRepository.findById(memberId).orElse(null)
                val senderNickname = sender?.nickname
                if (sender == null || sender.status == MemberStatus.WITHDRAWN || senderNickname.isNullOrBlank()) {
                    return@execute CreateChatMessageResult.SenderNotAllowed
                }

                val now = clock.instant()
                val cutoff = now.minus(LobbyChatPolicy.RETENTION)
                val replyTarget =
                    if (replyTargetMessageId != null) {
                        val target =
                            chatMessageRepository.findActiveReplyTarget(replyTargetMessageId, cutoff)
                                ?: return@execute CreateChatMessageResult.ReplyTargetNotFound
                        SavedChatReply(
                            messageId = target.id,
                            senderNickname = LobbyChatPolicy.displayNickname(target.senderStatus, target.senderNickname),
                            text = target.text,
                        )
                    } else {
                        null
                    }

                val insertedId =
                    chatMessageRepository.insertIfAbsent(
                        senderMemberId = memberId,
                        text = text,
                        replyTargetMessageId = replyTargetMessageId,
                        requestId = requestId,
                        now = now,
                    )
                if (insertedId != null) {
                    CreateChatMessageResult.Saved(
                        SavedChatMessage(
                            messageId = insertedId,
                            senderMemberId = memberId,
                            senderNickname = senderNickname,
                            senderAvatarId = sender.avatarId?.toInt(),
                            text = text,
                            createdAt = now,
                            replyTarget = replyTarget,
                        ),
                    )
                } else {
                    val concurrent =
                        checkNotNull(chatMessageRepository.findByRequestIdWithDetails(requestId)) {
                            "request_id 충돌 뒤 기존 채팅 메시지를 찾지 못했다: $requestId"
                        }
                    existingResult(memberId, concurrent)
                }
            },
        )

    /** 최근 30일 이내 메시지 중 최신 50건을 시간 오름차순(채팅창 표시 순)으로 돌려준다 */
    @Transactional(readOnly = true)
    fun recentMessages(memberId: Long): List<SavedChatMessage> {
        memberService.getActive(memberId)
        val cutoff = clock.instant().minus(LobbyChatPolicy.RETENTION)
        return chatMessageRepository
            .findRecentWithDetails(cutoff, LobbyChatPolicy.RECENT_LIMIT)
            .asReversed()
            .map(::toSavedMessage)
    }

    /** 30일 보관 기간이 지난 메시지를 삭제하고 삭제 건수를 돌려준다 */
    @Transactional
    fun deleteExpired(): Int {
        val cutoff = clock.instant().minus(LobbyChatPolicy.RETENTION)
        return chatMessageRepository.deleteExpired(cutoff)
    }

    private fun existingResult(
        memberId: Long,
        record: LobbyChatMessageRecord,
    ): CreateChatMessageResult {
        if (record.senderMemberId != memberId) {
            return CreateChatMessageResult.RequestIdConflict
        }
        return CreateChatMessageResult.Saved(toSavedMessage(record))
    }

    private fun toSavedMessage(record: LobbyChatMessageRecord): SavedChatMessage {
        val replyTarget =
            record.replyTargetMessageId?.let { targetId ->
                SavedChatReply(
                    messageId = targetId,
                    senderNickname =
                        LobbyChatPolicy.displayNickname(
                            record.replyTargetSenderStatus,
                            record.replyTargetSenderNickname,
                        ),
                    text = if (record.replyTargetDeletedAt == null) checkNotNull(record.replyTargetText) else LobbyChatPolicy.DELETED_TEXT,
                )
            }
        return SavedChatMessage(
            messageId = record.id,
            senderMemberId = record.senderMemberId,
            senderNickname = LobbyChatPolicy.displayNickname(record.senderStatus, record.senderNickname),
            senderAvatarId = record.senderAvatarId,
            text = record.text,
            createdAt = record.createdAt,
            replyTarget = replyTarget,
        )
    }
}
