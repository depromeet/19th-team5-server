package com.depromeet.core.lobby.grpc

import com.depromeet.core.lobby.domain.LobbyChatPolicy
import com.depromeet.core.lobby.grpc.v1.ChatMessage
import com.depromeet.core.lobby.grpc.v1.ChatReply
import com.depromeet.core.lobby.grpc.v1.CreateChatMessageRequest
import com.depromeet.core.lobby.grpc.v1.GetMemberRequest
import com.depromeet.core.lobby.grpc.v1.LobbyServiceGrpc
import com.depromeet.core.lobby.grpc.v1.Member
import com.depromeet.core.lobby.service.CreateChatMessageResult
import com.depromeet.core.lobby.service.LobbyChatService
import com.depromeet.core.lobby.service.LobbyMemberLookup
import com.depromeet.core.lobby.service.LobbyMemberProfile
import com.depromeet.core.lobby.service.LobbyMemberService
import com.depromeet.core.lobby.service.SavedChatMessage
import com.depromeet.core.member.domain.CareerLevel
import com.google.protobuf.Timestamp
import io.grpc.Status
import io.grpc.stub.StreamObserver
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/**
 * realtime이 부르는 LobbyService (RFC-0003, docs/design/lobby.md, docs/design/core-grpc.md).
 * 요청 검사와 gRPC 상태 변환만 여기서 하고, 조회는 [LobbyMemberService]가, 채팅 저장은 [LobbyChatService]가 한다.
 */
