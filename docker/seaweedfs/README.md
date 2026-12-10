# 로컬 S3 (SeaweedFS)

`s3.json`은 로컬 S3(SeaweedFS)의 개발용 identity다. 액세스 키와 시크릿은 로컬 전용 더미 값이고 운영과 무관하다.
이 파일을 비우거나 없애면 SeaweedFS가 서명 검증을 끌 수 있으므로 지우지 않는다. 왜 SeaweedFS인지는 [ADR-0044](../../docs/adr/0044-infra-use-seaweedfs-for-local-s3.md).

같은 파일을 루트 `compose.yaml`, `services/core/compose.yaml`, core 테스트(`S3PresignCompatTest`)가 함께 쓴다.
