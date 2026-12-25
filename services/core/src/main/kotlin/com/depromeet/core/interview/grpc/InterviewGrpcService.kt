package com.depromeet.core.interview.grpc

import com.depromeet.core.interview.grpc.v1.CancelInterviewRequest
import com.depromeet.core.interview.grpc.v1.CancelInterviewResponse
import com.depromeet.core.interview.grpc.v1.CreateInterviewQuestionRequest
import com.depromeet.core.interview.grpc.v1.FinishInterviewRequest
import com.depromeet.core.interview.grpc.v1.FinishInterviewResponse
import com.depromeet.core.interview.grpc.v1.GetInterviewRequest
import com.depromeet.core.interview.grpc.v1.Interview
import com.depromeet.core.interview.grpc.v1.InterviewQuestion
import com.depromeet.core.interview.grpc.v1.InterviewServiceGrpc
import com.depromeet.core.interview.grpc.v1.Participant
import com.depromeet.core.interview.grpc.v1.RecordAttendanceRequest
import com.depromeet.core.interview.grpc.v1.RecordAttendanceResponse
import com.depromeet.core.interview.grpc.v1.ReportDropoutRequest
import com.depromeet.core.interview.grpc.v1.ReportDropoutResponse
import com.depromeet.core.interview.service.InterviewInfo
import com.depromeet.core.interview.service.InterviewLookup
import com.depromeet.core.interview.service.InterviewQueryService
import com.depromeet.core.member.domain.CareerLevel
import com.depromeet.core.reservation.domain.InterviewQuestionPolicy
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ScheduleType
import com.depromeet.core.reservation.service.AskedQuestionService
import com.depromeet.core.reservation.service.CreateQuestionResult
import com.depromeet.core.reservation.service.InterviewLifecycleService
import com.depromeet.core.reservation.service.LifecycleResult
import com.depromeet.core.reservation.service.SavedAskedQuestion
import com.google.protobuf.Duration
import com.google.protobuf.Timestamp
import io.grpc.Status
import io.grpc.stub.StreamObserver
import org.springframework.stereotype.Service
import java.time.Instant
import java.util.UUID

/**
 * realtime이 부르는 InterviewService (ADR-0030, docs/design/core-grpc.md).
 * 요청 검사와 gRPC 상태 변환만 여기서 하고, 조회는 [InterviewQueryService]가, 수명 주기는 [InterviewLifecycleService]가,
 * 실시간 질문 저장은 [AskedQuestionService]가 한다.
 */
