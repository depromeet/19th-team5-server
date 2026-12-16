---
name: docs-write
description: docs/ 아래 ADR·RFC·experiment·design 문서를 새로 쓰거나 고칠 때 사용한다. 다음 번호 계산, 파일명 규칙, _template.md 복사, 짝 문서(design·RFC·policy) 갱신까지 챙긴다. "ADR 써줘", "RFC 작성", "실험 기록 남겨줘", "설계 문서 갱신", "결정 기록" 요청에 사용.
---

# docs-write

`docs/`의 규칙 원본은 `docs/README.md`다. 이 스킬은 그 규칙을 어기지 않고 문서를 쓰는 절차만 담는다. 규칙이 헷갈리면 README를 다시 읽는다.

## 0. 먼저 정하기

사용자 요청을 보고 문서 종류를 고른다. 애매하면 한 번만 묻는다.

| 상황 | 쓸 문서 |
| --- | --- |
| 구현 전에 큰 변경을 리뷰받고 싶다 (core↔realtime, `proto/`, 큰 스키마, 새 인프라·라이브러리, 되돌리기 어려운 결정) | `rfc/` |
| 이미 정했고 이유를 남길 만하다 / RFC가 승인됐다 | `adr/` + `design/` 갱신 |
| 현재 설계가 바뀌었다 (작은 수정) | `design/`만 |
| 비즈니스 규칙·기준값이 바뀌었다 | `policy.md` 먼저, 인용하는 `design/`도 같이 |
| 가설을 측정으로 검증했다 | `experiments/` |

**기술 결정은 ADR·design에, 정책은 `policy.md`에.** 정책 내용을 ADR·design에 복사하지 말고 정책 ID(`RSV-03` 등)로 인용한다.

## 1. 파일 이름과 번호

| 폴더 | 이름 | 번호 |
| --- | --- | --- |
| `adr/` | `NNNN-도메인-동사구.md` (`use-jwt`) | adr 다음 번호 |
| `rfc/` | `NNNN-도메인-바꾸려는것.md` (`websocket-ticket`) | rfc 다음 번호 (ADR과 따로 센다) |
| `experiments/` | `YYYY-MM-DD-도메인-실험주제.md` | 없음. 날짜는 **측정일** |
| `design/` | `도메인.md` | 없음 |

- 영문 kebab-case. **도메인은 `design/` 파일명과 같게** 쓴다 (`auth`, `reservation`, `resume`, `room`, `member`, `interview`, `evaluation`, `voice`, `infra` …). 맞는 design 문서가 없으면 design 문서도 같이 만든다.
- 한 서버에만 해당하는 기술 결정은 도메인 자리에 서버 이름(`realtime`, `core`)을 쓴다.
- 다음 번호는 **머지된 것뿐 아니라 열린 PR·다른 브랜치까지** 봐야 한다. 아래로 확인한다.

```bash
cd "$(git rev-parse --show-toplevel)"
# ADR 다음 번호 (RFC는 adr→rfc로 바꿔서). _template.md가 섞이지 않게 번호 형식만 고른다
ls docs/adr | grep -E '^[0-9]{4}-' | sort | tail -1
# 다른 브랜치·원격에 이미 쓴 번호가 있나 (원격 develop도 번호 형식만)
git fetch -q origin 2>/dev/null
git ls-tree -r --name-only origin/develop docs/adr 2>/dev/null | grep -E '/[0-9]{4}-' | sort | tail -1
git branch -r | head -20   # 열린 작업 브랜치 확인
# 열린 PR이 새로 추가·변경한 ADR 파일. 제목·브랜치명에 번호가 없어도 변경 파일로 확인한다 (RFC는 adr→rfc)
gh pr list --state open --json number,headRefName,files --jq \
  '.[] | "#\(.number) \(.headRefName): " + ([.files[].path | select(test("^docs/adr/[0-9]{4}-"))] | join(", "))' 2>/dev/null
```

열린 PR의 변경 파일에 같은 번호가 있거나, 로컬과 `origin/develop`의 마지막 번호가 다르면 번호가 겹칠 것 같다는 뜻이다. 이때는 사용자에게 알린다. (규칙: 나중에 머지하는 쪽이 번호를 바꾼다. 결번·거절·대체된 번호는 재사용하지 않는다.)

