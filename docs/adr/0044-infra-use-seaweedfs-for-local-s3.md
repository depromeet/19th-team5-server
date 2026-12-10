# 로컬 S3는 SeaweedFS로 띄우고, 서명 검증을 켠다

승인 | 2026-12-10 | 관련 RFC: 없음

<!-- 한 번 쓰면 고치지 않는다. 결정이 바뀌면 새 ADR을 쓰고, 이 문서 상태를 "대체됨 → [새 ADR](...)"로만 바꾼다 -->

## 상황

[ADR-0043](0043-resume-upload-portfolio-with-presigned-put.md)이 포트폴리오 PDF를 presigned PUT으로 S3에 직접 올리기로 했다. 개발자 노트북에서도 같은 흐름이 돌아야 하므로 로컬에 S3 호환 서버가 필요하다. 로컬 서버가 갖춰야 할 조건은 다음과 같다.

- presigned PUT/GET을 지원하고, **서명을 검증해** `Content-Length`·`Content-Type` 서명 위반을 거절한다. ADR-0043의 크기 상한이 이 동작에 기대고 있어서, 로컬이 느슨하면 서명 버그를 로컬에서 못 잡는다
- 브라우저가 직접 PUT하므로 버킷 CORS를 설정할 수 있다
- 계정 없이 `docker compose up`으로 뜬다

MinIO는 저장소가 보관(archive) 상태이고 공식 이미지가 중단되었다. LocalStack은 계정과 인증 토큰이 필요하다. 둘은 후보에서 뺐다. 남은 후보 SeaweedFS, Floci, S3Proxy를 같은 시나리오로 시험했다(2026-12-10, boto3, 20MB, 공개 주소 `127.0.0.1`로 서명한 URL).

| 시험 | SeaweedFS 4.57 | Floci 2.6.0 | S3Proxy |
| --- | --- | --- | --- |
| 선언과 다른 크기로 PUT | 403 | 200 | 403 |
| 서명에 없는 `Content-Type`으로 PUT | 403 | 200 | 403 |
| 서명을 바꾼 PUT·GET | 403 | 200 | 403 |
| 만료된 GET | 403 | 403 | 403 |
| 20MB PUT, 앞 5바이트 읽기, 한글 `Content-Disposition` GET | 통과 | 통과 | 통과 |
| 버킷 CORS 설정 API, origin별 응답 | 지원 | 지원 | API 없음, 전역 allow-all 옵션만 |
| 유휴 메모리 / 이미지 크기 | 152MB / 783MB | 44MB / 361MB | 171MB / 983MB |

## 결정

- 로컬 S3는 SeaweedFS(`chrislusf/seaweedfs`, `weed server -s3`)로 띄운다. 시험한 4.57 버전으로 이미지 태그를 고정한다
- 서명 검증을 켠다. 개발용 identity(액세스 키와 시크릿)를 설정 파일로 두고 컨테이너에 마운트한다. 이 값은 로컬 전용 더미이고, 운영은 이 설정과 무관하다
- 로컬 설정은 `local` 프로필에만 둔다. endpoint 덮어쓰기, path-style 접근, 더미 자격 증명을 쓰고, 운영은 endpoint를 비워 실제 S3와 IAM 역할을 쓴다
- core가 S3를 부르는 내부 주소와 presigned URL에 넣는 공개 주소를 따로 설정한다. URL의 호스트는 브라우저가 열 수 있는 주소여야 하기 때문이다
- 버킷과 CORS는 로컬에서 서버가 뜰 때 만들어지게 한다. 방법은 구현에서 정한다

## 이유

- 시험한 세 후보 중 SeaweedFS와 S3Proxy만 서명을 검증했다. Floci는 크기·형식·서명이 틀린 요청을 모두 받아 주었다. 이 상태에서는 ADR-0043의 "S3가 크기를 강제한다"를 로컬에서 확인할 수 없다
- SeaweedFS는 버킷 CORS 설정 API를 지원해 운영과 같은 방식으로 CORS를 설정할 수 있다. S3Proxy는 API가 없고 전역 허용 옵션만 있어 운영과 모양이 다르다
- SeaweedFS는 2018년부터 S3를 지원했고 Apache 2.0이다. S3Proxy는 메인테이너가 1명이고 의존 라이브러리(jclouds)가 Apache Attic으로 넘어갔다. 이미지도 가장 크다
- Floci는 가볍고 빠르지만 서명 검증이 없다는 점 하나로 이 용도에 맞지 않는다. 서명 검증이 들어오면 다시 후보가 될 수 있다
- 버린 대안: 실제 AWS 개발 버킷은 팀원마다 자격 증명이 필요하고 오프라인에서 못 쓴다. 로컬 디스크 어댑터는 presigned URL을 만들 수 없어 운영과 코드 경로가 갈린다

## 결과

- 얻는 것: 로컬에서도 서명, 크기, `Content-Type`, 만료, CORS가 운영 S3처럼 동작해 ADR-0043의 업로드 흐름을 그대로 시험할 수 있다. 계정 없이 compose로 뜬다
- 감수하는 것:
  - 이미지가 783MB로 크다
  - identity 설정 파일을 저장소에 두어야 한다. 파일이 없거나 비어 있으면 서명 검증이 꺼질 수 있어, 구현할 때 이 경우를 확인한다
  - 아래는 시험하지 않았고 구현에서 확인한다: 버킷 자동 생성 방법, `services/core/compose.yaml`에 넣었을 때 `./gradlew bootRun`이 자동으로 띄우는지, 실제 브라우저에서의 CORS, Java SDK v2 presigner가 만드는 PUT(체크섬 헤더 포함)이 서명 검증을 통과하는지. 마지막이 어긋나면 SDK 쪽에서 체크섬 설정을 조정한다
  - 에뮬레이터라 S3와 세부 동작이 다를 수 있다. 운영 배포 전에 실제 S3로 한 번 확인한다
