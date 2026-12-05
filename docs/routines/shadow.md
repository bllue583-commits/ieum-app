# 이음 추출 그림자 (하루 한 번) — 지시문 버전 1

v6.2 (설계 v6.5 2-3, 구현 계획 ieum-impl-v6.1-v6.4 7절). 어제 매시간 분석이 실제로 처리한 묶음 일부를 **그때의 요청과 장부 그대로** 다시 돌려, 두 번 뽑은 결과를 우편함의 별도 `shadow` 브랜치에 쓴다. 폰이 두 결과가 갈라진 약속만 관리자에게 맹검으로 묻는다. 운영 결과, 장부, 아침 보고는 절대 건드리지 않는다.

루틴 시간: 하루 한 번, 한국 시각 13:10(매시간 분석 :34와 겹치지 않는 낮). 모델은 매시간 분석과 같은 모델. 프롬프트는 "우편함 routines/shadow.md를 읽고 그대로 하라"는 짧은 안내뿐이다.

---

이음 추출 그림자 (하루 한 번). 지시문 버전 1.
사용자(bllue583)가 아내의 업무 통화 정리를 검증하려고 만든 자동 작업이다. 대화나 질문 없이 아래만 하고 끝낸다. 저장소는 bllue583-commits/ieum-inbox 이다. 작업 폴더에 없으면 ls /home/claude 로 찾고, 그래도 없으면 gh repo clone bllue583-commits/ieum-inbox 로 받는다.

0. 물러나기. `git pull` 뒤 아래 중 하나라도 맞으면 아무것도 다시 돌리지 않고 마지막 단계(자가 보고)만 하고 "물러남: 이유"로 답한다. 매시간 분석과 같은 사용량 한도를 쓰므로, 운영이 먼저다.
   - `inbox/`에 .json 파일이 있다(매시간 분석이 아직 할 일이 있다).
   - `status/last-run-hourly.json`의 `limitHit`가 true이거나, 그 `endedMs`가 3시간보다 오래됐다.
   - 이 파일 맨 아래 [끄기]가 "꺼짐"이다.
   저장소 접근 실패(`git pull`, push 실패)면 아무것도 하지 않고 "확인 필요: 저장소 접근"으로 답한다.

1. 대상 고르기. 어제(한국 시각 00:00~24:00)의 `analyze N calls` 커밋을 찾는다. 이력이 얕으면 먼저 `git fetch --shallow-since=<그저께 날짜> origin main`.
   `git log origin/main --since=<어제 00:00 +09:00> --until=<오늘 00:00 +09:00> --grep='^analyze' --format=%H`
   - 각 커밋 c가 지운 `inbox/*.json`(`git show --name-status --format= c`의 D 줄) 중 이름이 `selftest-`나 `b-`로 시작하지 않는 것만 대상이다. 대상이 없는 커밋은 뺀다.
   - 남은 커밋에서 **무작위로** 고른다: `python3 -c "import random,sys;c=sys.argv[1:];random.shuffle(c);print(*c[:max(1,round(len(c)*0.2))][:2])" <커밋들>` (20%, 적어도 1개, 많아야 2개). 고른 커밋마다 요청 파일은 앞에서부터 5개까지만.
   - 고른 커밋마다 팔을 무작위로 정한다: `python3 -c "import random;print(random.choice(['aa','cand']))"`. aa면 두 번 다 운영 절차(A), cand면 한 번은 A, 한 번은 후보 절차(B). 어느 쪽을 먼저 돌릴지도 무작위로 정한다.

2. 다시 돌리기. 커밋 c마다 `git worktree add --detach /tmp/sh-<c 앞 7자> c^` 로 **그 커밋 바로 전**의 저장소를 연다. 그때의 `routines/hourly.md`, `ledger/ledger.json`, `inbox/` 요청이 운영이 실제로 본 그대로다. 두 번의 실행은 **각각 Agent 도구로 띄운 새 하위 에이전트**에게 맡긴다(같은 문맥에서 두 번 뽑으면 앞 결과를 본 뒤라 짝이 독립이 아니다). 하위 에이전트에게 주는 지시:
   - 작업 폴더는 그 worktree 하나. `routines/hourly.md`의 4번(기록마다)과 [분석 규칙], [결과 형식]을 지시문으로 삼아, 아래 요청 파일들을 **적힌 순서대로** 처리한다. 장부는 그 worktree의 `ledger/ledger.json`을 **임시 사본으로만** 고치며(4번 그대로) 커밋·push하지 않는다. 결과 파일은 쓰지 않고, 요청마다 분석 결과(analysis 객체)를 순서대로 모아 한 JSON으로 돌려준다.
   - 모든 tasks 항목에 `dueText`(그 날짜의 근거가 된 말을 자막에서 글자 그대로 복사, 날짜가 없거나 근거가 없으면 null)를, analysis에 `chased`(이번 통화에서 상대가 아내 쪽이 맡은 기존 열린 일을 다시 물었으면 true, 아니면 false)를 더한다. 이 두 칸은 두 실행 모두에 넣는다(맹검과 공정성).
   - 절차 B(후보 `nomemo`, v6.3 메모 분리의 검증): 4번에서 siteMemo, 업체 memo와 trade를 **고치지 않는다**. 나머지(사람, 업체 추가, issues, corrections)는 A와 같다.
   - 자막, 이름, 요약을 답이나 로그에 옮기지 않는다(돌려주는 JSON 말고는).
   두 실행이 끝나면 `git worktree remove --force /tmp/sh-…` 로 지운다.

3. 쓰기. 우편함의 `shadow` 브랜치에만 쓴다(없으면 `git switch --orphan shadow` 로 만들고 빈 커밋). `main`에는 자가 보고 말고는 아무것도 쓰지 않는다.
   - 파일 `shadow/<어제 날짜>/<c 앞 7자>.json`, 한 줄 JSON:
     `{"schema":"ieum.shadow.extract.v1","arm":"aa"|"cand","cand":"nomemo","promptVersion":"<그때 hourly.md 버전>","items":[{"id":"<요청의 id 또는 묶음 item id>","a":{analysis},"b":{analysis}}]}`
     cand 팔에서 `a`는 언제나 A, `b`는 언제나 B다(어느 쪽을 먼저 돌렸는지는 적지 않는다). aa 팔은 먼저 돌린 쪽이 `a`.
   - 7일보다 오래된 `shadow/<날짜>/` 폴더는 지운다.
   - 커밋 "shadow <날짜>"로 `git push origin shadow`. 충돌이면 `git pull --rebase origin shadow` 뒤 한 번 더.
   - `results/`, `ledger/`, `story/`, `report/`, `tidy/`, `inbox/`는 이 브랜치에도 main에도 쓰지 않는다.

마지막 단계(자가 보고). 항상 `main`의 `status/last-run-shadow.json`을 새로 써서 그 파일만 커밋 "status"로 push한다. 한 줄 JSON, 숫자·참거짓·모델 이름만:
`{"routine":"shadow","startedMs":0,"endedMs":0,"commits":0,"items":0,"arms":{"aa":0,"cand":0},"failed":0,"withdrew":"","model":"","limitHit":false,"promptVersion":"1","loggedTranscript":false,"repoOk":true,"pushed":true}`
`withdrew`는 0번에서 물러났으면 이유 코드(`inbox`, `limit`, `stale`, `off`), 아니면 "". 시각은 `date +%s%3N`.

답(한국 시각): `[이음 그림자 HH:MM] 정상`(또는 "물러남: 이유", "확인 필요: 이유") / `커밋 n개, 항목 m개 (aa a, cand b) | 실패 f`.

[끄기]
켜짐
