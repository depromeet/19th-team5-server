# 면접 답변 녹음을 서버에 저장한다

상태: 승인 | 작성: 노을 | 2027-01-02 | 대상: [design/answer-recording.md](../design/answer-recording.md)

## 문제

정책 `INT-14`가 답변 녹음을 클라이언트 로컬 저장에서 서버 저장으로 바꿨다(#190). 면접자는 면접 종료 후 마이페이지에서 질문별로 다시 듣고, 녹음은 탈퇴 전까지 남아야 한다. 지금 서버에는 녹음을 받을 API, 저장소, 메타데이터가 없다.

## 제안

브라우저가 질문별로 녹음한 파일 하나를 presigned PUT으로 S3에 직접 올린다([ADR-0071](../adr/0071-interview-upload-answer-recording-with-presigned-put.md)). 포트폴리오 업로드([ADR-0044](../adr/0044-resume-upload-portfolio-with-presigned-put.md))와 같은 2단계다.

1. 출제 시각에 녹음을 시작하고, 다음 질문이나 면접 종료에 끝낸다. 질문 ID는 `interview.state.currentQuestion.questionId`다
2. 업로드 시작 API가 업로드 URL을 주고, 브라우저가 파일을 올린 뒤 완료 API를 부른다
3. core는 `answer_recording`에 질문당 한 행을 두고, 탈퇴하면 행과 객체를 지운다

`realtime`과 `proto/`는 바꾸지 않는다.

## 단점

- 업로드를 끝내기 전에 탭을 닫거나 새로고침하면 브라우저 메모리의 녹음은 사라진다. 서버는 복구할 수 없다
- 파일 길이는 브라우저가 알려 준 값을 저장한다. 서버는 오디오를 해석하지 않는다
- 녹음 전용 버킷과 권한, CORS, 수명 규칙을 운영 환경에 따로 만들어야 한다

## 다른 방법들

- **realtime 음성 서버(SFU)가 직접 녹음**: 브라우저 상태와 무관하게 남는다. realtime에 오디오 파일 작성과 S3 연동, core에 결과를 알리는 계약이 새로 필요해 고르지 않았다
- **core가 파일을 받아 S3에 저장**: API가 하나지만 파일이 core를 거친다. ADR-0044에서 버린 방식이다

## 영향

- core (Kotlin): 테이블 1개, 업로드 API 2개(이 변경), 조회·재생 API(후속), S3 설정 공용화
- realtime (Go): 없음
- 클라이언트: 질문 단위 녹음, 업로드, 버킷 CORS에 맞는 origin

## 미해결 질문

- [ ] 대기실에서 녹음 여부를 고르게 할지, 동의 기록을 서버에 남길지 (기획 확인)