@Service
class LobbyGrpcService(
    private val lobbyMemberService: LobbyMemberService,
    private val lobbyChatService: LobbyChatService,
) : LobbyServiceGrpc.LobbyServiceImplBase() {
    override fun getMember(
        request: GetMemberRequest,
        responseObserver: StreamObserver<Member>,
    ) {
        val memberId = memberResourceIdOf(request.name, responseObserver) ?: return
        when (val lookup = lobbyMemberService.find(memberId)) {
            LobbyMemberLookup.NotFound -> {
                responseObserver.onError(Status.NOT_FOUND.withDescription("member not found").asRuntimeException())
            }

            LobbyMemberLookup.OnboardingIncomplete -> {
                responseObserver.onError(Status.FAILED_PRECONDITION.withDescription("member onboarding incomplete").asRuntimeException())
            }

            is LobbyMemberLookup.Found -> {
                responseObserver.onNext(toMemberProto(request.name, lookup.profile))
                responseObserver.onCompleted()
            }
        }
    }

    override fun createChatMessage(
        request: CreateChatMessageRequest,
        responseObserver: StreamObserver<ChatMessage>,
    ) {
        if (!request.hasChatMessage()) {
            invalid("chat_message is required", responseObserver)
            return
        }
        val msg = request.chatMessage
        val memberId = positiveIdOf("member_id", msg.memberId, responseObserver) ?: return
        if (!LobbyChatPolicy.isValidText(msg.text)) {
            invalid("text must be 1 to 200 visible characters without control characters", responseObserver)
            return
        }
        val replyTargetId =
            if (msg.replyTargetMessageId.isNotEmpty()) {
                val match = POSITIVE_INT.matchEntire(msg.replyTargetMessageId)
                if (match == null) {
                    invalid("reply_target_message_id must be a positive integer", responseObserver)
                    return
                }
                val parsed = msg.replyTargetMessageId.toLongOrNull()
                if (parsed == null) {
                    responseObserver.onError(Status.NOT_FOUND.withDescription("reply target not found").asRuntimeException())
                    return
                }
                parsed
            } else {
                null
            }
        val requestId = uuidOf(request.requestId, responseObserver) ?: return

        when (val result = lobbyChatService.create(memberId, msg.text, replyTargetId, requestId)) {
            is CreateChatMessageResult.Saved -> {
                responseObserver.onNext(toChatMessageProto(result.message))
                responseObserver.onCompleted()
            }

            CreateChatMessageResult.SenderNotAllowed -> {
                responseObserver.onError(Status.PERMISSION_DENIED.withDescription("sender not permitted").asRuntimeException())
            }

            CreateChatMessageResult.ReplyTargetNotFound -> {
                responseObserver.onError(Status.NOT_FOUND.withDescription("reply target not found").asRuntimeException())
            }

            CreateChatMessageResult.RequestIdConflict -> {
                responseObserver.onError(
                    Status.FAILED_PRECONDITION.withDescription("request_id belongs to another member").asRuntimeException(),
                )
            }
        }
    }

    private fun memberResourceIdOf(
        name: String,
        responseObserver: StreamObserver<*>,
    ): Long? {
        val match = MEMBER_NAME.matchEntire(name)
        if (match == null) {
            invalid("name must be members/{member}", responseObserver)
            return null
        }
        val memberId = match.groupValues[1].toLongOrNull()
        if (memberId == null) {
            responseObserver.onError(Status.NOT_FOUND.withDescription("member not found").asRuntimeException())
        }
        return memberId
    }

    private fun positiveIdOf(
        field: String,
        raw: String,
        responseObserver: StreamObserver<*>,
    ): Long? {
        val id = raw.takeIf { POSITIVE_INT.matches(it) }?.toLongOrNull()
        if (id == null) invalid("$field must be a positive integer", responseObserver)
        return id
    }

    private fun uuidOf(
        raw: String,
        responseObserver: StreamObserver<*>,
    ): UUID? {
        if (raw.length != 36) {
            invalid("request_id must be a valid UUID", responseObserver)
            return null
        }
        return runCatching { UUID.fromString(raw) }.getOrElse {
            invalid("request_id must be a valid UUID", responseObserver)
            null
        }
    }

    private fun invalid(
        description: String,
        responseObserver: StreamObserver<*>,
    ) {
        responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(description).asRuntimeException())
    }

    private fun toMemberProto(
        name: String,
        profile: LobbyMemberProfile,
    ): Member =
        Member
            .newBuilder()
            .setName(name)
            .setNickname(profile.nickname)
            .setAvatarId(profile.avatarId)
            .setCareerLevel(toProtoCareerLevel(profile.careerLevel))
            .setIntervieweeCount(profile.intervieweeCount)
            .setInterviewerCount(profile.interviewerCount)
            .build()

    private fun toProtoCareerLevel(careerLevel: CareerLevel?): Member.CareerLevel =
        when (careerLevel) {
            null -> Member.CareerLevel.CAREER_LEVEL_UNSPECIFIED
            CareerLevel.UNDER_1Y -> Member.CareerLevel.UNDER_1Y
            CareerLevel.Y1_TO_3 -> Member.CareerLevel.Y1_TO_3
            CareerLevel.OVER_3Y -> Member.CareerLevel.OVER_3Y
        }

    private fun toChatMessageProto(saved: SavedChatMessage): ChatMessage =
        ChatMessage
            .newBuilder()
            .setName("chatMessages/${saved.messageId}")
            .setMessageId(saved.messageId.toString())
            .setSenderNickname(saved.senderNickname)
            .setText(saved.text)
            .setCreateTime(toTimestamp(saved.createdAt))
            .apply {
                saved.senderAvatarId?.let { setSenderAvatarId(it) }
                saved.replyTarget?.let { target ->
                    setReplyTarget(
                        ChatReply
                            .newBuilder()
                            .setMessageId(target.messageId.toString())
                            .setSenderNickname(target.senderNickname)
                            .setText(target.text)
                            .build(),
                    )
                }
            }.build()

    private fun toTimestamp(instant: Instant): Timestamp =
        Timestamp
            .newBuilder()
            .setSeconds(instant.epochSecond)
            .setNanos(instant.nano)
            .build()

    private companion object {
        val MEMBER_NAME = Regex("^members/([1-9][0-9]{0,18})$")
        val POSITIVE_INT = Regex("^[1-9][0-9]{0,18}$")
    }
}
