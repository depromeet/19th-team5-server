package com.depromeet.core.lobby.web

import com.depromeet.core.lobby.service.SavedChatMessage
import com.depromeet.core.lobby.service.SavedChatReply
import io.swagger.v3.oas.annotations.media.Schema
import java.time.Instant

@Schema(description = "로비 월드 채팅 최근 이력 응답")
data class LobbyChatMessagesResponse(
    @field:Schema(description = "최근 30일 이내 메시지 중 최신 최대 50건 (오래된 것부터 시간 오름차순)")
    val items: List<LobbyChatMessageResponse>,
)

@Schema(description = "로비 월드 채팅 메시지 한 건")
data class LobbyChatMessageResponse(
    @field:Schema(description = "메시지 ID (WebSocket chat.message.messageId와 동일한 문자열)", example = "101")
    val messageId: String,
    @field:Schema(description = "발신자 닉네임 (탈퇴 회원은 \"탈퇴한 사용자\")", example = "모잉")
    val senderNickname: String,
    @field:Schema(description = "발신자 아바타 번호 (탈퇴 회원은 null)", example = "1", nullable = true)
    val senderAvatarId: Int?,
    @field:Schema(description = "메시지 본문", example = "안녕하세요!")
    val text: String,
    @field:Schema(description = "전송 시각 (RFC 3339 UTC)", example = "2026-12-20T12:34:56.789Z")
    val sentAt: Instant,
    @field:Schema(description = "답장 원본 스냅샷 (답장이 아니거나 원본이 30일 만료된 경우 null)", nullable = true)
    val replyTarget: LobbyChatReplyResponse?,
    @field:Schema(description = "조회한 회원이 보낸 메시지인지 (WebSocket chat.message.mine과 같은 뜻)", example = "false")
    val mine: Boolean,
) {
    companion object {
        fun from(
            saved: SavedChatMessage,
            viewerId: Long,
        ): LobbyChatMessageResponse =
            LobbyChatMessageResponse(
                messageId = saved.messageId.toString(),
                senderNickname = saved.senderNickname,
                senderAvatarId = saved.senderAvatarId,
                text = saved.text,
                sentAt = saved.createdAt,
                replyTarget = saved.replyTarget?.let(LobbyChatReplyResponse::from),
                mine = saved.senderMemberId == viewerId,
            )
    }
}

@Schema(description = "채팅 답장 원본 스냅샷")
data class LobbyChatReplyResponse(
    @field:Schema(description = "원본 메시지 ID", example = "100")
    val messageId: String,
    @field:Schema(description = "원본 발신자 닉네임 (탈퇴 회원은 \"탈퇴한 사용자\")", example = "탈퇴한 사용자")
    val senderNickname: String,
    @field:Schema(description = "원본 메시지 본문", example = "반갑습니다")
    val text: String,
) {
    companion object {
        fun from(reply: SavedChatReply): LobbyChatReplyResponse =
            LobbyChatReplyResponse(
                messageId = reply.messageId.toString(),
                senderNickname = reply.senderNickname,
                text = reply.text,
            )
    }
}