## 2. 쓰는 방법

1. 해당 폴더의 `_template.md`를 **복사**해서 시작한다. 템플릿의 `<!-- ... -->` 안내 주석 중 파일 이름 규칙 줄은 지워도 된다.
2. 제목은 **한국어, 번호 없음**:
   - ADR: 정한 내용을 평서문 ("인증에 JWT를 사용한다")
   - RFC: 무엇을 바꾸는지 ("WebSocket 인증을 티켓 방식으로 변경")
   - experiment: 비교한 대상이나 검증한 질문
   - design: 도메인 이름 + 설계
3. 본문은 이 레포 기존 문서 문체를 따른다: 해요체가 아니라 **평서문("~한다")**, 근거는 표·수치로.
4. 사실은 코드·기존 문서에서 확인한 것만 쓴다. 추측은 "미해결 질문"에 둔다.

### 종류별 체크

**ADR**
- 첫 줄: `승인 | YYYY-MM-DD | 관련 RFC: [링크] 또는 없음`
- 섹션: 상황 / 결정 / 이유(버린 대안과 이유) / 결과(얻는 것·감수하는 것)
- 한 번 쓰면 **고치지 않는다.** 결정이 바뀌면 새 ADR을 쓰고, 옛 ADR의 상태 줄만 `대체됨 → [새 ADR](...)`로 바꾼다.
- 다른 ADR은 `[ADR-0044](0044-....md)`처럼 종류+번호로 부르고 링크한다.
- ADR을 쓰면 **관련 `design/` 문서도 같은 PR에서 갱신**한다 (최종 갱신일 포함).

**RFC**
- 상태 줄: `상태: 검토중 | 작성: 이름 | 날짜 | 대상: [design/도메인.md]`
- 섹션: 문제 / 제안 / 단점(제안자가 스스로) / 다른 방법들 / 영향(core·realtime·클라이언트) / 미해결 질문
- 승인되면 ADR을 쓰고 design을 고친다. 거절이면 상태를 "거절"로 남기고 번호는 그대로 둔다.

**experiment**
- 섹션: 결론 / 가설과 비교 대상 / 재현 방법 / 측정 결과 / 동작 검증과 한계
- 맨 위 줄에 측정일·기준 커밋·실험 코드 링크·관련 설계/ADR 링크를 둔다.
- 같은 주제를 다른 날 다시 쟀다면 **새 문서**를 만들고 이전 결과를 연결한다.
- 설계가 바뀌면 관련 RFC·ADR에서 이 실험을 링크한다 (양방향).
- 측정 구간·단위·표본 수·성공/거절 구분을 반드시 적는다. 재현 명령과 원본 결과 경로가 없으면 완성이 아니다.

**design**
- 계속 갱신하는 문서. 번호 없음. 바꿀 때 `최종 갱신` 날짜를 오늘로 고친다.
- 정책 값은 정책 ID와 함께 인용한다. 비즈니스 규칙과 구현이 어긋나면 규칙은 `policy.md`, 구현은 `design/`이 원본이다.

## 3. 끝내기 전 점검

- [ ] 파일명이 규칙대로이고, 번호가 다른 열린 PR과 안 겹친다
- [ ] 도메인명이 `docs/design/`의 파일명과 같다
- [ ] 제목이 한국어이고 번호가 없다
- [ ] ADR↔RFC, ADR↔experiment, design 링크가 상대경로로 걸려 있고 실제로 열린다 (`ls`로 확인)
- [ ] ADR이면 design 문서를 같이 고쳤다 / 정책이 바뀌었으면 `policy.md`도 고쳤다
- [ ] 템플릿의 `YYYY-MM-DD`, `<...>`, `NNNN` 자리표시자가 남아 있지 않다 (`grep -nE 'YYYY|NNNN|<[^>]+>' 파일`)
- [ ] 커밋은 하지 않았다. **커밋·push·PR은 사용자 OK를 받은 뒤에만** 한다. 커밋 type은 `docs:` (`CONTRIBUTING.md` 따름)
