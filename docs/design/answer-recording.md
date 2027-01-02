# 답변 녹음 설계

담당: 노을 | 최종 갱신: 2027-01-02

## 개요

면접자의 질문별 답변 녹음을 S3에 저장한다(`INT-14`). 파일은 브라우저가 presigned PUT으로 직접 올리고, core의 `reservation` 모듈은 메타데이터만 둔다([ADR-0071](../adr/0071-interview-upload-answer-recording-with-presigned-put.md)). 이 문서는 업로드와 삭제까지 다룬다. 면접 상세 기록의 조회·재생 API와 면접 기록 목록 응답은 후속 작업이다.

## 목표와 비목표

**목표**

- 면접자 본인의 면접자 예약이 받은 질문에만 녹음을 올린다
- 탈퇴하면 녹음 행과 객체가 지워지고, 탈퇴와 겹친 완료 요청이 객체를 남기지 않는다 (`MEM-13`)

**비목표**

- 녹음 개별 삭제 (정책에 없다)
- 서버 녹음, 오디오 변환, 내용 검사
- 대기실의 녹음 동의 기록 (기획 확인 중)

## 서버별 역할

- core (Kotlin): 업로드 URL 발급, 완료 검증, 탈퇴 삭제
- realtime (Go): 관여하지 않는다. 클라이언트는 `interview.state.currentQuestion.questionId`로 녹음 구간을 나눈다

## 데이터

### `answer_recording` (Flyway V30)

| 컬럼 | 타입 | 비고 |
| --- | --- | --- |
| `asked_question_id` | `BIGINT` PK, FK → `asked_question` | 질문당 한 행 |
| `object_key` | `VARCHAR(200)` NOT NULL UNIQUE | `recordings/{uuid}.webm`(또는 `.mp4`). 업로드 키 `recording-uploads/…`는 이 값에서 만든다 |
| `content_type` | `VARCHAR(32)` NOT NULL | `audio/webm`, `audio/mp4` |
| `size_bytes` | `BIGINT` NOT NULL | 시작 때 선언한 크기 |
| `duration_seconds` | `INTEGER` NOT NULL | 브라우저가 알려 준 길이 |
| `status` | `VARCHAR(16)` NOT NULL | `PENDING`, `COMPLETE` |
| `expires_at` | `TIMESTAMPTZ` NOT NULL | 발급 15분 뒤. 지나면 완료를 받지 않는다 |
| `created_at`, `completed_at` | `TIMESTAMPTZ` | `completed_at`은 `COMPLETE`일 때만 |

## 흐름

```
시작  POST /api/v1/reservations/{reservationId}/questions/{questionId}/recording
      { contentType, sizeBytes, durationSeconds }
1. 입력 검사
2. 트랜잭션: 회원 행 FOR UPDATE → 내 질문 확인 → 업로드 마감 확인
   → 완료한 행이 있으면 409, PENDING 행이 있으면 지우고 새 행 INSERT
3. 커밋 뒤: 앞 업로드의 객체 삭제, presigned PUT 서명 (recording-uploads/ 키, 5분)

업로드  브라우저 → S3  PUT

완료  POST …/recording/complete
1. 내 질문 확인. 이미 COMPLETE면 그대로 200
2. 트랜잭션 밖: HeadObject, 앞 12바이트 읽기. 크기나 형식이 다르면 PENDING 행과 객체를 지우고 400
3. 검증한 ETag와 같을 때만 recordings/ 키로 복사
4. 트랜잭션: 회원 행 FOR SHARE → 같은 object_key의 PENDING을 COMPLETE로
   → 실패하면(그 사이 탈퇴·재시작·만료) 복사한 객체를 지운다
5. 업로드 키 삭제
```

- 시작이 `FOR UPDATE`인 이유: 같은 질문에 시작 요청 둘이 겹치면 둘 다 "행 없음"을 보고 INSERT해 PK 충돌(500)이 난다
- 탈퇴: 탈퇴 트랜잭션에서 그 회원이 면접자로 답한 행을 지우고, 커밋 뒤 완료 키와 업로드 키를 지운다

### 입력 규칙

| 필드 | 규칙 |
| --- | --- |
| `contentType` | `audio/webm` 또는 `audio/mp4`. `;codecs=…`는 떼고 본다. 업로드에는 응답의 `headers` 값을 쓴다 |
| `sizeBytes` | 1 이상 30MB 이하 |
| `durationSeconds` | 1~1800 |

업로드 시작은 면접 종료(조기 종료 반영) 24시간 뒤까지 받는다. 크기, 길이, 마감 값은 개발 임시값이다.

## 설정

| 설정 | 기본값 | 비고 |
| --- | --- | --- |
| `recording.bucket` | `recording` | 녹음 전용 버킷 |
| `recording.max-file-bytes` | 30MB | |
| `recording.upload-window` | 24h | |

S3 연결(endpoint, 리전, 자격 증명, CORS origin)은 포트폴리오와 함께 `portfolio.storage.*`를 쓴다([서류 설계](resume.md) 「S3 설정」). 운영 버킷은 비공개로 만들고, 같은 CORS와 `recording-uploads/`를 1일 뒤 지우는 수명 규칙을 건다.

## API

요청·응답은 [REST API 명세](../api/recording.md).

## 테스트

| 종류 | 무엇을 보나 | 파일 |
| --- | --- | --- |
| 단위 | 형식, 컨테이너 머리, 길이, 키, 업로드 마감 | `reservation/domain/RecordingPolicyTest.kt` |
| API·통합 | 시작→업로드→완료, 덮어쓰기 금지, 남의 질문, 마감, 탈퇴 (실제 SeaweedFS) | `reservation/AnswerRecordingApiTest.kt` |
| 동시성 | 완료 중 탈퇴·재시작이 객체를 남기지 않는다 | `reservation/service/AnswerRecordingServiceRaceTest.kt` |

## 관련 결정

- [RFC-0006](../rfc/0006-interview-server-answer-recording.md), [ADR-0071](../adr/0071-interview-upload-answer-recording-with-presigned-put.md)
- [ADR-0035](../adr/0035-resume-lock-member-row-before-writing-documents.md) (회원 행 잠금)
