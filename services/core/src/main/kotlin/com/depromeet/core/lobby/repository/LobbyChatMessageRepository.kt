package com.depromeet.core.lobby.repository

import com.depromeet.core.lobby.domain.LobbyChatMessage
import org.springframework.data.jpa.repository.JpaRepository
import org.springframework.data.jpa.repository.Modifying
import org.springframework.data.jpa.repository.Query
import java.time.Instant
import java.util.UUID

/** 발신자·답장 원본을 함께 읽은 월드 채팅 한 건 */
interface LobbyChatMessageRecord {
    val id: Long
    val senderMemberId: Long
    val senderStatus: String
    val senderNickname: String?
    val senderAvatarId: Int?
    val text: String
    val createdAt: Instant
    val replyTargetMessageId: Long?
    val replyTargetSenderStatus: String?
    val replyTargetSenderNickname: String?
    val replyTargetText: String?
    val replyTargetDeletedAt: Instant?
}

/** 답장 원본 조회 결과 */
interface ReplyTargetRecord {
    val id: Long
    val senderStatus: String
    val senderNickname: String?
    val text: String
}

interface LobbyChatMessageRepository : JpaRepository<LobbyChatMessage, Long> {
    /**
     * 월드 채팅 메시지를 넣는다. 같은 `request_id`가 이미 있으면 아무것도 하지 않고 null을 준다.
     */
    @Query(
        value =
            """
            INSERT INTO lobby_chat_message (
                sender_member_id,
                text,
                reply_target_message_id,
                request_id,
                created_at
            )
            VALUES (:senderMemberId, :text, :replyTargetMessageId, :requestId, :now)
            ON CONFLICT (request_id) DO NOTHING
            RETURNING id
            """,
        nativeQuery = true,
    )
    fun insertIfAbsent(
        senderMemberId: Long,
        text: String,
        replyTargetMessageId: Long?,
        requestId: UUID,
        now: Instant,
    ): Long?

    /** `request_id`로 기존 채팅 메시지를 발신자·답장 원본과 함께 읽는다. 멱등성 재시도 응답에 쓴다 */
    @Query(
        value =
            """
            SELECT m.id AS id,
                   m.sender_member_id AS senderMemberId,
                   sm.status AS senderStatus,
                   sm.nickname AS senderNickname,
                   sm.avatar_id AS senderAvatarId,
                   m.text AS text,
                   m.created_at AS createdAt,
                   rt.id AS replyTargetMessageId,
                   rtm.status AS replyTargetSenderStatus,
                   rtm.nickname AS replyTargetSenderNickname,
                   rt.text AS replyTargetText,
                   rt.deleted_at AS replyTargetDeletedAt
            FROM lobby_chat_message m
            JOIN member sm ON sm.id = m.sender_member_id
            LEFT JOIN lobby_chat_message rt ON rt.id = m.reply_target_message_id
            LEFT JOIN member rtm ON rtm.id = rt.sender_member_id
            WHERE m.request_id = :requestId
            """,
        nativeQuery = true,
    )
    fun findByRequestIdWithDetails(requestId: UUID): LobbyChatMessageRecord?

    /** 30일 보관 기간 안의 삭제되지 않은 답장 원본 메시지를 발신자 정보와 함께 읽는다 */
    @Query(
        value =
            """
            SELECT m.id AS id,
                   sm.status AS senderStatus,
                   sm.nickname AS senderNickname,
                   m.text AS text
            FROM lobby_chat_message m
            JOIN member sm ON sm.id = m.sender_member_id
            WHERE m.id = :id
              AND m.created_at >= :cutoff
              AND m.deleted_at IS NULL
            """,
        nativeQuery = true,
    )
    fun findActiveReplyTarget(
        id: Long,
        cutoff: Instant,
    ): ReplyTargetRecord?

    /**
     * 30일 보관 기간 안의 최근 메시지를 최신순으로 [limit]건 읽는다. 운영자가 지운 메시지는 뺀다.
     * 답장 원본에도 동일한 30일 조건을 걸어 삭제 배치 실행 전에도 만료된 원본 본문을 노출하지 않는다 (LOB-06).
     */
    @Query(
        value =
            """
            SELECT m.id AS id,
                   m.sender_member_id AS senderMemberId,
                   sm.status AS senderStatus,
                   sm.nickname AS senderNickname,
                   sm.avatar_id AS senderAvatarId,
                   m.text AS text,
                   m.created_at AS createdAt,
                   rt.id AS replyTargetMessageId,
                   rtm.status AS replyTargetSenderStatus,
                   rtm.nickname AS replyTargetSenderNickname,
                   rt.text AS replyTargetText,
                   rt.deleted_at AS replyTargetDeletedAt
            FROM lobby_chat_message m
            JOIN member sm ON sm.id = m.sender_member_id
            LEFT JOIN lobby_chat_message rt ON rt.id = m.reply_target_message_id AND rt.created_at >= :cutoff
            LEFT JOIN member rtm ON rtm.id = rt.sender_member_id
            WHERE m.created_at >= :cutoff AND m.deleted_at IS NULL
            ORDER BY m.created_at DESC, m.id DESC
            LIMIT :limit
            """,
        nativeQuery = true,
    )
    fun findRecentWithDetails(
        cutoff: Instant,
        limit: Int,
    ): List<LobbyChatMessageRecord>

    /** 30일 보관 기간이 지난 메시지를 삭제한다. 참조하는 답장 행은 ON DELETE SET NULL로 정리된다 */
    @Modifying
    @Query(
        value = "DELETE FROM lobby_chat_message WHERE created_at < :cutoff",
        nativeQuery = true,
    )
    fun deleteExpired(cutoff: Instant): Int
}