@Service
class InterviewGrpcService(
    private val queryService: InterviewQueryService,
    private val lifecycleService: InterviewLifecycleService,
    private val askedQuestionService: AskedQuestionService,
) : InterviewServiceGrpc.InterviewServiceImplBase() {
    override fun getInterview(
        request: GetInterviewRequest,
        responseObserver: StreamObserver<Interview>,
    ) {
        val roomId = roomIdOf(request.name, responseObserver) ?: return
        when (val lookup = queryService.find(roomId)) {
            InterviewLookup.NotFound -> {
                responseObserver.onError(Status.NOT_FOUND.withDescription("interview not found").asRuntimeException())
            }

            InterviewLookup.Closed -> {
                responseObserver.onError(Status.FAILED_PRECONDITION.withDescription("interview canceled or finished").asRuntimeException())
            }

            is InterviewLookup.Found -> {
                responseObserver.onNext(toProto(request.name, lookup.info))
                responseObserver.onCompleted()
            }
        }
    }

    override fun recordAttendance(
        request: RecordAttendanceRequest,
        responseObserver: StreamObserver<RecordAttendanceResponse>,
    ) {
        val roomId = roomIdOf(request.name, responseObserver) ?: return
        val memberId = memberIdOf(request.memberId, responseObserver) ?: return
        val attendTime = timeOf("attend_time", request.hasAttendTime(), request.attendTime, responseObserver) ?: return
        val result = lifecycleService.recordAttendance(roomId, memberId, attendTime)
        reply(result, RecordAttendanceResponse.getDefaultInstance(), responseObserver)
    }

    override fun reportDropout(
        request: ReportDropoutRequest,
        responseObserver: StreamObserver<ReportDropoutResponse>,
    ) {
        val roomId = roomIdOf(request.name, responseObserver) ?: return
        val memberId = memberIdOf(request.memberId, responseObserver) ?: return
        val dropoutTime = timeOf("dropout_time", request.hasDropoutTime(), request.dropoutTime, responseObserver) ?: return
        val result = lifecycleService.reportDropout(roomId, memberId, dropoutTime)
        reply(result, ReportDropoutResponse.getDefaultInstance(), responseObserver)
    }

    override fun finishInterview(
        request: FinishInterviewRequest,
        responseObserver: StreamObserver<FinishInterviewResponse>,
    ) {
        val roomId = roomIdOf(request.name, responseObserver) ?: return
        val finishTime = timeOf("finish_time", request.hasFinishTime(), request.finishTime, responseObserver) ?: return
        reply(lifecycleService.finish(roomId, finishTime), FinishInterviewResponse.getDefaultInstance(), responseObserver)
    }

    override fun cancelInterview(
        request: CancelInterviewRequest,
        responseObserver: StreamObserver<CancelInterviewResponse>,
    ) {
        val roomId = roomIdOf(request.name, responseObserver) ?: return
        if (request.reason == CancelInterviewRequest.Reason.REASON_UNSPECIFIED) {
            invalid("reason is required", responseObserver)
            return
        }
        val cancelTime = timeOf("cancel_time", request.hasCancelTime(), request.cancelTime, responseObserver) ?: return
        reply(lifecycleService.cancel(roomId, cancelTime), CancelInterviewResponse.getDefaultInstance(), responseObserver)
    }

    override fun createInterviewQuestion(
        request: CreateInterviewQuestionRequest,
        responseObserver: StreamObserver<InterviewQuestion>,
    ) {
        val roomId = roomIdOf(request.parent, responseObserver) ?: return
        if (!request.hasInterviewQuestion()) {
            invalid("interview_question is required", responseObserver)
            return
        }
        val q = request.interviewQuestion
        val interviewerMemberId = memberIdOf("interviewer_member_id", q.interviewerMemberId, responseObserver) ?: return
        val targetMemberId = memberIdOf("target_member_id", q.targetMemberId, responseObserver) ?: return
        if (interviewerMemberId == targetMemberId) {
            invalid("interviewer_member_id and target_member_id must differ", responseObserver)
            return
        }
        if (!InterviewQuestionPolicy.isValidQuestion(q.text)) {
            invalid("text must be 1 to 200 visible characters without control characters", responseObserver)
            return
        }
        val askTime = timeOf("ask_time", q.hasAskTime(), q.askTime, responseObserver) ?: return
        val requestId = uuidOf(request.requestId, responseObserver) ?: return

        when (val result = askedQuestionService.create(roomId, interviewerMemberId, targetMemberId, q.text, askTime, requestId)) {
            is CreateQuestionResult.Saved -> {
                responseObserver.onNext(toQuestionProto(result.question))
                responseObserver.onCompleted()
            }

            CreateQuestionResult.NotFound -> {
                responseObserver.onError(Status.NOT_FOUND.withDescription("interview or reservation not found").asRuntimeException())
            }

            CreateQuestionResult.Closed -> {
                responseObserver.onError(Status.FAILED_PRECONDITION.withDescription("interview closed").asRuntimeException())
            }
        }
    }

    /** `interviews/{interview}`의 방 ID. 틀렸으면 오류를 보내고 null */
    private fun roomIdOf(
        name: String,
        responseObserver: StreamObserver<*>,
    ): Long? {
        val match = NAME.matchEntire(name)
        if (match == null) {
            invalid("name must be interviews/{interview}", responseObserver)
            return null
        }
        // 형식은 맞지만 Long에 들어가지 않는 값은 있을 수 없는 방이다
        val roomId = match.groupValues[1].toLongOrNull()
        if (roomId == null) {
            responseObserver.onError(Status.NOT_FOUND.withDescription("interview not found").asRuntimeException())
        }
        return roomId
    }

    private fun memberIdOf(
        memberId: String,
        responseObserver: StreamObserver<*>,
    ): Long? = memberIdOf("member_id", memberId, responseObserver)

    private fun memberIdOf(
        field: String,
        memberId: String,
        responseObserver: StreamObserver<*>,
    ): Long? {
        val id = memberId.toLongOrNull()?.takeIf { it > 0 }
        if (id == null) invalid("$field must be a positive integer", responseObserver)
        return id
    }

    private fun uuidOf(
        raw: String,
        responseObserver: StreamObserver<*>,
    ): UUID? {
        if (!UUID_FORMAT.matches(raw)) {
            invalid("request_id must be a valid UUID", responseObserver)
            return null
        }
        return UUID.fromString(raw)
    }

    private fun timeOf(
        field: String,
        present: Boolean,
        time: Timestamp,
        responseObserver: StreamObserver<*>,
    ): Instant? {
        // google.protobuf.Timestamp가 허용하는 범위: 0001-01-01부터 9999-12-31까지
        if (!present || time.seconds !in TIMESTAMP_SECONDS || time.nanos !in 0..999_999_999) {
            invalid("$field must be a valid timestamp", responseObserver)
            return null
        }
        return Instant.ofEpochSecond(time.seconds, time.nanos.toLong())
    }

    private fun invalid(
        description: String,
        responseObserver: StreamObserver<*>,
    ) = responseObserver.onError(Status.INVALID_ARGUMENT.withDescription(description).asRuntimeException())

    private fun <T> reply(
        result: LifecycleResult,
        response: T,
        responseObserver: StreamObserver<T>,
    ) {
        when (result) {
            LifecycleResult.OK -> {
                responseObserver.onNext(response)
                responseObserver.onCompleted()
            }

            LifecycleResult.NOT_FOUND -> {
                responseObserver.onError(Status.NOT_FOUND.withDescription("interview or reservation not found").asRuntimeException())
            }

            LifecycleResult.CLOSED -> {
                responseObserver.onError(Status.FAILED_PRECONDITION.withDescription("interview closed").asRuntimeException())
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
            .setWaitingRoomOpenTime(
                Timestamp
                    .newBuilder()
                    .setSeconds(info.waitingRoomOpensAt.epochSecond)
                    .setNanos(info.waitingRoomOpensAt.nano),
            ).setScheduleType(
                when (info.scheduleType) {
                    ScheduleType.REGULAR -> Interview.ScheduleType.REGULAR
                    ScheduleType.ON_DEMAND -> Interview.ScheduleType.ON_DEMAND
                },
            ).apply {
                info.startsAt?.let {
                    startTime =
                        Timestamp
                            .newBuilder()
                            .setSeconds(it.epochSecond)
                            .setNanos(it.nano)
                            .build()
                }
            }.setDuration(Duration.newBuilder().setSeconds(info.duration.seconds).setNanos(info.duration.nano))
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
                        ).setCareerLevel(
                            when (it.careerLevel) {
                                null -> Participant.CareerLevel.CAREER_LEVEL_UNSPECIFIED
                                CareerLevel.UNDER_1Y -> Participant.CareerLevel.UNDER_1Y
                                CareerLevel.Y1_TO_3 -> Participant.CareerLevel.Y1_TO_3
                                CareerLevel.OVER_3Y -> Participant.CareerLevel.OVER_3Y
                            },
                        ).setIntervieweeCount(it.intervieweeCount)
                        .setInterviewerCount(it.interviewerCount)
                        .build()
                },
            ).build()

    private fun toQuestionProto(saved: SavedAskedQuestion): InterviewQuestion =
        InterviewQuestion
            .newBuilder()
            .setName("interviews/${saved.roomId}/questions/${saved.id}")
            .setQuestionId(saved.id.toString())
            .setInterviewerMemberId(saved.interviewerMemberId.toString())
            .setTargetMemberId(saved.targetMemberId.toString())
            .setText(saved.text)
            .setAskTime(Timestamp.newBuilder().setSeconds(saved.askedAt.epochSecond).setNanos(saved.askedAt.nano))
            .build()

    private companion object {
        val NAME = Regex("interviews/([1-9][0-9]{0,18})")
        val UUID_FORMAT = Regex("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}")
        val TIMESTAMP_SECONDS = -62_135_596_800L..253_402_300_799L
    }
}
