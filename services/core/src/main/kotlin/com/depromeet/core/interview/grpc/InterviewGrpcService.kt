package com.depromeet.core.interview.grpc

import com.depromeet.core.interview.grpc.v1.GetInterviewRequest
import com.depromeet.core.interview.grpc.v1.Interview
import com.depromeet.core.interview.grpc.v1.InterviewServiceGrpc
import com.depromeet.core.interview.grpc.v1.Participant
import com.depromeet.core.interview.service.InterviewInfo
import com.depromeet.core.interview.service.InterviewLookup
import com.depromeet.core.interview.service.InterviewQueryService
import com.depromeet.core.reservation.domain.ReservationRole
import com.google.protobuf.Duration
import com.google.protobuf.Timestamp
import io.grpc.Status
import io.grpc.stub.StreamObserver
import org.springframework.stereotype.Service

/**
 * realtime이 방을 만들 때 한 번 부르는 GetInterview (ADR-0030, docs/design/core-grpc.md).
 * 이름 검사와 gRPC 상태 변환만 여기서 하고, 조회는 [InterviewQueryService]가 한다.
 */
@Service
class InterviewGrpcService(
    private val queryService: InterviewQueryService,
) : InterviewServiceGrpc.InterviewServiceImplBase() {
    override fun getInterview(
        request: GetInterviewRequest,
        responseObserver: StreamObserver<Interview>,
    ) {
        val match = NAME.matchEntire(request.name)
        if (match == null) {
            responseObserver.onError(Status.INVALID_ARGUMENT.withDescription("name must be interviews/{interview}").asRuntimeException())
            return
        }
        // 형식은 맞지만 Long에 들어가지 않는 값은 있을 수 없는 방이다
        val roomId = match.groupValues[1].toLongOrNull()
        if (roomId == null) {
            responseObserver.onError(Status.NOT_FOUND.withDescription("interview not found").asRuntimeException())
            return
        }
        when (val lookup = queryService.find(roomId)) {
            InterviewLookup.NotFound -> {
                responseObserver.onError(Status.NOT_FOUND.withDescription("interview not found").asRuntimeException())
            }

            InterviewLookup.Canceled -> {
                responseObserver.onError(Status.FAILED_PRECONDITION.withDescription("interview canceled").asRuntimeException())
            }

            is InterviewLookup.Found -> {
                responseObserver.onNext(toProto(request.name, lookup.info))
                responseObserver.onCompleted()
            }
        }
    }

    private fun toProto(
        name: String,
        info: InterviewInfo,
    ): Interview =
        Interview
            .newBuilder()
            .setName(name)
            .setStartTime(Timestamp.newBuilder().setSeconds(info.startsAt.epochSecond).setNanos(info.startsAt.nano))
            .setDuration(Duration.newBuilder().setSeconds(info.duration.seconds).setNanos(info.duration.nano))
            .addAllParticipants(
                info.participants.map {
                    Participant
                        .newBuilder()
                        .setMemberId(it.memberId.toString())
                        .setNickname(it.nickname)
                        .setAvatarId(it.avatarId)
                        .setRole(
                            when (it.role) {
                                ReservationRole.INTERVIEWER -> Participant.Role.INTERVIEWER
                                ReservationRole.INTERVIEWEE -> Participant.Role.INTERVIEWEE
                            },
                        ).build()
                },
            ).build()

    private companion object {
        val NAME = Regex("interviews/([1-9][0-9]{0,18})")
    }
}
