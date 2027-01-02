package com.depromeet.core.reservation.service

import com.depromeet.core.global.error.BusinessException
import com.depromeet.core.global.error.ErrorCode
import com.depromeet.core.global.storage.PresignedUpload
import com.depromeet.core.member.service.MemberService
import com.depromeet.core.reservation.domain.AnswerRecording
import com.depromeet.core.reservation.domain.RecordingPolicy
import com.depromeet.core.reservation.domain.ReservationRole
import com.depromeet.core.reservation.domain.ReservationStatus
import com.depromeet.core.reservation.repository.AnswerRecordingRepository
import com.depromeet.core.reservation.repository.AskedQuestionRepository
import com.depromeet.core.reservation.repository.ReservationRepository
import com.depromeet.core.reservation.repository.ReservationWithRoom
import com.depromeet.core.reservation.storage.RecordingProperties
import com.depromeet.core.reservation.storage.RecordingStorage
import org.slf4j.LoggerFactory
import org.springframework.data.repository.findByIdOrNull
import org.springframework.stereotype.Service
import org.springframework.transaction.PlatformTransactionManager
import org.springframework.transaction.support.TransactionSynchronization
import org.springframework.transaction.support.TransactionSynchronizationManager
import org.springframework.transaction.support.TransactionTemplate
import java.time.Clock

/** 업로드를 시작한 결과. [upload]의 URL은 서명이 들어 있어 로그에 남기지 않는다 */
data class RecordingStart(
    val recording: AnswerRecording,
    val upload: PresignedUpload,
)

/**
 * 답변 녹음 업로드의 시작과 완료 (docs/design/answer-recording.md, ADR-0071).
 *
 * - 내 면접자 예약이 받은 질문만 다룬다. 남의 것과 없는 것은 같은 404다
 * - 저장소 호출은 DB 트랜잭션과 잠금 밖에서 한다
 * - 시작은 같은 질문의 행을 갈아 끼우므로 회원 행을 FOR UPDATE로, 완료는 FOR SHARE로 잠근다 (ADR-0035)
 */
