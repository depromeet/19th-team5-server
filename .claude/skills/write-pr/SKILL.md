---
name: write-pr
description: 이 레포의 PR 제목과 본문 초안을 CONTRIBUTING.md 규칙대로 작성한다. "PR 작성", "PR 만들어줘", "PR 올려줘", "PR 제목" 요청에 사용.
---

# PR 작성

`CONTRIBUTING.md`와 `.github/PULL_REQUEST_TEMPLATE.md`가 기준이다. 규칙이 의심스러우면 두 파일을 다시 읽는다.

## 순서

1. **변경 파악**: 현재 브랜치와 base를 확인한다. base는 보통 `develop`이다(release·hotfix만 `main`).
   `git log origin/develop..HEAD --oneline`과 `git diff origin/develop...HEAD --stat`로 범위를 본다.
2. **이슈 번호 찾기**: 브랜치 이름(`feat/#12-...`)에서 뽑는다. 없으면 사용자에게 묻는다.
3. **제목 작성**: `type: 제목`
   - type은 `CONTRIBUTING.md` 커밋 표의 것만 쓴다 (feat, fix, refactor, style, ui, test, docs, chore, deps, perf, schema, security, asset, hotfix, revert, init).
   - 한국어, 50자 안쪽, 마침표 없음, 이모지 없음.
   - 대괄호(`[fix]`)는 이슈 제목에만 쓴다. PR 제목에 쓰면 `PR title` 워크플로가 실패한다.
   - Squash merge라 이 제목이 `develop`의 커밋 메시지가 된다. 한 PR은 한 가지 일만 담는다.
4. **본문 작성**: PR 템플릿 섹션을 그대로 채운다.
   - `📌 관련 이슈`: `close: #번호`
   - `💻 작업 내용`: 무엇을, 왜. diff 나열이 아니라 의도를 쓴다.
   - `🤔 어떤 부분에 집중하여 리뷰해야 할까요?`: 되돌리기 어려운 결정, 서버 간 경계, `proto/` 계약, DB 설계 영향이 있으면 적는다.
   - `🗒️ 참고자료`: 관련 ADR·RFC·실험 문서 링크. 없으면 비워 둔다.
   - 템플릿 맨 위 안내 주석과 RCA 룰 섹션은 그대로 둔다.
5. **경고**: 변경 파일이 20개를 넘으면 쪼갤 수 있는지 사용자에게 알린다. 작업 중이던 무관한 변경이 섞여 있어도 알린다.
6. **초안 보여주기**: 제목과 본문을 사용자에게 보여주고 확인을 받는다.

## 하지 않는 것

- 사용자가 명시적으로 허락하기 전에는 커밋, 푸시, `gh pr create`를 하지 않는다.
- 허락을 받으면 `--base`를 위에서 정한 브랜치로 지정해 `gh pr create`를 쓴다.
- 머지하지 않는다. 머지는 PR 작성자가 직접 한다.