@Service
class AnswerRecordingService(
    private val recordingRepository: AnswerRecordingRepository,
    private val askedQuestionRepository: AskedQuestionRepository,
    private val reservationRepository: ReservationRepository,
    private val memberService: MemberService,
    private val storage: RecordingStorage,
    private val properties: RecordingProperties,
    private val clock: Clock,
    transactionManager: PlatformTransactionManager,
) {
    private val log = LoggerFactory.getLogger(javaClass)
    private val transaction = TransactionTemplate(transactionManager)

    fun start(
        memberId: Long,
        reservationId: Long,
        questionId: Long,
        contentType: String,
        sizeBytes: Long,
        durationSeconds: Int,
    ): RecordingStart {
        val type = RecordingPolicy.contentTypeOf(contentType) ?: throw BusinessException(ErrorCode.INVALID_RECORDING_TYPE)
        if (sizeBytes < 1 || !RecordingPolicy.isValidDuration(durationSeconds)) throw BusinessException(ErrorCode.INVALID_REQUEST)
        if (sizeBytes > properties.maxFileBytes) throw BusinessException(ErrorCode.RECORDING_TOO_LARGE)

        val (recording, replacedKeys) =
            checkNotNull(
                transaction.execute {
                    memberService.lockForCountedDocumentWrite(memberId)
                    val found = requireMyQuestion(memberId, reservationId, questionId)
                    val now = clock.instant()
                    val room = found.room
                    if (!RecordingPolicy.isUploadOpen(room.scheduledEndsAt, room.finishedAt, now, properties.uploadWindow)) {
                        throw BusinessException(ErrorCode.RECORDING_UPLOAD_CLOSED)
                    }
                    val previous = recordingRepository.findByIdOrNull(questionId)
                    if (previous?.isComplete == true) throw BusinessException(ErrorCode.RECORDING_ALREADY_UPLOADED)
                    val replaced = previous?.let { keysOf(it.objectKey) }.orEmpty()
                    if (previous != null) {
                        recordingRepository.delete(previous)
                        recordingRepository.flush()
                    }
                    val created =
                        recordingRepository.save(
                            AnswerRecording(
                                questionId,
                                RecordingPolicy.objectKey(type),
                                type,
                                sizeBytes,
                                durationSeconds,
                                now,
                                properties.pendingTtl,
                            ),
                        )
                    created to replaced
                },
            )
        storage.deleteQuietly(replacedKeys)
        val upload = storage.presignUpload(RecordingPolicy.uploadKey(recording.objectKey), type, sizeBytes)
        return RecordingStart(recording, upload)
    }

    fun complete(
        memberId: Long,
        reservationId: Long,
        questionId: Long,
    ): AnswerRecording {
        // 탈퇴하면 행이 지워져 404가 먼저 나오므로, 탈퇴한 회원의 토큰은 여기서 401로 거절한다
        memberService.getActive(memberId)
        requireMyQuestion(memberId, reservationId, questionId)
        val pending = recordingRepository.findByIdOrNull(questionId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        if (pending.isComplete) return pending
        if (pending.isExpiredPending(clock.instant())) throw BusinessException(ErrorCode.NOT_FOUND)

        val uploadKey = RecordingPolicy.uploadKey(pending.objectKey)
        val stored =
            storage.inspect(uploadKey)
                ?: return completedByAnotherRequest(questionId) ?: throw BusinessException(ErrorCode.RECORDING_UPLOAD_INCOMPLETE)
        if (stored.sizeBytes != pending.sizeBytes || !RecordingPolicy.matchesFormat(pending.contentType, stored.head)) {
            val deleted =
                checkNotNull(
                    transaction.execute {
                        memberService.lockForDocumentWrite(memberId)
                        recordingRepository.deletePending(questionId, pending.objectKey)
                    },
                )
            if (deleted == 0) return completedByAnotherRequest(questionId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
            log.info("질문 {}의 녹음 검증 실패: 선언한 크기나 형식과 달라 지웁니다", questionId)
            storage.deleteQuietly(keysOf(pending.objectKey))
            throw BusinessException(ErrorCode.INVALID_RECORDING_TYPE)
        }

        if (!storage.copyIfUnchanged(uploadKey, pending.objectKey, stored.etag)) {
            return completedByAnotherRequest(questionId) ?: throw BusinessException(ErrorCode.RECORDING_UPLOAD_INCOMPLETE)
        }

        val completed =
            try {
                markComplete(memberId, questionId, pending.objectKey)
            } catch (e: BusinessException) {
                // 복사하는 사이 탈퇴·재시작·만료됐다. 행이 가리키지 않는 음성 파일을 남기지 않는다 (MEM-13)
                storage.deleteQuietly(listOf(pending.objectKey))
                throw e
            }
        storage.deleteQuietly(listOf(uploadKey))
        return completed
    }

    private fun markComplete(
        memberId: Long,
        questionId: Long,
        objectKey: String,
    ): AnswerRecording =
        checkNotNull(
            transaction.execute {
                memberService.lockForDocumentWrite(memberId)
                recordingRepository.markComplete(questionId, objectKey, clock.instant())
                recordingRepository
                    .findByIdOrNull(questionId)
                    ?.takeIf { it.objectKey == objectKey && it.isComplete }
                    ?: throw BusinessException(ErrorCode.NOT_FOUND)
            },
        )

    private fun completedByAnotherRequest(questionId: Long): AnswerRecording? =
        recordingRepository.findByIdOrNull(questionId)?.takeIf { it.isComplete }

    /** 탈퇴 트랜잭션 안에서 부른다. 행은 지금, 객체는 커밋된 뒤에 지운다 */
    fun deleteAllOf(memberId: Long) {
        val recordings = recordingRepository.findAllByMember(memberId)
        if (recordings.isEmpty()) return
        val keys = recordings.flatMap { keysOf(it.objectKey) }
        recordingRepository.deleteAllInBatch(recordings)
        check(TransactionSynchronizationManager.isSynchronizationActive()) { "탈퇴 트랜잭션 안에서 불러야 한다" }
        TransactionSynchronizationManager.registerSynchronization(
            object : TransactionSynchronization {
                override fun afterCommit() = storage.deleteQuietly(keys)
            },
        )
    }

    private fun requireMyQuestion(
        memberId: Long,
        reservationId: Long,
        questionId: Long,
    ): ReservationWithRoom {
        val found = reservationRepository.findWithRoom(reservationId, memberId) ?: throw BusinessException(ErrorCode.NOT_FOUND)
        val reservation = found.reservation
        if (reservation.role != ReservationRole.INTERVIEWEE || reservation.status == ReservationStatus.CANCELED) {
            throw BusinessException(ErrorCode.NOT_FOUND)
        }
        val question = askedQuestionRepository.findByIdOrNull(questionId)
        if (question?.intervieweeReservationId != reservationId) throw BusinessException(ErrorCode.NOT_FOUND)
        return found
    }

    private fun keysOf(objectKey: String): List<String> = listOf(objectKey, RecordingPolicy.uploadKey(objectKey))
}
