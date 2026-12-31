# 이음 운영 안내

평소에 돌아가는 것, 확인하는 법, 문제가 생겼을 때 볼 곳을 한 장에 모았다. 설계 근거는 [DESIGN.md](DESIGN.md)(현재 설계도)와 그 전 설계도(Claude Docs)의 "장부의 원본", "새벽 정리", B절(감시), H절(배포 안전)이다. 11/6 우편함과 코드로 대조했다. 이 파일에는 비밀 값, 토큰, 개인 경로를 쓰지 않는다.

## 1. 전체 흐름

```
폰: 통화 녹음 발견 → 폰 안에서 자막 → 우편함 inbox/ 에 요청 (녹음은 폰 밖으로 안 나감)
예약 작업(매시간, v3.7부터 03:34·04:34·07:34~22:34): 요청 분석 → results/ 에 결과, ledger/ledger.json 장부 고침, status/last-run-hourly.json 자가 보고 → 워치독(루틴 안)
폰(결과 받기: 루틴 cron의 다음 예정 실행 +3, +8, +15분, 그리고 매시간 틱): 장부·story/today.json·app/version.json 받기 → 결과 적용 후 결과 파일 지움
폰(매시간 틱): 새 요청 올림 → status/phone.json 하트비트 → status/calllog.txt
폰(밤 21:00~05:03, v3.7): 결과를 1건 이상 적용한 패스마다 곧바로, 그 밖에는 내용이 바뀌었을 때 30분에 한 번 tidy/state.json 올림(처음 정리 중이면 최근 14일만; v3.6까지는 21시대 하루 한 번)
예약 작업(새벽 05:05, v3.6까지 04:46): 장부 정리 + tidy/proposal.json 제안 + report/YYYY-MM-DD.json 아침 보고서 → 폰이 받아 체크할 일에 반영 → 워치독(루틴 안)
폰(05:30, 없으면 05:35·05:45·06:00, 09:00까지): report/<오늘>.json 받기 → 카카오톡 "나와의 채팅"으로 전송(v3.5; v3.7부터 보내기 직전에 아직 글자로 바꾸는 중인 어제 통화 수를 다시 세어 첫 줄에 적음) → 06:00 앱 알림. v7.1.1: 06:00에 폰 보고가 나간 날은 18:00까지 매시간(09:00 전에는 15분마다) 다시 읽어 홈에 채우고, 09:00 전이면 폰 보고 때 분석된 어제 통화가 절반도 안 됐을 때만 보고를 한 번 더(이때 `report.source`와 `coverage`가 새 보고 것으로 바뀜, 늦은 날인지는 `report.lateMs`로), 발주처 초안은 안 갔을 때 보낸다
```

우편함은 비공개 저장소 `bllue583-commits/ieum-inbox`이다. 앱 저장소는 `bllue583-commits/ieum-app`이다.

## 2. 예약 작업 세 개 (11/10 확인 — 세 작업 모두 정상 실행 중; 구성은 11/6 기준, 알림 켬(push), 승인 방식 자동. 매시간·새벽 작업은 11/6 새벽 Opus 세션이 ieum-app·ieum-inbox 둘 다 붙여 다시 만들었고, 07:36 실행이 `repoOk=true`로 우편함에 push한 것으로 연결이 확인됨)

| 이름 | 시각(한국) | 모델 | 지시문 원본 | 기억 파일 | 하는 일 |
|---|---|---|---|---|---|
| 이음 통화 분석 (매시간) | 매시 34분, 03:34·04:34와 07:34~22:34(하루 18번, v3.7. v3.6까지 07:34~22:34 16번) | Sonnet 5.5 | `docs/routines/hourly.md`(v9, v3.7에서 메일 종류 삭제)의 "---" 아래 | `status/last-run-hourly.json` | inbox 요청 분석(한 실행 20건까지, 03:34·04:34 밤 실행은 40건까지이고 남으면 07:34로), 결과 쓰기, 장부 고치기, 자가 보고, 워치독, 세 줄 보고 |
| 이음 새벽 정리 (매일) | 05:05(v3.7; v3.5~v3.6은 04:46, 그 전 05:16) | Opus 5.5 | `docs/routines/tidy.md`(v10, v3.9부터)의 "---" 아래 | `tidy/project.md`, `tidy/history/YYYY-MM.md`, `tidy/briefing.md`, 자가 보고 `status/last-run-tidy.json`(`reportWritten`) | 진행 중인 일 묶기, 팔로업 제안, 중복 합치기, 아침 보고서 `report/YYYY-MM-DD.json`(9-1번, `tools/report_check.py` 통과 뒤 커밋, 30일 지난 것은 지움), 현황 파일과 다섯 줄 알림, 워치독. 폰이 밤에 올린 `tidy/state.json`(24시간 안)이 있어야 일을 한다. v3.1부터 폰이 처음 정리 중이어도 최근 14일 기록을 올리므로 처음 정리를 기다리지 않는다(state가 없거나 오래됐으면 "정리할 것 없음: 이유"가 정상, 같은 날 이미 "tidy" 커밋이 있으면 "이미 정리됨") |
| 이음 통화 목록 검증 (매일) | 09:00 | Opus 5.5 | 예약 작업 프롬프트가 원본 | `status/verify-log.md`(숫자만) | 폰 통화기록(`status/calllog.txt`)과 저장·분석 결과 대조, 검증 파일과 다섯 줄 알림. 프롬프트는 아직 옛 `status/last-run.json`을 읽는다(새 루틴별 파일로 바꾸지 않았음) |

- **v3.7 시각표(DESIGN_V7 3.2 M1):** 매시간 분석 `CRON_TZ=Asia/Seoul 34 3-4,7-22 * * *`(하루 18번: 03:34, 04:34, 07:34~22:34. 밤에 만든 자막을 새벽 정리와 아침 보고 전에 분석, 밤 두 실행은 처리 상한 40건, 지시문 v9), 새벽 정리 `CRON_TZ=Asia/Seoul 5 5 * * *`(05:05, 지시문 v8), 카톡 05:30은 그대로. 폰 기본값(`CallRecordWork.DEFAULT_CRON`)과 워치독 기본값(`watchdog.py`의 `DEFAULT_CRON`)은 이미 새 cron이다. 폰은 자가 보고 `cron`으로 결과 받는 시각을 정하고, 03시·04시 실행 뒤에는 +3·+8·+15분에 더해 +25분에도 한 번 더 받는다(`NIGHT_EXTRA_MS`).
- **배포 때 cron 바꾸는 절차(v3.7):** 실제 예약 작업의 cron은 v3.7 배포 때 바꾼다 — release-apk가 우편함 `routines/`에 hourly v9·tidy v8을 올리고 `app/version.json`(promptVersion "9", tidyVersion "8")을 올린 뒤, **매시간 분석을 먼저**(`trig_016vQxos9z6p1pdPJ28MjrsV`, `34 7-22` → `34 3-4,7-22`), **새벽 정리를 다음에**(`trig_01Sp6piuvasw52ZR1KPupumB`, `46 4` → `5 5`) 바꾼다. 05:05 새벽 정리는 03:34·04:34 분석이 적용된 state를 재료로 삼으므로, 밤 분석이 먼저 자리 잡게 매시간을 먼저 바꾼다. 바꾼 뒤 예약 작업 목록에서 두 cron을 확인하고, 다음 매시간 자가 보고의 `cron`이 새 문자열인지 본다. 배포 전까지 지금 예약 작업은 옛 cron(매시간 `34 7-22`, 새벽 `46 4`)으로 돈다.
- 매시간·새벽 예약 작업 프롬프트(11/6부터)는 짧은 안내다: ieum-inbox를 pull(실패하면 "[이음 분석 HH:MM] 확인 필요: 저장소 접근", 새벽은 "[이음 새벽 정리 MM/DD HH:MM] 확인 필요: 저장소 접근"만 답함) → 우편함의 `routines/hourly.md`(또는 `routines/tidy.md`)를 Read로 끝까지 읽고 첫 "---" 아래를 지시문으로 따른다. cron은 v3.7 배포 전까지 매시간 `CRON_TZ=Asia/Seoul 34 7-22 * * *`, 새벽 `CRON_TZ=Asia/Seoul 46 4 * * *`이고 배포 때 위 절차로 매시간 `CRON_TZ=Asia/Seoul 34 3-4,7-22 * * *`, 새벽 `CRON_TZ=Asia/Seoul 5 5 * * *`으로 바꾼다. 검증 `CRON_TZ=Asia/Seoul 0 9 * * *`은 그대로. ID는 매시간 `trig_016vQxos9z6p1pdPJ28MjrsV`, 새벽 `trig_01Sp6piuvasw52ZR1KPupumB`, 검증 `trig_01KyuDNZWkmrQpJj8e8cr661`.
- 지시문을 바꿀 때: 이 저장소의 원본 파일(`docs/routines/*.md`)을 고치고 배포한다. release-apk가 version.json보다 먼저 우편함 `routines/`와 `tools/watchdog.py`에 바뀐 것만 올린다. 배포 없이 급히 바꿀 때만 우편함 `routines/`에 직접 커밋한다. 매시간 지시문의 [분석 규칙]과 [결과 형식]은 앱 코드(`ClaudeCallAnalyzer.SYSTEM`, `SCHEMA`)와 같아야 하며 `RoutineDocTest`가 검사한다. 규칙을 바꾸면 `ClaudeCallAnalyzer.PROMPT_VERSION`과 지시문 버전을 함께 올린다.
- 실행 확인: claude.ai의 예약 작업 화면에서 실행 기록을 본다. 실행 로그에는 통화 내용이 남지 않게 지시돼 있다. 빈 실행은 "새 기록 없음" 한 줄로 끝나는 것이 정상이다.
- 우편함에서 확인: 매시간 작업이 처리하면 커밋 "analyze N calls", 새벽 정리는 "tidy"가 생기고, 어느 경우든(할 일이 없었어도) 그 뒤에 자가 보고만 담은 "status" 커밋이 따로 생긴다(매시간 `status/last-run-hourly.json`, 새벽 `status/last-run-tidy.json`). 루틴이 저장소에 닿지 못하면 처리하지 않고 "확인 필요: 저장소 접근"으로 답하고 끝난다. 예약 작업 알림은 "확인 필요" 답일 때만 의미가 있다.
- 종단 시험: 앱 저장소의 `inbox-e2e`를 수동 실행(또는 그 파일 push)하면 `inbox/selftest-<번호>.json`을 넣고, 매시 40분(07:40~23:40)에 결과를 폰과 같은 파서로 검증한 뒤 지운다. 예약 작업은 이 요청으로 장부를 고치지 않고, 폰은 `selftest-` 결과를 무시한다.
- 두 작업과 개발 세션은 같은 Claude 구독 한도를 쓴다(v3.7부터 매시간 분석이 하루 18번; 밤 두 실행은 개발 세션과 잘 겹치지 않음). 한도에 걸리면 실행이 몇 초 만에 실패하고, 한도가 풀린 뒤 다음 실행이 밀린 요청을 이어서 처리한다.

## 3. 우편함 폴더 구조 (ieum-inbox 기본 브랜치)

| 경로 | 쓰는 쪽 | 내용 |
|---|---|---|
| `inbox/<해시 32자>.json` | 폰 | 새 기록 하나의 분석 요청(통화, 문자. 메일은 v3.7에서 지움). 이름에 번호나 이름이 없다 |
| `inbox/b-<시각>-<해시>.json` | 폰 | 처음 정리(10월 1일부터의 지난 기록) 묶음 요청. 매시간 2개까지 처리 |
| `inbox/selftest-<번호>.json` | CI `inbox-e2e` | 종단 시험 요청. 결과만 쓰고 장부는 고치지 않는다 |
| `results/<같은 이름>.json` | 예약 작업 | 분석 결과. 폰이 적용한 뒤 지운다. `selftest-`는 CI가 검증 후 지운다 |
| `bad/` | 양쪽 | 형식이 깨진 요청이나 세 번 적용에 실패한 결과를 치워 둔 곳 |
| `ledger/ledger.json` | 예약 작업 | 장부(원본). rev가 오르면 폰이 받아 반영 |
| `ledger/edits/*.json` | 폰 | 사용자가 앱에서 고친 이름 등. 예약 작업이 장부에 반영하고 지운다 |
| `tidy/state.json`, `tidy/proposal.json` | 폰 / 새벽 정리 | 새벽 정리의 입력과 제안. v3.7부터 state에 `pending{yesterdayCalls, yesterdayMin}`과 records의 `doneMs` |
| `tidy/project.md`, `tidy/history/YYYY-MM.md`, `tidy/briefing.md` | 새벽 정리 | 새벽 정리의 기억(공사 전체, 날짜별 일지, 오늘 현황판) |
| `report/YYYY-MM-DD.json` | 새벽 정리(v3.5) | 아침 보고서(한국 시각 오늘). v3.7부터 `head.pendingCalls`와 `late[]`(뒤늦게 정리된 통화; v7.1.2, 지시문 21부터 어제 0시 전 통화 가운데 지난 정리와 지난 보고 뒤에 정리된 것을 업체로 묶고, 줄마다 `n`이 묶인 통화와 문자 수). 폰이 05:30부터 ETag로 읽어 카카오톡으로 보낸다. 이름·업체·요약이 들어 있으니 내용은 옮기지 않는다 |
| `story/today.json` | 매시간 분석 | 오늘 통화 이야기(v3.2, 홈 맨 위) {day, text, calls, atMs}. 폰이 결과 받기 때 가져감 |
| `status/phone.json` | 폰 | 하트비트 |
| `status/calllog.txt` | 폰 | 통화 목록 대조표(이름·번호 포함, 4절) |
| `status/last-run-hourly.json`, `status/last-run-tidy.json` | 예약 작업 | 루틴별 마지막 실행의 자가 보고(v3.4부터) |
| `status/last-run.json` | 예약 작업(옛) | v3.3까지 두 루틴이 함께 쓰던 자가 보고. 지우지 않고 남아 있으며, 새 파일이 없을 때만 워치독과 폰이 읽는다. 11/6 05:16 새벽 정리는 아직 이 파일에 지시문 5로 썼다(`last-run-tidy.json`은 11/7 05:16부터 생길 예정) |
| `status/verify-log.md` | 통화 목록 검증 | 검증 작업의 기억(숫자만) |
| `routines/hourly.md`, `routines/tidy.md` | release-apk | 예약 작업이 읽는 지시문 사본(원본 `docs/routines/`, 바뀐 것만 올림) |
| `tools/watchdog.py`, `tools/report_check.py` | release-apk | 루틴 안 워치독과 아침 보고서 검사기 사본(원본 `tools/inbox/watchdog.py`, `tools/report_check.py`) |
| `app/signing-lineage.bin` | release-apk(v3.8 r18-lock) | 서명 키 계보(옛 키 → 새 키, 인증서와 서명뿐, 비밀 아님). `IEUM_ROTATE=1`의 첫 배포가 한 번 만들고, 이후 모든 배포가 이것으로 서명한다. 회전 릴리스마다 같은 파일이 자산 `signing-lineage.bin`으로도 붙는다. **지우지 않는다**(5절 "서명 키 교체") |
| `status/secrets-scan.json` | release-apk(v3.8 r18-lock) | 비밀 스캔 결과 `{findings, tool, scope, commit, atMs, rules}`(gitleaks, 전체 이력, 값은 없음). 채점 8번이 `findings`를 읽는다 |

> **독립 검토(11/13)에서 더해진 주의:** (1) **키 교체를 켠 첫 배포는 폰에서 "설치" 확인을 한 번 눌러야 할 가능성이 크다** — 에뮬레이터(API 34) 리허설에서 옛 키 앱이 교체된 APK를 스스로 설치하려 하자 안드로이드가 설치 확인 화면을 띄웠다(실행 43337382903의 self-install 기록; 키 교체를 끈 경로는 탭 없이 됨). 영영 못 받는 것은 아니고 알림을 한 번 누르면 된다. 켜기 전에 아내에게 알린다. (2) 폰이 실제로 지나갈 경로("옛 키 release 앱이 서명 비교(ANCESTOR)를 거쳐 교체 APK를 직접 설치")는 리허설에 아직 없다 — 켜기 전에 update-smoke에 추가해 한 번 돌린다. (3) 카카오 SDK(2.24.0)는 키 해시를 가장 오래된 인증서로 만들기 때문에 교체 뒤에도 키 해시가 그대로일 것으로 보인다(SDK 바이트코드와 안드로이드 문서로 확인, 카카오톡 앱 로그인 경로는 미확인) — 새 해시 등록은 해롭지 않으니 순서에는 남긴다. (4) 수집 정책 지문(`AutomaticRecordingDiscovery.kt`, `NativeDiscoverySession.kt`의 정책 복사 목록)에는 `personalHashes`·`numberSalt`가 없다. 지금은 대체 목록이 같아 무해하지만, **목록에 키를 더하면 지문이 바뀌어 전체 다시 수집이 일어날 수 있으니**(저장소가 다시 불어난다) 손대려면 그 영향을 먼저 확인한다.

| `app/version.json`, 릴리스 | release-apk | 최신 APK 정보와 파일(최근 3개만 남김). 11/7 21:44부터 versionCode 1049, versionName v3.6, promptVersion "8", tidyVersion "7", certSha256 |
| `README.md` | release-apk | 빈 저장소에 처음 한 번 만드는 안내 한 줄 |

`.github/` 폴더는 없다(Actions 워치독을 지웠음). `bad/`는 11/6 아침 체크아웃에는 없고 필요할 때 생긴다.

우편함 파일을 직접 볼 때도 자막, 문자 원문, 장부 내용을 터미널이나 대화에 옮기지 않는다. 상태 확인은 아래 두 상태 파일과 파일 개수, 시각만으로 한다.

## 4. 상태 파일 읽는 법

### status/phone.json (폰 하트비트)
폰이 매시간 틱 끝과 "문제 알리기"에서 덮어쓴다. 시각은 밀리초 에포크, 이름이나 통화 내용은 없다.

| 키 | 뜻 | 이상 신호 |
|---|---|---|
| `atMs` | 폰이 이 파일을 쓴 시각 | 12시간 넘게 그대로면 폰이 조용함(전원, 네트워크, 절전, 토큰) |
| `appVersion`, `versionCode` | 설치된 앱 버전 | `app/version.json`보다 낮은 상태가 오래가면 업데이트가 안 됨 |
| `queuedCount`, `oldestQueuedMs` | 자막을 기다리는 녹음 수와 가장 오래된 것의 시각 | 6시간 넘게 밀리면 자막이 밀림(충전 중 밤에 따라잡는 것이 보통) |
| `lastTranscribedMs`, `lastResultMs` | 마지막 자막, 마지막 결과 적용 시각 | 결과가 오래 없으면 예약 작업 쪽 확인 |
| `modelState` | 음성 인식 모델 상태 코드 | READY가 아니면 모델 다시 받기 필요 |
| `storageUsedPercent` | 저장 공간 사용률 | |
| `firstPass` | 처음 정리 진행: `done`, `toTranscribe`, `audioMinutesLeft`, `waitingForSummary`, `batchesToday`, `bound`, `blockedBy`(`none`, `waiting_messages`, `waiting_transcripts`, `backoff`) | 처음 정리 중에만 의미 |
| `lastInboxError` | 우편함 오류 코드(있을 때만) | INBOX_HTTP_401/403/404면 토큰 만료나 권한 문제 |
| `lastUpdateError` | 업데이트 설치 오류 코드(있을 때만) | 설치 권한, 저장 공간, 서명 불일치 |
| `security` (v3.8 r18-lock) | `certCheck`(설치 전 서명 비교가 이 폰에서 인증서를 읽어 낸다), `certSelf`(시작할 때 자기 APK 판정: `SAME`, 회전 뒤 `ANCESTOR,SAME`, 못 읽으면 `UNKNOWN`), `saltedHash`(기기 소금과 개인 목록 이전 끝남), `legacyHashes`(원래 값이 없어 옛 방식으로도 대조하는 지문 수) | `certCheck=false`면 비교가 늘 통과(막지 못함). `update.error=CERT`면 받은 APK가 이 앱 키와 무관해 설치하지 않음(가짜 업데이트이거나 배포 서명 사고) |
| `update.certUnknown` (v3.8) | 인증서를 읽지 못해 비교 없이 통과시킨 다운로드 수 | 계속 오르면 이 폰에서 비교가 안 됨 |
| `consent` | 통화 정리 동의가 켜져 있는가 | false면 정리 요청이 올라가지 않음(앱 설정에서 켜기) |
| `folder` | 녹음 폴더가 골라져 있고 읽기 권한이 살아 있는가 | false면 새 녹음을 못 가져옴(앱에서 폴더 다시 고르기) |
| `notifyAllowed` | 알림 권한과 앱 알림이 켜져 있는가 | false면 저녁·아침 보고와 자가 진단 알림이 안 보임 |
| `batteryFree` | 배터리 최적화 예외인가 | false면 작업이 자주 미뤄짐 |
| `power` (v3.6, DESIGN_V6 3.1) | 자막 전력 장부(`transcriptionPower`, r16-1이 씀)를 숫자·코드로: `batteryPct`, `plugged`(ac, usb, wireless, none), `status`, `powerSave`, `thermal`, `headroom`, `tempDeciC`, `currentUa`, `cpuset`, `cpusAllowed`; `today`·`prev`{`day`(KST "yyyy-MM-dd" 문자열 — 숫자면 번호 누설 검사에 걸림), `battery`{runs, ms, min, audioMin, mAhScreenOff}, `plugged`{runs, ms, min, audioMin}, `budgetMin`(20), `budgetPct`(5, v4.6 r27-1: 그날 장부에 적힌 배터리 몫 %), `budgetHit`(min, pct, none), `gapSkips`, `hotSkips`, `inCallSkips`, `morningSkips`, `lowSkips`, `powerSaveSkips`, `budgetSkips`, `plugDropped`, `levelFallingSkips`, `killedChunkMs`, `deadlineMs`, `yieldCount`, `yieldMs`, `modelLoads`, `modelLoadMs`, `decodeAudioMs`, `stopReasons`{코드: 수}, **v4.0 r21-3:** `unplugStops`("충전 중에만"이 켜진 폰에서 충전기가 빠져 멈춘 충전 중 실행 수), `unplugLostMs`(그때 버려진 진행 중 조각의 작업 ms, 조각이 없었으면 멈추기까지의 시간 — 이 시간은 `battery.min`에 넣지 않는다)}; `chunk`{coldMedianMs, p50Ms, lastMs, threads, tokensLast(null, r16-3 전), perTokenMsLast(null)}; `waiting`{n: 충전을 기다리는 녹음 수, oldestMin: 가장 오래 기다린 분}; `chargingOnly`(v4.1 r22-3부터 스위치가 없어 늘 false, 키만 남김; `today.unplugStops`·`unplugLostMs`·`chargingOnlySkips`도 없어짐). **v4.3 r24-3:** 맨 위 `budgetMin`·`budgetSrc`(지금 쓰는 분 한도와 출처). **v4.6 r27-1:** 맨 위 `budgetPct`(지금 쓰는 배터리 몫 %, 기본 5, 원격 설정 `power.budgetPct` 3~15)·`budgetPctSrc`(`default`/`config`). 장부가 없으면 null·0으로 채워 늘 있음. **v3.6.1:** `today`·`prev`에 `hot`{headroom, temp, slow, severe}(달궈짐으로 쉰 사유별 수). **v3.7(r17-1 T5, r17-3):** `today`·`prev`에 `cpuMs`(자막 실행 동안 쓴 프로세스 전체 CPU 시간 ms, `/proc/self/stat`), `cpuRuns`(잰 실행 수), `batteryUah`(배터리 실행이 쓴 전하 µAh, `CHARGE_COUNTER` 차이), `pieceMedianMs`{bg, bgN}(그날 꽂힘 실행 2분 조각 중앙값 ms와 표본 수). **v4.2 r23-1:** 남은 배터리 예산이 조각 하나의 예상 시간(`chunk` 4스레드 긴 조각 중앙값, 여유 없이; 없으면 5분)보다 적으면 배터리 실행을 시작하지 않고 `budgetHit`=min, `budgetSkips`로 센다(그 전에는 남은 분이 1분 아래여도 첫 조각을 끝까지 돌려 하루 29·34분). **r23 검토 반영:** 조각 하나의 예상 시간은 예산의 절반(10분)을 넘지 않고, 그것이 안 들어가도 배터리 실행이 먼저 맡을 짧은 통화의 첫 조각이 들어가면 시작한다. `today`·`prev`에 `plugDropMin`(충전 중 시작한 실행이 충전기에서 내려온 뒤 배터리로 돈 분, `battery.min`에 포함)과 `plugDropStops`(충전기가 물리적으로 2분(v4.3 r24-5부터 60초) 넘게 빠졌고 그 조각의 남은 예상 시간이 그날 예산에 안 들어가 멈춘 조각 수 — 끝난 조각은 남고, 양보로 세며, 다음 실행이 그 조각부터 한다. 같은 조각이 이 이유로 2번 멈췄으면 세 번째에는 끝까지 돈다. 충전 상태를 못 읽으면 멈추지 않는다), `battery.killedRuns`·`killedMin`(프로세스와 함께 죽은 배터리 실행 수와, 시작부터 마지막 조각 끝(도중에 죽었으면 그 조각의 예상 끝)까지로 센 분, 한 번에 최대 9분. 오류로 끝난 배터리 실행은 여기 넣지 않고 끝난 실행으로 센다 — 그 전에는 9분으로 다음 판단에만 쓰고 `battery.min`에는 넣지 않았다), `stopReasons.user`(사용자가 멈춘 수; 같은 조각에서 연속 2번까지는 양보, 그 뒤는 막힘으로 센다 — 조각이 하나 끝나면 0). **v4.2 r23-2:** 포그라운드 실행(T5)을 지워 `fg`{…}, `pieceMedianMs.fg`·`fgN`, 맨 위 `fgSetting`·`fgOn`, 설정 `transcribeForeground`가 없어짐 | "충전 중에만"이 켜진 날 `prev.battery.min` ≤ 3이 통과 기준(v4.0 r21-3: 충전기가 빠지면 20초 안에 멈춘다. 그 전에는 빠진 뒤 조각을 끝낼 때까지 돌아 하루 40~59분이 배터리로 셌다). `today.battery.min` > 60이 2일이면 배터리를 많이 씀(예산 20분), `waiting.oldestMin` > 2160(36시간)이면 충전 대기가 쌓임, `killedChunkMs + deadlineMs`가 실행 ms의 20% 넘음이 2일이면 조각 낭비. `chunk.coldMedianMs` ≤ 280,000, `cpusAllowed` = `threads`가 확인 기준(DESIGN_V6 6절). T5는 기준(켠 밤 `fg`가 끈 밤 `bg`의 70% 이하)에 못 미쳐 v4.2에서 지움(11/16~18 fg 282·335초, bg 258·268초) |
| `standbyBucket` | 앱 대기 버킷: `EXEMPTED`(배터리 제한 없음, 가장 좋음), `ACTIVE`, `WORKING_SET`, `FREQUENT`, `RARE`, `RESTRICTED`, `NEVER`, 그 밖은 `B<번호>`, 못 읽으면 `UNKNOWN`(Android 9 미만은 `NONE`) | `RARE`/`RESTRICTED`/`NEVER`면 작업이 하루 몇 번만 돎. 앱을 한 번 열면 풀림 |
| `lastDiscoveryMs` | 녹음 폴더를 마지막으로 다 살펴본 시각(0: v2.4 전 앱이거나 아직 없음) | 폰은 살아 있는데 12시간 넘게 그대로면 녹음 찾기가 멈춤 |
| `lastUploadMs` | 정리 요청을 우편함에 마지막으로 올린 시각(0: 없음) | 통화가 있었는데 오래 그대로면 동의, 토큰, 네트워크 확인 |
| `pendingAnalysis` | 정리(요약)를 기다리는 통화 수 | 늘기만 하면 예약 작업이나 우편함 쪽 확인 |
| `rescheduledMs` | 하루 1회 자가 복구가 빠진 작업을 다시 등록한 마지막 시각(0: 없음) | 자주 바뀌면 폰이 작업을 지우고 있음(절전, 제조사 정리 앱) |
| `tokenExpiresMs` | 앱에 든 우편함 토큰의 만료 시각. 폰이 우편함 응답 헤더 `github-authentication-token-expiration`에서 읽음(null: 아직 못 봄, 만료 없는 토큰) | 14일 안이면 워치독 이슈. 새 토큰으로 앱을 다시 배포해야 함 |
| `audioChannels`, `audioChannelCorr` | 녹음의 채널 수와 좌우 상관계수(자막 엔진이 기록한 뒤부터, 그 전에는 null) | 상관계수가 0.5 미만이면 좌우가 다른 사람일 수 있음(설계 F1) |
| `callLog` | 통화 목록을 빠짐없이 읽는지 보는 묶음(아래 표). 숫자와 시각만 | `deviceTotal`과 `storedTotal`이 다르면 앱이 빠뜨린 것 |
| `newQueuedCount`, `newOldestQueuedMs`, `oldQueuedCount` (v2.6) | 자막 대기를 새 녹음과 처음 정리 녹음으로 나눈 수, 새 녹음 중 가장 오래 기다린 것이 대기열에 들어온 시각 | 워치독 "자막이 밀려요"는 이 값으로 판정 |
| `lastDiscoveryAttemptMs`, `lastDiscoveryOutcome`, `inventoryTruncated`, `heldUnsupported` (v2.6) | 녹음 찾기 마지막 시도 시각과 결과 코드, 폴더 목록이 잘렸는지, 지원 안 하는 형식으로 보류한 수 | |
| `dbPercent`, `dbRecovery`, `dbOpenMs`, `homeReadMs` | 보호 저장소 사용률(봉인 파일을 지금 상한(`dbFormat.limitMiB`, 기본 16MiB)으로 나눈 값과 행 수 중 큰 쪽), 저장소 복구 코드, 저장소 열기와 홈 읽기 시간(ms) | `dbPercent` 80 넘으면 워치독 이슈 |
| `updateAvailableCode`, `updateReadySinceMs`, `update.error` (v3.4) | 폰이 알고 있는 새 버전 번호, 받아 둔 뒤 기다린 시작 시각, 업데이트 오류 코드(v3.7: 확인 오류가 없으면 `blocked`·`noAnswer`도) | 24시간 넘게 설치 안 되면 워치독 이슈 |
| `update.bg`, `update.bgAtMs` (v3.7) | 백그라운드 설치·확인이 마지막으로 내린 결정 부호와 그 시각: `committed`, `sessionWaiting`, `sourceNotAllowed`, `notVerified`, `autoOff`, `wish`, `api`, `noFile`, `front`(앱이 앞에 있어 화면이 설치), `userAction`, `blocked`, `exception:<클래스>`, 세션이 30분 넘게 응답이 없으면 `noAnswer` | `committed`가 오래 그대로면 무인 설치가 조용히 멈춘 것 |
| `update.sessionOpen`, `update.autoInstall` (v3.7) | 설치 세션이 지금 열려 있는지, 스위치 "새 버전은 자동으로 설치" | |
| `update.open`, `update.openInstalls` (v3.7) | 앱을 열 때의 마지막 결정 부호(`start`, `replace`, `inFlight`, `bgFresh`, `downloading`, `inCall`, `declined`, `tried`, `blocked`, `backoff`(24시간 물러남), `failed`, `noAnswer`, `autoOff`)와 앱을 열어 시작한 설치 횟수 | |
| `update.blockAsk`, `update.blockOpen`, `update.blockStatus`, `update.blockCode`, `update.autoBack` (v3.7) | "보안 위험 자동 차단" 시트를 띄운 횟수, [설정 열기] 횟수, 앱을 열어 시작한 설치가 실패한 상태 번호(막힘 2), 막힘 메시지의 부호 부분(예: `INSTALL_FAILED_VERIFICATION_FAILURE`, 원문은 남기지 않음), 설치 뒤 돌아온 방식(`front` 앱이 스스로 열기 시도, `notice` 알림만, `manual` 사람이 돌아옴, `retry` 설정 화면에 있는 동안 다시 시도한 설치가 움직임); `update.blockRetries`는 그 다시 시도 횟수 | 삼성 자동 차단이 실제로 어떤 번호를 주는지 배포 뒤 판정 |
| `lastInboxErrorSinceMs` | 같은 우편함 오류 코드가 이어진 시작 시각(오류가 있을 때만) | 2시간 넘으면 워치독 이슈 |
| `resultChain` | 결과 받기 사슬의 지금 회차(`round`, 0이면 끝)와 다음 시각(`nextMs`) | |
| `callLogMatch` | 녹음과 통화기록 짝짓기 통계(숫자만). v3.7: `callLogMatch.day`{day, runs, 사유별 수(noTime, noCandidate, length, nameNull, nameDiffers, numberDiffers, several, matched, byEnd, byParty, records24h, open24h)} — 그날 패스 중 한 번에 본 가장 큰 수(같은 대기 기록이 패스마다 다시 세어지므로 합이 아님), `runs`는 본 패스 수 | 녹음 연결 91% → 95%의 재료(`noCandidate`·`length`) |
| `callLogMatch.last.byPartyLength`, `callLogMatch.byPartyLength`, `callLogMatch.last.lengthGapSec` (v4.1 r22-1) | 파일 이름의 상대와 같은 사람의 유일한 통화가 보통 창에 있어 길이가 안 맞아도 연결한 수(이번 패스·누계), 아직 `length`로 남은 녹음마다 녹음 길이 − 창 안 가장 가까운 통화 길이(15초 구간, −120~120초) | `length` 실패가 왜 느는지 |
| `callLogMatch.last.lengthBy`{`recLenSec`{`0`, `lt60`, `lt180`, `ge180`}, `ageDays`{`le1`, `le7`, `gt7`}}, `callLogMatch.last.noCandidateBy`{`ageDays`{…}} (v4.2 r23-3) | 이번 패스에 아직 `length`로 남은 녹음의 녹음 길이 구간(0 = 길이 모름, <60초, <180초, ≥180초)과 나이 구간(지금 − 녹음 시작: ≤1일, ≤7일, >7일), `noCandidate`로 남은 것의 나이 구간. 숫자만, 구간은 늘 다 있음(없으면 0). 키에 `<`·`=`를 못 써(하트비트 키 규칙) lt·le·ge·gt로 씀. 참고: 길이 모름(0)인 녹음은 길이 검사를 늘 통과하므로 `length`의 `0`은 구조상 0이어야 정상 | `length` 실패가 묵은 기록(`gt7`)에서 오는지, 새 통화에서 오는지 |
| `privacy` (v4.1 r22-1) | `keptByName` 통화기록과 연결 안 된 녹음을 파일 이름의 상대(번호 또는 이름 완전 일치)가 개인·제외 번호라서 올리지 않은 수(개인 보관은 폰의 자막·요약을 지워 되돌릴 수 없음), `keptByLink` 올린 뒤 통화기록과 연결돼 개인·제외 번호로 밝혀져 결과를 개인으로 적용하거나 지운 수, `uploadedUnlinked` 연결 없이 실제로 올린 수(올린 뒤에 셈; 누계, 숫자만). **v5.0 r31-1(DESIGN_V8 11-3):** `keptByTime` 연결 안 된 녹음의 시각 창(녹음 시각 또는 시각−길이의 2분 전~1분 뒤)에 받은·건 제외 항목만 있어 잊은 수, `heldAmbiguous` 창에 제외 항목과 다른 통화가 함께 있거나 녹음이 제외 항목보다 2분 넘게 길어 보내지 않고 개인으로 둔 수(상대 키를 비움), `timeCheckFailed` 시각 대조가 실패해 그 패스에 연결 안 된 통화를 보내지 않고 미룬 패스 수. **v5.4(E9):** `lateRuleRows` 폰 통화 기록에서 밀려난 뒤(갤럭시는 최신 2000건만 둠) 나중에 넣은 제외 규칙에 걸려 지운 저장 줄 수, `lateRuleUnlinked` 그 때문에 연결이 풀려 올리기 전 확인으로 간 녹음 수(누계), `lateRuleLast` 마지막으로 지운 패스 {ms, rows, unlinked}(없으면 null). **v7.0.4:** `hold`{`settle` 녹음 시작 뒤 2시간이 안 된, `inCall` 통화 중이라, `noRead` 통화 기록을 못 읽어 연결 안 된 녹음을 이번 패스에 안 보낸 횟수(녹음×패스), `now` 마지막 패스에 미뤄 둔 수(누계 아님), `matchSkipped` 통화 중이라 대조에서 뺀 횟수, `noReadPassed` 못 읽은 채 3시간이 지나 올린 수}, `open`{`pairedNearExcluded`, `nearPairedExcluded`, `insideExcluded`} 아직 막지 않은 경우가 맞은 횟수(세기만) | `keptByLink`가 늘면 올리기 전 확인이 놓친 길이 있다. `heldAmbiguous`가 자주 늘면 업무 통화를 잃고 있는지 본다 |
| `selfCheck` (v4.1 r22-4) | 그날 폰이 띄운 자가 점검 알림: `day`(KST 날짜), `shown`(코드 목록, 예 `NO_RESULT`·`ROUTINE_LATE`). 설정의 하루 한 번 기록 그대로, 문구 없음 | 아내가 받은 알림이 무엇이었는지 |
| `weather` (v4.5 r26-1) | 아침 보고 때 받는 일정 날씨: `ok`(오늘 받았나), `ageH`(쓰고 있는 예보의 나이 시간, 36시간 넘었거나 없으면 null), `days`(마지막 보고에서 예보가 붙은 일정 날짜 수), `cautions`(주의 줄 수), `err`(마지막 받기 실패 부호 `timeout`/`http`/`parse`, 성공이면 `none`). 숫자·부호만 | `ok=false`가 며칠 이어지면 Open-Meteo에 닿지 않는 것(보고는 날씨 없이 정상으로 감). `err=parse`면 응답 모양이 바뀐 것 |
| `callCard` (v3.0, v3.4, v3.6.1) | 통화 카드 횟수: `shown`, `shownOutgoing`, `eligibleOutgoing`, `noCard`, `thin`, `noNumber`, `locked`, `cold`, `fgsRefused`, `noPermission`, `expanded`, `ringToCardMs` 등과 오늘 묶음 `today`. 통화를 본 적 없으면 null. **v3.6.1(DESIGN_V7 K1~K3):** `drawn`(창이 실제로 화면에 그려짐 — 채점 항목 3은 이것만 셈), `fallback`(창을 못 붙였거나 숨겨졌거나 보이기 전에 통화가 끝나 알림으로 대신함), `hidden`(fallback 중 예외 없이 붙었는데 3초 안에 안 보인 것), `unconfirmed`(권한 검사는 거짓인데 보인 것 — 그려진 쪽으로 세지 않고 알림 유지), `recent[]`(최근 20통화, 한 통화에 `day`, `at`(시:분), `result`, `cause`(ok, okRetry, drawnDespiteFalse, hidden, `addView:<예외>` 등), `canDraw`, `canDrawAfter`, `mode`(AppOps 원래 모드), `pid`, `ageS`, `cold`, `locked`, `car`, `btAudio`, `commDevice`, `drawMs`, `error`, `out`만). **v4.0 r21-2:** 창을 못 붙였거나(addView 예외) 붙였는데 3초 안에 안 보이면 0.6초 뒤, 다시 실패하면 2초 뒤 같은 창을 다시 붙인다(다시 붙인 창도 3초에 판정). 원인 부호가 40자를 넘으면 뒤쪽 항목을 통째로 뺀다. `retried`(다시 붙여 그려진 통화, `drawn`에도 셈), `today.causes`{원인 부호: 건수}(실패한 순간마다 하나: `hidden` 또는 `add:<예외 이름>`, 뒤에 `:d0`(권한 표시가 거짓) `:m<앱옵 원래 모드>`(0이 아닐 때) `:cold`(프로세스 5초 미만) `:lk`(잠금) `:off`(화면 꺼짐), 차가운 시작이면 `:x<지난 프로세스가 끝난 이유 ApplicationExitInfo REASON_*, 10=사용자>:<m5·m30·h2·h12·old 지난 시간>`. 예 `add:BadToken:cold:x10:m5`), `recent[]`에 `retries`, `fails`(실패 부호를 -로 이음), `screenOn`, `callState`(RINGING, OFFHOOK), `exit`, `exitAgo` | `today.fallback + today.unconfirmed`가 **하루 1번이라도**(v4.0 r21-2, 옛 앱의 `noPermission`만 있으면 3번)이면 워치독 이슈 "통화 카드가 통화 순간에 뜨지 않아요"(원인 코드는 `recent[]`) |
| `callCard` v4.1 r22-2 | 횟수: `flipCalls`(통화 시작 허용·통화 중 `:d0` 실패·끝 허용), `deniedAtStart`, `deniedAtEnd`, `fallbackShown`(대체 알림이 1초 뒤 떠 있음), `fallbackMuted`(알림 꺼짐·카드 채널 중요도가 높음 아래·알림 권한 없음). `today.firstFailHm`(그날 첫 실패 KST 시분, 1709=17:09), `today.okBeforeMs`(그 직전 마지막으로 그려진 시각), `today.installedMs`(앱 마지막 설치·업데이트). 원인 부호 `:r<원래 모드>`(제한 반영 모드와 다를 때), `:u1`~`:uo`(설치 뒤 시간), `:is`/`:ip`/`:ik`/`:in`/`:io`(설치한 쪽 종류). `recent[]`에 `rawMode`, `upd`, `inst` | `flipCalls`가 실패 통화 수와 같으면 권한 자체는 켜져 있고 통화 중에만 막힌다. `:r0`이 붙으면 시스템 제한 |
| `callCard` v4.3 r24-1 | 통화 시작 때 권한 표시가 거짓이면 창을 붙이지 않고 바로 알림(원인 `denied`, 원인 부호 `denied:d0:…`), 다시 붙이기는 권한이 참인데 실패한 경우만. 횟수 `noticeTaps`(통화 카드 알림을 눌러 앱으로 들어온 수), `today.noticeMs`(통화 시작부터 그 통화의 첫 카드 알림까지 오늘 중앙값 ms, 숫자만). **r24 검토:** `fallbackSeen`(카드가 안 그려진 통화(fallback·unconfirmed 판정) 중 알림이 1초 뒤 실제로 떠 있던 통화 수, 통화 단위 — 잠금 화면에서 그려진 카드 곁 알림은 세지 않음). 통화의 첫 카드 알림만 머리 알림으로 울리고(소리·진동 없는 채널) 다시 그릴 때는 조용히 갱신. `power.today`·`prev`의 `budgetMin`은 그날 장부에 적힌 예산 | 워치독 통화 카드 이슈는 카드도 알림도 안 보인 통화가 있을 때만: `fallbackSeen`이 있으면 (fallback+unconfirmed)−fallbackSeen, 없으면 (fallback+unconfirmed)−fallbackShown+fallbackMuted, 둘 다 없으면 옛 규칙. `noticeMs`가 수백 ms를 넘으면 카드 파일 읽기가 느린 것 |
| `permissions` (v3.1, v3.6.1) | `phoneState`, `overlay`, `redirectRole`, `installAllowed`; v3.6.1부터 `pid`(하트비트를 쓴 프로세스 번호), `processAgeS`(프로세스 나이 초), `overlayMode`(`SYSTEM_ALERT_WINDOW` AppOps 원래 모드: 0 허용, 1 무시, 2 거부, 3 기본, 4 포그라운드, -1 못 읽음) — 카드 `recent[]`의 `pid`·`mode`와 맞춰 봄 | `phoneState=false` 24시간이면 워치독 이슈 |
| `recordingGap`, `recordingGapVerdict` (v3.1) | 최근 하루 통화와 녹음 파일·연결 수, 판정 코드(`ok`, `noRecording`, `partial`, `noMatch`, `folder`, `tooMany`) | `ok`가 아닌 같은 판정이 2일이면 워치독 이슈 |
| `followup`, `results`, `storeOpenError`, `transcriptionFailed`, `droppedItems`, `duplicateSkipped`, `latency` (v3.1) | 녹음 없음 알림 수, 결과 적용 실패·bad·받고 못 적용한 수, 저장소 열기 오류 코드(있을 때만), 자막 실패 수, 근거 부족으로 버린 수, 중복 건너뜀 수, 통화 끝→결과 지연 분위수(7일 이동) | `latency`의 옛 분위수는 기록 시각 오염 진단 전까지 판단 근거로 쓰지 않음. v3.7 값은 아래 `latency` 줄 |
| `transcription` (v3.2) | 자막 실패 사유별 수, 길이 구간별 대기·완료, `long48h`(100초 넘는 통화 완료율), `oldestWaitMin`, 실행 수 | `long48h.ratePct` 80 미만 24시간이면 워치독 이슈 |
| `latency.segments`, `latency.day`, `latency.over7d` (v3.7 r17-3) | 옛 `latency` 안에 더해짐. `segments`{`endToText`(통화 끝→자막 끝), `textToUpload`(자막 끝→요청 올림), `uploadToApplied`(올림→결과 적용)}, 각각 {p50Min, p90Min, n, over7d}(최근 7일 결과가 적용된 통화, 처음 정리 제외; 7일 넘는 값은 버리지 않고 `over7d`로 셈). `day`{p50Min, p90Min, n, waiting}: 오늘(KST) 끝난 통화만의 통화 끝→결과 적용 분 — 아직 결과가 없는 통화도 지금까지 기다린 시간으로 넣고(하한) `waiting`이 그 수. `over7d`: 통화 끝→적용이 7일 넘은 수 | 채점 항목 2(`day`). 가장 긴 구간이 어디인지는 `segments`와 `trace` |
| `trace[]` (v3.7) | 최근 50통화(통화 끝 기준, 오래된 것부터)의 단계 시각: `endMin`(그날 0시부터 분), `day`, `durS`, `foundS`(녹음 발견), `textStartS`, `textEndS`, `uploadS`, `appliedS` — 모두 통화 끝에서 몇 초 뒤인지, 못 간 단계는 null. id·상대 정보 없음 | 지연이 가장 긴 단계를 하나로 특정(DESIGN_V7 3.4) |
| `transcription.window14` (v3.7) | {created, failed, failedPermanent, days(14)}: 최근 14일에 대기열에 들어온 녹음 수, 그중 FAILED로 끝난 서로 다른 녹음 수, 그중 영구 실패 수(누적 `transcriptionFailed`는 재큐 때마다 부풂) | 채점 항목 9 |
| `guard` (v3.3) | 숫자 가드 계수(숫자만, 없으면 null). 함께 있던 `golden`과 `bench`, `samples`, `review`는 v6.1에서 지움 | |
| `recordTime.fileVsRecordMin` (v3.4) | 기록 시각 차이 구간별 수 | |
| `messages.mailError` (v3.4, **v3.7에서 지움**) | 메일 오류 코드별 수였다. 메일 기능을 지우면서 `messages` 묶음이 하트비트에서 빠졌다 | |
| `kakao`, `report` (v3.5) | `kakao{on, linked, sent, failed, lastSentMs, error, texts(마지막 보고가 몇 통이었나, v3.7 빌드 1052; **v7.1.2:** 새벽 정리 보고(`report.source`가 `routine`)이고 `style`이 `list`인 날 `texts`−`cards`가 1이면 말풍선 뒤에 "뒤늦게 정리된 통화" 글이 나간 것이다. `late[]`의 `n` 합이 5 이상인 날만 나가고, 이 글이 실패해도 `failed`와 `error`에는 세지 않는다), plainRetried(링크 없는 글이 안 가서 앱 링크로 다시 보낸 누계), **r18:** style(마지막 보고가 `list` 리스트 말풍선, `text` 글, `picture` 그림; 보낸 적 없으면 null), cards(마지막 보고의 리스트 말풍선 수), listFallback(리스트가 안 가서 글로 대신 보낸 누계), web(마지막 보고에 [웹으로 보기]가 붙었나), **v4.4 r25-2:** webLen(마지막 보고의 웹 보기 조각 `#d=` 글자 수), webCut(상한에 맞추느라 줄인 절 수), webMax(지금 쓰는 조각 상한, 기본 2,000, 아래 `kakao.webMax`), **v7.1:** client{mode(`on`/`guide`/`off`), day(마지막 발주처 회의 초안의 보고 날짜), texts(간 글 수, 안내 포함), error(안 간 까닭, `CUT_OFF`는 보내다 끊김, `LATE`는 정리가 늦게 끝나 홈에만 있음), drop(폰이 초안을 버린 까닭 `SHAPE`/`MONEY`/`REASON`/`MASK`/`NUMBER`)}, tags{important, confirm, request, regular, optional}(마지막 보고의 챙길 일 분류별 건수, 숫자만)}`: 스위치 "카카오톡으로 받기", 연결, 다 나간 날 누계, 실패 누계, 마지막으로 다 나간 시각, 오류 코드. `report{day, source}`: 마지막으로 보낸 보고 날짜와 출처(`routine` 새벽 정리 보고서, `phone` 06:00 폰 폴백), **v7.1.1:** lateMs(새벽 정리가 06:00 뒤에 끝나 그 보고서를 폰이 뒤늦게 읽은 마지막 시각). **v3.7:** `report.coverage`{day(보고 날짜), yesterdayCalls(녹음 있고 개인 번호 아닌 어제 통화), inReport(보고에 들어간 수, 폰 폴백이면 0), pending(아직 글자로 바꾸거나 분석 중인 수), failed(v4.0 r21-1: 녹음을 글자로 바꾸지 못한 수 — 시도가 전부 FAILED이고 기다리거나 끝난 판이 없으며, 영구 실패이거나 다시 시도를 다 쓴 녹음(다시 시도될 것은 빼고, DESIGN.md 3.12 정의). yesterdayCalls에 들어 있고 inReport·pending에는 없다. 카톡 첫머리에 "어제 글자로 못 바꾼 통화 n건"), atMs, source}(마지막 보고, 없으면 null), `report.recent[]`{day, yesterdayCalls, inReport, pending, failed}(최근 7일 보고, 오래된 것부터) | `linked=true`인데 `lastSentMs`가 이틀 아침 연속 오늘이 아니면, 또는 `linked=false`에 `error`가 `TOKEN_*`이면 워치독 이슈. `inReport / yesterdayCalls` < 80%가 평일 이틀 연속이면 워치독 이슈 "아침 보고에 빠진 통화가 많아요" |
| `callCard` v4.6 r27-2·r27-3 | **키 뜻(세는 자리):** `shown`·`locked`은 통화마다 한 번, 창을 붙일 때 잠금이 아니었나(`shown`)·잠금이었나(`locked`). `drawn`·`fallback`·`unconfirmed`은 통화마다 한 번, 창을 붙이고 3초 뒤(잠금이면 풀린 뒤 3초, 또는 통화가 먼저 끝날 때) 내린 판정. `fallbackShown`은 통화마다 한 번, 그 통화에 카드 알림이 **한 번이라도** 올라갔고 1초 뒤 실제로 떠 있었으면 — 판정과 무관해 `drawn` 통화에도 세진다. `fallbackSeen`은 안 그려진 통화 중 알림이 떠 있던 통화만. `ignored`는 개인·제외 번호(카드도 알림도 띄우지 않고 아무것도 남기지 않음). **잠금 화면에서 울린 통화는 카드와 알림을 함께 올린다**(시스템이 창을 몰래 가릴 수 있어서). 그래서 카드가 그려진 날에도 `fallbackShown`은 `locked` 근처까지 오른다. **11/23:** drawn 31 = shown 25 + locked 6, fallbackShown 7(잠금 6 + 1건은 키로 못 가림 — 추정: 통화 중 권한 표시가 거짓이 된 때의 알림), ignored 2(calls 33 − drawn 31 − fallback 0의 나머지). **r27-3(검토 H2):** 3초 판정이 "그려짐"이어도 지금 권한 표시가 거짓이면(읽기 오류도 거짓) 떠 있던 알림을 내리지 않는다(그 전에는 붙인 뒤 3초 안에 거부로 바뀌어 올린 알림을 판정이 지울 수 있었다) | 채점 v5(`drawn + min(fallbackSeen 또는 fallbackShown, fallback+unconfirmed)`)는 알림 쪽을 안 그려진 통화 수까지만 세므로 잠금 곁 알림이 두 번 세지지 않는다(11/23도 31/31) |
| `callCard.staleFirst` (v6.7) | 카드가 뜬 통화 중 첫 줄이 기한이 8일 넘게 지난 할 일이던 수(통화마다 한 번) | 지금은 숫자 확인 표시(`unsure`)가 붙은 할 일만 그럴 수 있다 |
| `callCard` v4.7 재통화 줄 | v6.7에서 "오늘 09:12 통화(3분), 정리 중이에요" 줄과 `repeatToday`, `repeatPending`, `repeatFact`, `repeatShown`을 없앴다. 앞 통화의 내용이 아니라 통화가 있었다는 사실만 말하는 줄이라서다. 옛 폰의 숫자는 받아도 읽지 않는다 | 이 줄만 있던 카드가 사라지므로 채점표 3번의 도달률은 v6.7부터 내려간다(분모에 카드 없는 통화가 들어 있어서). 고장이 아니다 |
| `callCard` v4.8 r29-1·r29-2·r29-4 | 오는 전화에서 카드가 안 그려져 울리는 동안 대체 알림이 올라가 있었으면, 받은 뒤 같은 알림을 한 번 더 알리게(`setOnlyAlertOnce(false)`) 다시 올림 — 통화마다 한 번, 그 뒤 갱신은 다시 조용히. **r29-4:** 받은 뒤 1초에 기본 디스플레이가 켜져 있으면 그때, 꺼져 있으면(귀에 댐, 근접 센서) 통화 중 디스플레이가 다시 켜진 0.3초 뒤에 알림(디스플레이를 못 읽으면 1초에). 사용자가 이 채널에 소리나 진동을 켜 두었으면 하지 않음(세지 않음). 그 사이 끊긴 통화, 거는 전화, 카드가 그려진 통화, 잠금 화면에서 카드 곁 알림, 판정이 알림을 내린 통화, 창 다시 붙이기를 기다리는 중에는 하지 않음. 횟수 `noticeAgain`(받은 뒤 다시 알린 통화 수, 통화 단위, `ignored` 제외, 올리기에 실패하면 세지 않음), `noticeAgainLate`(그중 디스플레이가 켜지기를 기다렸다 알린 수), `today.noticeAgainMs`(받음 → 다시 알림 오늘 중앙값 ms, 숫자만; 표본은 폰에만 — 귀에서 뗀 시각이 섞임) | `noticeAgain`이 `deniedAtStart` 중 받은 오는 전화 수와 비슷해야 함. `noticeAgainLate/noticeAgain`은 귀에 대고 받는 비율, `noticeAgainMs`가 수 초~수십 초면 통화 중 귀에서 떼는 시각. 화면에 실제로 튀어나왔는지는 기록으로 알 수 없음 — 실기기로 확인. `score.py`·`watchdog.py`는 이 키를 읽지 않음 |
| `callCard` v4.9 r30-1·r30-2 | Android 16(API 36) 이상에서 카드 대체 알림(잠금 화면 카드 곁 알림, 받은 뒤 다시 알림, 서비스 자리에 올라간 알림 포함)이 Live Update 승격을 요청한다 — extras `android.requestPromotedOngoing`=true(`Notification.EXTRA_REQUEST_PROMOTED_ONGOING`, 36.1에 추가돼 컴파일 SDK 36에는 없는 상수라 문자열로), 칩 글자 `setShortCriticalText`: 열린 할 일 `할 일 N건`(10건부터 `할일 N건`, 100건부터 `할일 99+`), 없고 오늘 정리 중 통화 줄이 있으면 `오늘 통화`, 둘 다 없으면 글자 없음. 매니페스트 `POST_PROMOTED_NOTIFICATIONS`(일반 권한). 그 아래 버전은 그대로. **`callCard.promote`** `{api36:bool, canPost:bool\|null, asked:n, promoted:n}` — `api36` 하트비트 때 SDK≥36, `canPost` 하트비트 때 `NotificationManager.canPostPromotedNotifications()`(API 36 미만이나 못 읽으면 null), `asked` 오늘(KST) 승격을 요청한 알림이 올라간 통화 수, `promoted` 그중 올린 1초 뒤 `getActiveNotifications()`에서 그 알림에 `FLAG_PROMOTED_ONGOING`(0x40000)이 실제로 붙어 있던 통화 수(통화 단위, `fallbackSeen`과 같은 확인 자리). 같은 값이 `promoteAsked`·`promoted`로 누적·`today`에도 있음 | `promoted/asked`가 "삼성이 칩으로 받아 주는가"의 답: 0이면 One UI가 외부 앱 승격을 막거나 `canPost`가 거짓(설정 화면에 한 줄과 단추가 보임). 칩이 상태 표시줄에 실제로 보였는지는 기록으로 알 수 없음 — 실기기로 확인. `score.py`·`watchdog.py`는 이 키를 읽지 않음 |
| `use` (v3.7) | {today, prev}: 그날(KST) 사용 횟수 {day, opens(앱을 앞으로), homeSec(홈을 본 초), taskDone([다 됐어요]), notifTap(알림으로 엶), cardExpand(카드 띠 펼침 — 카드 자체 집계 `callCard.today.expanded` 값을 읽음), kakaoOpen(카톡 보고 버튼으로 엶)}. `prev`는 전날(앱을 안 연 날은 0, 첫 집계 전은 null). 내용·시각 없음 | 채점 항목 10(v4.0) |
| `feedback` (v3.9) | {wrong, undone}: 체크할 일의 [틀렸어요]를 누른 수와 그것을 [되돌리기]한 수, v3.9 설치 뒤 누계(숫자만, 어떤 일인지 없음). `undone`에는 띠에서 바로 되돌린 것과 나중에 "끝낸 일 보기"에서 되돌린 것이 다 든다. 틀린 일 자체는 새벽 정리 state의 `wrong[]`(최근 14일, 제목·업체)로만 간다. v3.9 전 앱에는 없음 | 채점 항목 4·10의 실사용 보조 지표. 주 1회 집계(7절) |
| `dbTables` (v3.7) | 봉인 저장소의 표별 크기: {day, atMs, totalRows, totalChars, top[]}, `top`은 글자 수(다음 행 수) 큰 표 8개 {name, rows, chars, dChars(지난 집계 뒤 글자 수 변화, 처음은 null), dRows(v5.6, 행 수 변화)}. v5.6부터 `rest`{표 이름: [행, 글자, dChars, dRows]}에 나머지 표 모두(최대 40, 옛 빌드가 센 다음 첫 집계는 변화 null). 표 이름만, 내용 없음. 첫 집계 전 null | v3.8 저장소 작업의 재료. `dbPercent` ≥ 70이면 워치독 이슈 본문에 큰 표 3개 |
| `dbPrune` (v3.8) | 마지막 수집 원장 정리(하루 한 번, 업데이트 뒤 첫 실행): {day, atMs, deleted{표 이름: 지운 행 수}(`discovery_intake_requests` 같은 내용 확인 요청, `vault2_pending` 끝난 금고 접수, v5.1 `versionRequests` 새 내용 요청, v5.6 퇴역을 켠 날만 `queueRows` 수집 줄·`documents` 문서 행), charsBefore, charsAfter(전체 글자 수, 건너뛰면 null), skipped(건너뛴 사유: `IN_CALL` 통화 중, `QUEUE_UNREADABLE` 수집 줄을 못 읽음, `COPY_FAILED` 사본 실패(3일 이어지면 사본 없이 정리. v5.6 퇴역·3일 보관의 사본은 포기하지 않고 기다린다: `dbRetire.copyWaitMs`), `NO_LEDGER` 원장 없음, v5.7 `PRUNE_ERROR:코드` 정리가 예외로 끝나 되돌려짐(코드나 예외 이름); 정리했으면 null. 건너뛰면 1시간 뒤 다시, 하루 최대 6번), ms(봉인까지 걸린 시간), copyAtMs(정리 전 사본을 만든 시각, 사본이 없으면 null), copy(`made` 이번에 만듦, `kept` 보관 중, `deleted` 7일 지나 지움, `none` 사본 없이 정리함, null 정리 전)}. 같은 날 뒤에 끝난 "지운 줄 0"이나 건너뜀은 그날 앞의 실제 삭제 결과를 덮지 않는다. 첫 정리 전 null | `dbTables`는 정리 뒤 다시 센 값. 워치독 저장소 이슈 본문에 한 줄. **판정 시점:** 첫 정리는 직전 3일치를 남기므로 `dbPercent`가 30 근처로 내려가는 것은 업데이트 3~4일 뒤다 |
| `dbWrite` (v5.7) | 통화 저장소 전체를 한 번 쓰는 데 걸린 시간(내용 만들기·암호화·파일, 형식 2의 첫 증명 포함): {day, n(그날 쓴 횟수), p50Ms(가운데 값, 25% 안에서 크게 나올 수 있음), maxMs, prev{전날의 같은 값}} | 쓰기가 느려지면 녹음 접수의 임대 시간 120초를 넘겨 새 통화가 늦게 들어온다. `db.format`을 바꾼 날은 p50Ms를 전날(prev)과 견준다. 앱이 하트비트 사이에 끝나면 그 사이 값은 빠진다 |
| `dbRetire` (v5.6) | 옛 기록 퇴역의 세기(정리와 같은 트랜잭션, 매 정리 실행): {day, atMs, days(센 기준 일수: 켜면 그 값, 꺼짐이면 30), retireDays(실제 걸린 값, 꺼짐 0), keepDays(버전 요청 보관 14 또는 3), cutoffMs(센 컷오프: 켜면 저장된 컷오프와 오늘 기준 중 늦은 것), storedCutoffMs(발견이 실제 쓰는 컷오프 = max(10/1, 저장값)), scopes(수집 범위 수), bySelection{current 지금 선택, old 옛 선택}, byStatus{상태: 수}(지금 선택), byAge{d30,d45,d60,d90}(그 일수로 퇴역할 지금 선택 행), eligible(지금 선택에서 지울 행), held(컷오프 앞이지만 일이 남은 행), recent(컷오프 뒤), noMeta(판단할 내용이 없는 행) — current = eligible + held + recent + noMeta, docs(지울 문서 행), oldRoots(옛 선택 머리 행), pins(옛 선택만 붙잡고 있는 요청 id), versionReq3(3일 보관이면 지금 지울 버전 요청 수, -1은 못 셈), chars(지울 행의 글자 수 합), unreadable, copyWaitMs(퇴역·3일 보관의 사본을 못 만들어 기다리기 시작한 시각, 아니면 null), charsAfterRetire(퇴역 삭제 직후 전체 글자 수, 켜지 않았으면 null), ms(세기 시간), skipped(`IN_CALL`: 통화 중이라 세기도 미룸, 그날 센 값이 있으면 덮지 않음)}. v5.7: held를 나눈 heldNew(한 번도 저장 못 함)·heldPending(접수가 열려 있음)·heldErr{오류 코드: 수}, 컷오프와 상관없이 지금 선택의 RETRY 전체를 나눈 retryNew·retryPending·retryErr, 그중 금고 장부에도 접수가 열려 있는 retryVault와 그 접수 뒤 장부 판(`board_state`)이 바뀌어 더는 붙일 수 없는 retryStale. v6.5.2: RETRY 녹음의 나이 retryAge{lt14 14일 미만, d14 14~30일, d30 30~60일, d60 60일 이상, unknown 녹음 시각 모름}(합 = RETRY 수)와 retryOldestDays·retryNewestDays(가장 오래된 것·새 것의 일수). 오류 코드는 많은 순 8개, 나머지와 코드 꼴이 아닌 것은 `other`, 오류가 없으면 `NONE` | 켠 뒤 `dbPrune.deleted.queueRows` = eligible + 옛 선택 행 수. `chars`는 행·문서·머리 글자만 더한 값이라, 같은 실행에서 풀려난 요청(pins)과 봉인 파일의 빈칸 정리는 빠져 실제 감소(`charsBefore`−`charsAfter`)보다 작게 나온다. 두 스위치의 효과는 `charsBefore`→`charsAfterRetire`(퇴역)와 `charsAfterRetire`→`charsAfter`(나머지 정리)로 나눠 읽는다 |
| `autoClose` (v5.9, 세는 법 `v:3`은 v6.1) | 닫기 규칙을 지난 분석에 되짚은 숫자(하루 한 번, 아무것도 닫지 않는다): {v, day, ms, items, err(`SLOW`/`FAILED`), r1, r2{d14,d21}, r3{d3,d7,d14}, now, skipNow, clock, plan, mentionMs}. 규칙마다 seen(닫은 뒤 14일 안에 들을 기회가 있던 것), upd·near·done·talk2(다시 언급됨, 하나로만), talk1(낱말 하나까지 넓게 본 것, talk2 포함), quiet(기회 없음), young(14일이 안 지남), guarded(돈·수량·안전 등 지킴 낱말), noKey(상대도 업체도 모르는 일. v:4까지는 둘을 held 하나로 셌다), tidyMade(새벽 정리가 만든 일, 비율에 안 넣음), cos(업체 수) | 되살아남 비율 = (upd+near+done+talk2)/seen. talk1로 잰 비율이 두 배를 넘으면 켜기 전에 까닭을 본다. 켜는 조건은 설계 v5.9 6절과 11절. **`v:1`(v5.9 빌드)과 `v:2`(v6.0 빌드)의 숫자는 판정에 쓰지 않는다.** v6.7부터 `plan`과 `clock`, `mentionMs`는 「닫기 규칙 세기」 참고. `err`가 있으면 그 뒤로 못 센 것이고 나머지 숫자는 `day`에 센 마지막 것 |
| `oldPartsGone` (v6.2) | v6.1에서 지운 기능이 폰에 남긴 작업·설정·파일·키를 모두 치웠고, 그 파일들이 지금도 없음(`true`/`false`). 청소는 하트비트를 보낸 뒤에 돌아 한 시간 늦게 보일 수 있음 | 업데이트 뒤 하루가 지나도 `false`면 청소가 매시간 실패하는 것. 통화 소리가 풀린 채 남았을 수 있다 |
| `dueTime` (v6.3) | 약속 시각 {given, unquoted, open, sameDay(v6.7)}: 숫자만. `sameDay`는 최근 7일(결과가 온 날 기준)에 받은 시각 중 통화한 그날의 약속이던 수 | `remind.pastOnArrival`의 분모 |
| `remind` (v6.4) | 약속 시각 전 한 줄: mode와 누계 숫자("약속 시각 전 한 줄" 절). `pastOnArrival`(v6.7)은 최근 7일의 `dueTime.sameDay` 중 결과가 왔을 때 이미 지난 시각이던 수. 7일보다 오래된 통화의 늦은 첫 분석은 둘 다에 안 넣는다 | `pastOnArrival`/`sameDay`가 크면 분석이 늦어 그날 약속을 못 알리는 것 |
| `notif` (v6.7) | 알림이 어떻게 끝났는지, 최근 7일 합: {종류: {posted, tap(눌러서 엶, 통화 뒤 확인 알림은 메모 답장도), dismiss(밀어서 지움), left(6시간 넘게 그대로), off(알림이나 채널이 꺼짐, 또는 채널 중요도가 앱이 만든 것보다 낮음)}}. 종류는 morningLoud, morningQuiet, evening, card(통화 카드 알림), followup(통화 뒤 확인), remind(약속 전 한 줄), status, selfCheck, update이고 하나도 없던 종류는 빠진다. 알림마다 먼저 온 끝 하나만, 올린 날(KST)에 센다. 떠 있는 알림을 고쳐 올린 것은 새로 세지 않는다. 내용·시각 없음. 폰에는 15일치를 둔다(v6.9의 저녁 알림 규칙이 14일을 본다) | posted = tap + dismiss + left + 끝을 모르는 것(앱이 스스로 거둔 것, 재부팅, 아직 떠 있는 것). **밀어서 지운 것은 읽은 것도 안 읽은 것도 아니다.** 못 세는 것: 시스템 설치 화면을 바로 여는 업데이트 알림의 누름, 통화 뒤 확인 알림 묶음의 머리를 누른 것, card의 left(통화가 끝나면 앱이 거둔다) |
| `morning` (v6.9) | {mode(`old`/`new`), hour(지금 아침 알림 시각), eveningRests(저녁 알림이 쉬고 있나)} | "아침 알림의 소리" 절 |
| `tidy` (v6.7) | 마지막으로 올린 새벽 정리 state의 크기: {stateTasks(할 일 수), stateBytes}. v6.7 뒤 한 번도 안 올렸으면 null | 새벽 정리가 읽는 양. 계속 늘면 정리가 한도에 걸리기 쉽다 |
| `vault` (v5.8) | 하루 한 번 정리 뒤 금고의 봉인 녹음 파일 수: {day, atMs, files, loose(장부가 가리키지 않는 파일: 진행 중 접수와 깨진 접수가 남긴 것), v6.5.2 포기한 옛 녹음(`OldIntakes`: 접수가 끊긴 뒤 장부가 바뀌어 다시 붙일 수 없고 14일이 지난 것): givenUp(지금까지 포기한 수), givenUpNew(이번에), fuse(한 번에 200건이 넘어 포기하지 않은 수, 0이 정상), dropped(이번에 지운 봉인 사본, 실행 한 번에 최대 30. 업데이트 직후와 건너뛴 정리의 재시도도 돌아 하루에는 더 많을 수 있음), dropFailed(지우다 실패), dropHeld(원본을 확인하지 못해 남긴 수), 남은 loose를 나눈 looseGivenUp(포기한 접수가 적어 둔 파일)·looseOpen(살아 있는 접수의 파일)·looseOther(아무 접수도 적어 두지 않은 파일, 세기만 하고 지우지 않음). 통화 중이거나 오류로 안 돌았으면 null} | `files`가 1,000을 넘어도 접수는 막히지 않는다(v5.8 전에는 끊긴 접수의 이어받기가 막혔다). `loose`가 계속 늘면 접수가 자주 끊기는 것. 폰 녹음 폴더의 원본은 건드리지 않는다. 포기한 녹음은 `byStatus`에서 RETRY가 아니라 `HELD_EXCLUDED`로 센다. 봉인 사본은 포기한 다음 실행부터, 지우기 직전에 폴더의 원본을 끝까지 읽어 크기와 내용(SHA-256)이 접수 때와 같을 때만 지운다. 확인하지 못하면(원본 없음, 폴더 권한 없음, 제외한 연락처, 오류) 남긴다(`dropHeld`, `looseGivenUp`) |
| `dbFull` (v3.8) | 통화 봉인 저장소가 **전체 한도**(지금 상한, 기본 16MiB·10만 행) 때문에 쓰기를 거절한 기록(`TEXT_STORE_CAPACITY_REQUIRES_REVIEW`, 호출부가 삼켜도 셈): {count(누계), firstMs, lastMs}. 거절이 없으면 count 0 | `lastMs`가 24시간 안이면 워치독 이슈, 폰 신호등 "통화 정리" 줄 주황 "저장 공간이 다 찼어요" |
| `dbRowTooBig` (v3.8) | 그 밖의 크기 거절(한 행 1MiB 초과, 또는 카드 파일 등 다른 봉인 저장소): {count, lastMs} | 신호등·워치독에는 쓰지 않음(원인 조사용) |

v3.1 이전 앱(11/6 아침 폰은 v3.1, 1040)은 v3.2 이후 키(`transcription`, `update`, `messages`, `recordTime`, `golden`, `guard`)를 보내지 않는다. v3.6 이하 앱은 v3.6.1·v3.7 키(`callCard.drawn` 등, `latency.segments`·`day`, `trace`, `use`, `dbTables`, `report.coverage`)를 보내지 않고, v3.7 앱은 `messages`를 보내지 않으며 v3.8 키(`dbPrune`, `dbFull`)도 없다. 워치독은 키가 없으면 그 규칙을 건너뛴다.

`callLog` 안:

| 키 | 뜻 |
|---|---|
| `allowed` | 통화 기록 읽기 권한이 있는가(false면 `deviceTotal`, `latestDeviceLogMs`가 null이고 비교하지 않음) |
| `fromMs`, `todayFromMs` | 아래 두 묶음의 시작: 10/1 0시(KST), 오늘 0시(KST) |
| `since`, `today` | 10/1 이후와 오늘의 폰 통화 기록: `total`, `incoming`(받은 전화), `outgoing`(건 전화), `missed`(부재중), `rejected`(거절), `other`(차단·음성사서함 등 나머지), `recorded`(받은/건 통화 중 녹음과 짝지어진 수), `unrecordedCalls`(통화했는데 녹음이 없는 수), `personal`(개인 번호 통화 수). 유형별 수와 `personal`은 폰 통화 기록(CallLog provider)에서, `recorded`와 `unrecordedCalls`는 앱이 저장한 call_log에서 센다. 폰 쪽 수는 폰이 아직 들고 있는 것만이라 `since`는 `phoneFromMs`가 10/1보다 늦으면 10/1부터가 아니다(v5.3) |
| `latestDeviceLogMs`, `latestStoredLogMs` | 폰 통화 기록의 가장 최근 항목 시각, 앱이 저장한 call_log의 가장 최근 시각. 앞이 뒤보다 많이 앞서면 저장이 따라오지 못함(앱 저장은 매시간 우편함 틱에서) |
| `deviceTotal`, `storedTotal` | 폰과 앱이 둘 다 들고 있는 구간(`phoneFromMs`부터)의 폰 통화 기록 건수(제외 번호 빼고, 최대 20,000건까지 셈)와 앱이 저장한 건수. v5.3부터: 폰은 최신 통화만 들고 옛것부터 지우므로(갤럭시 2000건) 그 전 구간은 비교하지 않음 |
| `phoneFromMs`, `storedAllTotal` | 폰이 들고 있는 가장 오래된 통화 시각(제외 번호 포함, 없으면 10/1, 권한 없으면 null)과 10/1 이후 앱 저장 전체 건수(v5.3) |
| `mismatchSinceMs` | 두 건수가 처음 달라진 시각(0: 같음). 2시간 넘게 다르면 워치독 이슈 |

이름, 전화번호, 파일 이름, 폴더 경로, 통화 내용은 이 파일에 절대 넣지 않는다(PhoneStatusTest가 확인). `droppedSegments`, `cleaned`는 넣지 않는다.

### status/calllog.txt (통화 목록 대조표)
11/4 사용자 결정(아내 동의)으로 폰이 매시간 틱에서 하트비트 다음에 올린다. 사람이 읽는 UTF-8 텍스트이고 **이름과 번호 전체가 들어 있다**. 그래서 비공개 우편함에만 올리고 앱 화면, 로그, 알림, "문제 알리기"에는 쓰지 않는다. 직전에 올린 것과 내용이 같으면(첫 줄 시각 제외, 해시 비교) 올리지 않는다. 폰 통화 기록(CallLog provider)을 직접 읽고, 앱 쪽은 저장된 call_log와 기록을 읽기만 한다. 사용자가 "기록 안 함"으로 정한 번호(LocalPrivacy)는 이름과 번호 자리가 `(제외 번호)`다.

- 첫 줄: 만든 시각(KST)과 앱 버전. 둘째 줄 요약: 폰 기록 건수, 앱 저장 건수, 빠진 건수(폰에 있고 앱에 없음), 앱에만 있는 건수, 중복 건수(같은 번호·같은 시각(초)·같은 통화 시간이 둘 이상, 또는 한 녹음이 두 통화에 짝지어짐). 요약과 아래 세 구역은 매번 10/1 이후 전체로 센다.
- 구역: `[빠진 통화 (폰에 있고 앱에 없음)]`, `[앱에만 있는 기록]`, `[중복]`, `[최근 48시간]`(매번), `[10/1 이후 전체]`(KST 날짜가 바뀐 뒤 첫 틱에만 채우고, 나머지 시간엔 `(하루 한 번 갱신, 마지막 갱신 YYYY-MM-DD HH:MM)`만. 전체 목록은 그 시각의 커밋 이력에서 본다).
- 한 줄: `MM-DD HH:MM | 종류(받은/건/부재중/거절/기타) | 통화 m분 s초 | 전화부 이름(없으면 -) | 번호 전체 | 앱 저장 O/X | 녹음 O/X | 분석 완료/대기/개인/없음 | 기록 id`. 기록 id는 그 기록의 우편함 파일 이름(inbox/, results/의 해시) 앞 8자라 요청·결과 파일과 바로 맞춰 볼 수 있다(기록 id 원문에는 번호가 들 수 있어 쓰지 않음).
- 이 파일 내용은 대화나 터미널 출력에 옮기지 않는다. 확인은 GitHub 화면이나 예약 작업이 하고, 보고에는 건수만 쓴다.

### status/last-run-hourly.json, status/last-run-tidy.json (예약 작업 자가 보고)
v3.4부터 루틴마다 파일이 하나다(새벽 정리가 매시간 분석의 상태를 덮어쓰지 않게). 한 줄 JSON이고 결과 커밋과 따로 "status" 커밋으로 올라온다. 옛 `status/last-run.json`은 v3.3까지 두 루틴이 함께 쓰던 것으로, 워치독과 폰은 새 파일이 없을 때만 읽는다. 자세한 형식은 `docs/routines/self-report.md`와 각 지시문의 "마지막 단계".

| 키 | 뜻 |
|---|---|
| `routine` | `hourly` 또는 `tidy` |
| `startedMs`, `endedMs` | 실행 시작과 끝 |
| `processed`, `skipped`, `failed`, `batches` | 매시간: 결과를 만든 항목 수, 건너뛴 수, 실패 수, 읽은 요청 파일 수. 새벽: 읽은 기록 수, 건너뛴 수, 실패 수, 제안 항목 수 |
| `model`, `limitHit` | 쓴 모델, 사용 한도 오류를 만났는지 |
| `ledgerRev` | 이번에 쓴 장부 rev |
| `promptVersion`, `promptMismatch` | 지시문 버전, 요청의 버전이 달랐는지(폰 업데이트 전 과도기 버전은 제외) |
| `loggedTranscript` | 항상 false여야 한다 |
| `repoOk`, `pushed` | 시작할 때 저장소를 받았는지(pull), 결과 커밋을 push했는지(결과가 없었으면 true) |
| `leftover` (매시간) | 한 실행 처리 상한 20건 때문에 다음 실행으로 남긴 요청 파일 수 |
| `cron` 또는 `crons` (매시간) | 예약 작업의 실제 cron. 폰이 결과를 가져갈 시각(다음 예정 실행 +3, +8, +15분)을 정하고 워치독이 빠진 실행을 센다 |

읽는 순서: `status/last-run-hourly.json`의 `endedMs`가 직전 예정 슬롯 뒤인가 → `pushed`가 false면 저장소 쓰기 문제 → `limitHit`가 true면 한도 → inbox에 파일이 있는데 `processed`가 0이면 작업이 일을 안 함(`leftover`가 있으면 다음 실행이 이어서 함) → `promptMismatch`가 true면 폰과 지시문 버전이 어긋남. 폰도 `endedMs`를 설정 키 `routineEndedMs`로 받아 신호등 "분석" 줄에 쓴다(예정 실행을 2회 놓치면 주황).

### 워치독 (루틴 안에서 도는 감시)
v3.4(11/6)부터 워치독은 Actions가 아니라 두 예약 작업 안에서 돈다. 매시간 분석과 새벽 정리가 자가 보고를 push한 뒤 마지막 단계로 `python3 tools/watchdog.py --root . --apply bllue583-commits/ieum-inbox --out /tmp/ieum-watchdog-plan.json`을 실행한다. 예전 ieum-inbox의 Actions 워치독(`.github/workflows/watchdog.yml`, 3시간마다)은 비공개 저장소 Actions 결제 실패로 11/5 03:40부터 8회 연속 시작하지 못해 지웠고, 앱 저장소의 사본 `tools/inbox/watchdog.yml`도 지웠다.

원본은 이 저장소의 `tools/inbox/watchdog.py`, 시험은 `test_watchdog.py`(ci가 돌림)다. release-apk가 배포 때 ieum-inbox의 `tools/watchdog.py`로 올린다(11/6 아침 두 파일 같음). 아래 규칙으로 검사해 문제마다 라벨 `ieum-watch` 이슈를 `gh api`(REST)로 하나 만들고, 같은 제목의 열린 이슈가 있으면 댓글도 달지 않으며, 정상으로 돌아오면 "정상으로 돌아왔어요." 댓글과 함께 닫는다. 새 이슈가 있으면 루틴 답 첫 줄이 "확인 필요: 감시 이슈 n건"이 된다. gh 인증이 없는 등 명령이 실패하면 루틴은 그 단계만 건너뛴다. 루틴 자체가 멈추면 워치독도 멈추므로 폰 신호등 "분석" 줄이 둘째 눈이다.

| 이슈 제목 | 조건 |
|---|---|
| 폰이 조용해요 | `status/phone.json`이 없거나 `atMs`가 12시간 넘음. 본문에 마지막 하트비트의 `consent`, `folder`, `batteryFree`, `standbyBucket`(RARE, RESTRICTED, NEVER), `notifyAllowed`, `lastDiscoveryMs`로 짐작한 원인을 붙인다 |
| 녹음 가져오기가 멈췄어요 | 폰은 살아 있는데 마지막으로 끝까지 살펴본 시각(`lastDiscoveryMs`)이 12시간 넘음. `lastDiscoveryAttemptMs`가 있으면(v2.6~) 한 번도 성공 못 한 0도 셈, 없으면 0은 건너뜀 |
| 통화 목록을 빠뜨리고 있어요 | 폰은 살아 있는데 `callLog.deviceTotal`과 `storedTotal`이 다르고 `mismatchSinceMs`가 2시간 넘음(권한 없으면 건너뜀) |
| 자막이 밀려요 | 처음 정리 중(`firstPass.done=false`)이면 남은 자막이 있는데 마지막 자막(`lastTranscribedMs`)이 24시간 넘었을 때만. 아니면 `newQueuedCount`가 있는 하트비트(v2.6~)는 새 녹음의 `newOldestQueuedMs`가, 옛 하트비트는 `oldestQueuedMs`가 6시간 넘음. v3.6부터 충전을 기다리는 녹음(`power.waiting.n`)은 빼고 센다. v5.6부터 `power.today` 또는 `prev`의 `budgetHit`가 `min`·`pct`(낮 배터리 예산을 다 쓴 날)이면 새 녹음 기준을 6시간 대신 36시간으로 본다 |
| 새 버전이 설치되지 않아요 | 폰이 받아 둔 새 버전(`updateAvailableCode` > `versionCode`)이 `updateReadySinceMs`부터 24시간 넘게 그대로 |
| 폰 저장 공간이 거의 찼어요 | `dbPercent`가 80 넘음 |
| 폰 저장소를 70% 넘게 쓰고 있어요 (v3.7) | `dbPercent`가 70 이상 80 이하(80 넘으면 위 이슈 하나만). 본문에 `dbTables.top`의 큰 표 3개 v3.8부터 `dbPrune`의 마지막 정리 한 줄도 |
| 옛 녹음을 거르는 날짜가 너무 앞서 있어요 (v7.1.1) | `dbRetire.storedCutoffMs`가 오늘 0시(KST)에서 29일 전보다 늦음. 새 통화가 빠질 수 있고, 날짜는 새 빌드로만 내린다 |
| 폰 저장소 크기가 안전선에 가까워요 (v7.1.1) | `dbFormat.limitMiB`가 16보다 크고 `dbFormat.plainBytes`가 15,000,000 이상. 17,825,792부터는 본문에 안전선을 넘었다고 적는다 |
| 폰 저장소가 다 차서 저장이 안 돼요 (v3.8) | 하트비트 `dbFull.lastMs`가 24시간 안(저장소가 크기 때문에 쓰기를 거절함). 본문에 누계와 `dbPrune`의 마지막 정리 한 줄(지운 행 수나 건너뛴 사유) |
| 우편함 오류가 계속돼요 | 같은 `lastInboxError`가 `lastInboxErrorSinceMs`부터 2시간 넘음 |
| 통화 카드가 통화 순간에 뜨지 않아요 (v3.6.1, 전 제목 "통화 카드 권한이 꺼져 있어요") | 하트비트 `callCard.today.fallback + unconfirmed`가 하루 1번 이상(v4.0 r21-2; 옛 앱의 `noPermission`만 있으면 3번 이상, 잠금이라 알림만 띄운 `locked`는 세지 않음). 본문에 `drawn`·`retried` 수, `recent[]`의 최근 원인 코드, `today.causes`의 오늘 실패한 순간 |
| 업데이트 실패 | `lastUpdateError`가 있음(단 `USER_ACTION_REQUIRED`, `INSTALL_SOURCE_NOT_ALLOWED`는 아래 옛 버전 규칙이 말함) |
| 폰이 옛 버전에 머물러 있어요 | `app/version.json`의 versionCode가 하트비트 `versionCode`보다 높고, version.json이 마지막으로 바뀐 커밋부터 24시간 넘음(하트비트가 12시간 안일 때만) |
| 루틴 지시문이 옛 버전이에요 | 루틴별 자가 보고의 `promptVersion`이 version.json의 `promptVersion`(매시간)·`tidyVersion`(새벽)과 다름. version.json이 바뀐 뒤 끝난 실행만 본다 |
| 전화 상태 권한이 빠졌어요 | 하트비트 `permissions.phoneState=false`가 24시간(v3.1~ 하트비트만) |
| 통화가 녹음되지 않고 있어요 / 통화가 일부만 녹음되고 있어요 / 녹음 폴더를 읽지 못해요 / 녹음 폴더에 파일이 너무 많아요 / 녹음은 있는데 통화기록과 이어지지 않아요 | `recordingGapVerdict`가 `noRecording` / `partial` / `folder` / `tooMany` / `noMatch`로 2일(48시간) 같음 |
| 긴 통화의 자막이 끝나지 않아요 | `transcription.long48h.ratePct`(100초 넘는 통화 완료율)가 80% 아래로 24시간 |
| 분석이 멈췄어요 | inbox/의 가장 오래된 요청이 루틴이 도는 시간(03~05시와 07~23시, v3.7. 전에는 07~23시)으로만 세어 3시간 넘음(파일이 처음 커밋된 시각 기준) |
| 루틴이 일을 안 해요 | 매시간 자가 보고의 `processed`가 0인데 inbox에 요청이 있음(한도에 걸린 실행은 제외) |
| 루틴이 한도에 걸렸어요 | 매시간 자가 보고의 `limitHit`가 true |
| 루틴 지시문 버전이 달라요 | 매시간 자가 보고의 `promptMismatch`가 true |
| 새벽 정리가 메모를 못 쓰고 있어요 (v6.3) | 매시간 자가 보고의 `memoAgeH`가 84 이상(36시간이 지나면 매시간 분석이 메모를 대신 쓰고, 그렇게 이틀이 이어진 때) |
| 매시간 분석이 예정 시각에 돌지 않았어요 | `status/last-run-hourly.json`(또는 옛 `last-run.json`)의 "status" 커밋이 자가 보고 cron상 2슬롯 연속 없음(슬롯 40분 뒤부터 셈, analyze 커밋 기준이 아니다. 조용한 날엔 원래 없다). 매시간 자가 보고가 한 번도 없으면 건너뜀 |
| 루틴이 결과를 저장소에 올리지 못했어요 | 매시간·새벽 자가 보고의 `pushed`가 false |
| 우편함 토큰이 곧 만료돼요 | 폰이 올린 `tokenExpiresMs`가 14일 안(없으면 건너뜀) |
| 아침 보고서가 안 만들어졌어요 (v3.5) | 한국 시각 05:30이 지났는데 `report/<오늘>.json`이 없음(파일이 있는지만 봄). 새벽 정리 자가 보고 `promptVersion`이 7 이상일 때만. 새벽 정리(v3.7부터 05:05, 전에는 04:46)의 워치독은 05:30 전이라 실제로는 07:34부터의 매시간 워치독이 본다. 본문에 `reportWritten` |
| 카카오톡 보고가 안 갔어요 (v3.5) | 하트비트 `kakao.on`이 참(키가 없으면 참으로 봄), `kakao.linked=true`, 09:00이 지났는데 `lastSentMs`가 어제 00:00 전(두 아침 연속), 어제 09:00 전부터 연결돼 있었을 때만 |
| 카카오톡 연결이 풀렸어요 (v3.5) | `kakao.on`이 거짓이 아니고 `kakao.linked=false`, `kakao.error`가 `TOKEN_`으로 시작 |
| 폰 배터리를 많이 써요 (v3.6) | 하트비트 `power.today.battery.min`이 60분 넘고, 같은 하트비트의 `power.prev`나 다른 날의 이전 하트비트 `today`도 60분 넘음(2일, 하루 예산 20분의 3배) |
| 충전을 기다리는 녹음이 쌓여요 (v3.6) | `power.waiting.n` > 0이고 `power.waiting.oldestMin`이 36시간(2160분) 넘음. 이 녹음들은 "자막이 밀려요"에서 빼고 센다(`newQueuedCount`가 `waiting.n`보다 많을 때만) |
| 자막 조각이 버려지고 있어요 (v3.6) | `power.today`와 `power.prev` 모두 `killedChunkMs + deadlineMs`가 실행 ms(`battery.ms + plugged.ms`, 없으면 분 × 60,000)의 20% 넘음 |
| 받아쓰기가 헛돌고 있어요 (12/11) | `power.today`의 `…Skips` 합(`levelFallingSkips` 빼고)이 300 초과, `wakeBurstMin` ≥ 3, 또는 `plugStale` ≥ 300(12/12, 수리 뒤 하루 약 100이라 올림). 본문은 숫자만(끊은 분 `wakeBurstCut`, 시스템 충전 여부 `plugStaleSysCharging`·`plugStaleSysNot`). 기준은 지난 한 달 하루 최대 101번 |
| 아침 보고에 빠진 통화가 많아요 (v3.7) | 하트비트 `report.coverage`·`report.recent[]`(와 지난 하트비트)로 본 가장 최근 보고와 그 앞 평일 보고가 모두 `inReport / yesterdayCalls` < 80%(통화 날짜 기준 평일 이틀 연속, 주말은 건너뜀). 가장 최근 보고가 어제 보고보다 오래됐으면 건너뜀 |
| Claude 밖 감시가 멈췄어요 (v6.6) | 앱 저장소 `inbox-watch.yml`의 마지막 예약 실행이 26시간 넘음(한 번도 안 돌았으면 파일이 올라온 때부터). `--apply`일 때만 보고, 읽지 못하면(아직 `main`에 없음, 예약 작업 환경에 권한 없음) 건너뛰고 출력에 "outside watch not readable"이라고 찍는다 |

위가 `tools/inbox/watchdog.py`의 규칙 전부다(11/13, v3.5 규칙 3개, v3.6 규칙 3개, v3.7 규칙 2개, v3.8 규칙 1개 포함 이슈 제목 34개; v6.6에서 1개 더함; v3.6.1에서 카드 규칙 제목이 바뀜).

토큰 이슈가 열리면: 새 토큰을 만들어 앱 저장소 비밀 `IEUM_INBOX_TOKEN`을 바꾸고 배포한다. 만료 뒤에는 폰이 업데이트도 못 받으므로 만료 전에 해야 한다. **키 교체(5절 "서명 키 교체")를 끝내기 전에는 토큰을 바꾸지 않는다**: 그 전에는 서명 키가 토큰에서 나오므로(`IEUM_SIGNING_SEED`는 비어 있음) 토큰을 바꾸면 서명이 바뀌어 업데이트가 막힌다. 교체가 끝난 뒤(`app/version.json`의 `seedIndependent=true`를 폰이 설치)에는 서명이 토큰과 무관하다. 폰이 새 버전을 받고 다음 하트비트를 올리면 이슈는 저절로 닫힌다.

### Claude 밖 감시와 실행 잠금 (v6.6)
워치독은 두 예약 작업 안에서 돌아 Claude가 멈추면 함께 멈춘다. 그래서 이 저장소의 `.github/workflows/inbox-watch.yml`이 GitHub의 예약으로 우편함의 `status/last-run-hourly.json`과 `last-run-tidy.json`을 본다. 확인 시각은 하루 다섯 번(06:40, 09:10, 13:10, 17:10, 21:10)이고, 예약은 매시 23분에 걸어 둔다. 처음에는 예약도 다섯 번이었는데 GitHub이 몇 시간씩 늦게 시작하거나 빠뜨려(12/24~26에 하루 세 번만, 06:40 것은 10:50쯤) 바꿨다. 실행은 늘 그때까지 지난 마지막 확인 시각을 판정한다. 예약은 기본 가지에서만 돌므로 **`main`에 있는 사본이 실제로 도는 것**이고, 원본과 시험(`tools/inbox/test_inbox_watch.py`)은 `feature/lean-calls`에 있다. 고치면 두 곳을 같게 올린다.
- 실패 조건: 매시간 분석이 그 확인 예정 시각 기준 3시간 넘게 없음(06:40만 4시간: 04:34 실행 하나가 빠진 것으로는 울리지 않고 03:34까지 둘이 빠져야 울림), 오늘 새벽 정리가 없거나 보고서를 못 씀(그날 처음 도는 실행이 몇 시든 알림), 우편함을 세 번 읽어도 못 읽음.
- 알림: 이 저장소에 라벨 `inbox-watch` 이슈를 하나만 열고(저장소 주인에게 배정) 계속되면 댓글을 단다. 분석은 확인 시각마다, 새벽 정리는 하루에 한 번만 알리고, 이미 알린 것을 다시 본 실행은 실패로 끝내지 않는다(실패마다 메일이 가므로). 알린 것은 이슈와 댓글의 `told` 표시로 안다. 분석과 오늘 새벽 정리가 모두 정상이면 닫는다. 로그와 이슈는 공개라서 시간 수, 참·거짓, 응답 번호만 적는다.
- 일부러 한 번 실패: 예약 실행이 저장소 변수 `WATCH_FAIL_ONCE`(없으면 `v6.6`)의 값마다 정상인 날 한 번 실패한다. 다시 시험하려면 새 값을, 끄려면 `off`를 넣는다. 낸 적이 있는지는 이슈 본문의 표시로 안다.
- 이 감시가 멈춘 것은 위 표의 "Claude 밖 감시가 멈췄어요"가 본다.

`tools/run_lock.py`(원본 `tools/inbox/run_lock.py`, 시험 `test_run_lock.py`)는 같은 예약 작업이 둘 겹치지 않게 한다. 처리할 것이 있는 실행만 `status/hourly.lock`(새벽 정리는 `status/tidy.lock`)을 올리고, 30분이 안 된 남의 잠금이 있으면 자가 보고 없이 "다른 실행이 처리 중"으로 끝난다. 결과를 올린 뒤 지운다. 죽은 실행의 잠금은 30분 뒤 다음 실행이 넘겨받으므로 매시간 분석은 손댈 일이 없다. **새벽 정리가 중간에 죽은 뒤 30분 안에 손으로 다시 돌리면 "다른 실행이 처리 중"으로 끝난다.** 30분을 기다리거나, 먼저 돌던 실행이 정말 끝난 것을 확인하고 우편함의 `status/tidy.lock`을 지운 뒤 돌린다. 잠금을 걸 수 없으면(네트워크, 스크립트 없음) 예전처럼 그냥 돈다. 우편함 이력의 "lock on", "lock off" 커밋이 이것이다.

설치와 확인(배포 때, 개발 세션):
1. 복사는 release-apk가 한다(`tools/inbox/watchdog.py` → `tools/watchdog.py`, `tools/inbox/run_lock.py` → `tools/run_lock.py`, `docs/routines/hourly.md`·`tidy.md` → `routines/`, 바뀐 것만, version.json보다 먼저). 배포 없이 급히 바꿀 때만 손으로 ieum-inbox에 커밋한다.
2. 예약 작업 환경에 ieum-inbox 이슈 쓰기 권한(gh 인증)이 있는지 본다. 없으면 워치독 단계만 건너뛰고 루틴은 계속 돈다.
3. 수동 확인: ieum-inbox를 받은 폴더에서 `--apply` 없이 `python3 tools/watchdog.py --root . --out /tmp/ieum-watchdog-plan.json`을 돌리면 이슈를 열지 않고 지금 보이는 문제 목록만 쓴다. 실제 반영은 예약 작업 실행 기록의 마지막 줄 "watchdog: n opened, m closed"와 `gh issue list -R <owner>/ieum-inbox -l ieum-watch`로 본다.
4. 이슈 본문은 고정 문장과 시각, 개수, 참거짓뿐이다. 우편함 파일 내용은 읽지 않는다.

### 카카오 리스트 보고 설정 (r18, 사용자가 카카오 개발자 콘솔에서 할 일)

빌드는 두 값(비밀이 아님. v4.1부터 `release-apk.yml`에 기본값이 있고, 같은 이름의 저장소 변수 — Settings > Secrets and variables > Actions > Variables — 가 있으면 그 값이 이긴다)을 읽는다: `IEUM_KAKAO_WEB_BASE`(웹 보기 주소, 비면 [웹으로 보기] 없음)와 `IEUM_KAKAO_LIST_TEMPLATE_ID`(사용자 정의 리스트 템플릿 ID, 비면 기본 리스트 3개씩 top 6). 템플릿은 웹 주소가 있을 때만 쓰이므로 **웹 도메인을 먼저**, 템플릿을 다음에 한다. 둘 다 다음 release-apk 빌드부터 들어간다.

웹 도메인 등록(웹 보기를 켤 때):
1. 오케스트레이터가 사용자에게 알린 뒤 앱 저장소의 GitHub Pages를 켠다(기본 브랜치의 `/docs`). 보기 페이지는 `docs/report/index.html`이므로 주소는 `https://<계정>.github.io/ieum-app/report/`이다. 이 페이지가 기본 브랜치에 합쳐져 있어야 한다.
2. 카카오 개발자 콘솔(developers.kakao.com) > 내 애플리케이션 > 이음 앱 > [앱] > [제품 링크 관리] > [웹 도메인]에 `https://<계정>.github.io`를 등록한다(카카오 문서: 등록되지 않은 도메인은 사용할 수 없다).
3. 저장소 변수 `IEUM_KAKAO_WEB_BASE`에 `https://<계정>.github.io/ieum-app/report/`(끝의 `/`까지)를 넣는다.
4. 카카오가 웹 버튼이 붙은 말풍선을 거부하면 폰은 웹 버튼 없이 한 번 더 보낸다(하트비트 `kakao.web=false`로 보임).

사용자 정의 리스트 템플릿(항목 5개, top 10을 보낼 때):
1. 콘솔 [도구] > [메시지 템플릿](`https://developers.kakao.com/tool/template-builder/app`)에서 이음 앱을 고른다(템플릿은 앱별이고 다른 앱의 ID는 쓸 수 없다).
2. 새 템플릿을 **리스트형**으로 만든다.
3. 헤더 제목에 `${H}`를 적는다. 헤더 링크는 앱 실행(Android 실행 파라미터 `screen=tasks`).
4. 아이템 리스트에 아이템을 **5개** 만들고 n번째(1~5) 아이템에 제목 `${Tn}`, 설명 `${Dn}`, 이미지는 [사용자 인자]로 `${In}`를 넣는다(카카오 문서: 이미지를 사용자 인자로 넣으면 보낼 때 이미지 URL을 준다, 리스트 아이템 이미지 최대 800×800, 5MB). 아이템 링크는 공통 링크(앱 실행 `screen=tasks`).
5. 버튼을 2개 둔다. 버튼 1 "웹으로 보기": 개별 링크, 모바일 웹과 PC 웹 모두 `https://<계정>.github.io/${WEB}`(카카오 문서: 웹 링크의 도메인이나 경로에 사용자 인자를 쓸 수 있다). 버튼 2 "앱으로 보기": 개별 링크, Android 앱 실행 파라미터 `screen=tasks`.
6. 저장한 뒤 템플릿 설정 화면의 [메시지 템플릿 정보]에 나오는 템플릿 ID를 저장소 변수 `IEUM_KAKAO_LIST_TEMPLATE_ID`에 넣는다.
7. 인자 이름은 영문, 숫자, `_`만 된다. 폰이 보내는 값: `H` 머리, `T1`~`T5` 제목, `D1`~`D5` 요청일과 업체, `I1`~`I5` 분류 그림 URL(올리기 실패면 빈 값), `WEB` 웹 보기 주소의 도메인 뒤 경로와 `#d=` 조각(예 `ieum-app/report/#d=` 뒤에 조각). 확인하지 못한 것: 인자 값에 `#` 조각이 그대로 살아 링크가 되는지, 빈 이미지 인자가 어떻게 보이는지, 콘솔의 정확한 버튼 문구. 첫 아침에 말풍선을 눌러 보고, 안 되면 템플릿 ID를 비우면 기본 리스트(3개씩)로 돌아간다.

**실제로 만든 것(11/19, v4.1):**
- 웹 도메인 `https://bllue583-commits.github.io` 등록(기본 웹 도메인). GitHub Pages는 `feature/lean-calls` 브랜치의 `/docs`(Settings > Pages, "Deploy from a branch"), `docs/.nojekyll`로 정적 파일 그대로 올린다. 보기 주소 `https://bllue583-commits.github.io/ieum-app/report/`.
- 템플릿 ID `139143`("이음 아침 보고 5줄", 리스트형). 위 3~5와 다르게 한 것: **공통 링크는 "사용 안 함", 헤더와 아이템 5개는 링크 없음**(눌러도 이동하지 않는다 — 사용자 11/12 "누르면 앱으로 넘어가는 게 불편"). 공통 링크에 앱 실행을 두면 개별 링크를 건 [웹으로 보기]에도 Android 앱 스킴이 딸려 붙어서(콘솔의 컴포넌트별 링크 상세에 그렇게 보임) 껐다. 버튼 1 [웹으로 보기]는 개별 링크로 모바일 웹·PC 웹만 `기본 웹 도메인/${WEB}`, 버튼 2 [앱으로 보기]는 개별 링크로 Android 앱 스킴 `screen=tasks`만. 이미지는 아이템마다 사용자 인자 `${I1}`~`${I5}`(200×200, Center Crop).
- 두 값은 저장소 변수 대신 `release-apk.yml`의 기본값으로 들어 있다(같은 이름의 저장소 변수가 있으면 그 값이 이긴다). 기본 리스트(3개씩, 웹 버튼 없음)로 돌아가려면 두 기본값을 `''`로 바꿔 배포한다.
- Pages는 Actions로 올라가므로 커밋 글에 `[skip ci]`가 있으면 그 커밋은 올라가지 않는다. `docs/report/`를 고친 커밋에는 `[skip ci]`를 쓰지 않는다. 무료 요금제에서는 저장소가 공개일 때만 Pages가 된다(비공개로 돌리면 [웹으로 보기]가 404).
- 확인한 것(11/19, 개발자 도구의 "나에게 사용자 정의 템플릿으로 메시지 발송"으로 견본을 사용자 카톡에): 5줄 모양, 인자 값의 `#d=` 조각이 링크에 그대로 남아 웹 보기가 열린다. 처음에는 `talk_message` 동의가 없어 403이었고 토큰을 다시 받아 보냈다. 아직 확인하지 못한 것: 폰이 올린 분류 그림이 5줄 템플릿에 붙는 모양, 아내 폰의 [앱으로 보기].

### 우편함 설정 `app/config.json` (배포 없이 바꾸는 값)

우편함(ieum-inbox) 기본 브랜치의 `app/config.json`은 직접 쓰지 않고 **앱 저장소의 `ops/inbox-config.json`을 고쳐 `feature/lean-calls`에 push**한다(`[skip ci]`를 넣지 말 것). `inbox-config` 워크플로가 `tools/inbox/config_check.py`로 검사한 뒤(문자열 "true", 오타 난 키, 범위 밖 숫자는 거절) 우편함으로 옮긴다. 폰은 하트비트(매시간)를 보낸 뒤 이 파일을 한 번 읽으므로(`RemoteConfig`) 바뀐 값은 그다음 하트비트에 보인다.

- **파일이 없거나(404), 네트워크 오류이거나, 읽을 수 없는 내용이면 모든 값이 그대로다(v6.1).** v6.0까지는 404면 `power`, `kakao`, `site`가 기본값으로 돌아갔다.
- 파일은 있는데 블록이 없을 때: `power`, `kakao`, `site`는 기본값으로 돌아가고, `db`, `tasks`, `update`는 폰에 저장된 값이 그대로다. 그래서 검사기는 `db`, `tasks`, `update` 블록과 그 안의 키를 빼는 것을 거절한다.
- `"update": {"enforce": true}`(v5.5): 서명된 업데이트만 설치. 켜기만 되고 끄기는 안 된다. v6.0까지는 검사기가 이 블록을 거절했다.
- `bench`, `samples`, `review`는 v6.1에서 지운 부분의 블록이다. 있어도 폰이 읽지 않고, 빼도 된다.
- **v6.1이 처음 하트비트를 보낸 뒤** 지운 부분(엔진 측정대, 측정 표본, 골든 측정 화면, 확인 요청)이 폰에 남긴 작업, 설정, 파일, 키를 한 번 지운다(`OldParts`). 통화 소리가 풀린 채 남을 수 있던 `bench-samples-tmp/`와 `review-whole.wav`도 들어 있다. 하나라도 실패하면 다음 시간에 다시 한다.

**하루 배터리 예산 (v4.3 r24-3):** 같은 파일에 `"power": {"budgetMin": 40}`을 두면 폰이 하트비트 때 같이 읽어 그날부터 배터리로 글자로 바꾸는 하루 한도(분)로 쓴다. 정수 10~60만 받고(검사기가 거절), 없거나 범위 밖·문자열이면 20분. 네트워크 오류면 마지막 값 유지. 조각 예상 상한(예산의 절반)과 충전기 꼬리 판단, 설정 화면의 "한도 n분"도 같은 값. 하트비트 `power.budgetMin`(지금 쓰는 값), `power.budgetSrc`(`default`/`config`). 채점 6번의 25분은 그대로라 40분 주는 6번 미충족으로 적는다.

**배터리 몫 상한 (v4.6 r27-1):** 같은 `power`에 `"budgetPct": 10`을 두면 하루 배터리 실행이 쓸 수 있는 배터리 용량의 몫(%)으로 쓴다 — 분 한도(`budgetMin`)와 둘 중 먼저 닿는 쪽에서 멈추고(`budgetHit`=`min`/`pct`), 읽는 길·저장·네트워크 오류 때 마지막 값 유지는 `budgetMin`과 같다. 정수 3~15만 받고(검사기가 거절), 없거나 범위 밖·문자열·null이면 5. `budgetMin`만 있는 옛 설정은 그대로 유효(몫은 5). 이 몫은 실행 동안 **폰 전체**가 쓴 전하량(`CHARGE_COUNTER` 차이, `today.batteryUah`)으로 재므로 통화·화면이 겹치면 앱 몫보다 크게 잡힌다(11/23: 예산 40분인데 22분에서 `pct`로 멈춤 — 그날 약 255mAh, 용량의 5%). 하트비트 `power.budgetPct`(지금 쓰는 값), `power.budgetPctSrc`(`default`/`config`), `today`·`prev`의 `budgetPct`(그날 장부에 적힌 값). `pct`로 멈춘 날 설정 화면의 배터리 줄은 "(한도 n분)" 대신 "오늘은 휴대폰 배터리가 많이 닳아서 남은 녹음은 충전할 때 바꿔요"라고 말한다.

**밤 따라잡기 (v5.0 r31-1, DESIGN_V8 11-2):** 같은 `power`의 `"nightMin": 150`은 KST 00:30~05:00에 충전기 없이 다음 아침 보고에 들어갈 녹음(어제 00시부터, 길이 상관없이, 짧은 것부터)을 배터리로 돌리는 밤 한도(분)다. 정수 0~180만 받고(검사기가 거절), 없거나 범위 밖이면 150, **0이면 끔**(배포 없이 되돌리기). 읽는 길·저장은 `budgetMin`과 같다. 배터리 60% 이상, 밤 실행이 쓴 전하가 용량의 12% 미만일 때만 돌고, 04:45 뒤에는 새로 시작하지 않는다. 낮 예산(`budgetMin`·`budgetPct`)과 30분 간격은 보지 않고 먹지도 않는다. 하트비트 맨 위 `power.nightMin`·`nightMinSrc`(`default`/`config`), `today`·`prev`의 `night`{runs, ms, min, audioMs, audioMin, uah, mAh, firstMs(첫 밤 실행 시작 ms)}·`nightMin`(그날 값)·`nightHit`(min, pct, none). 판정: 늦게 충전한 밤 다음 날 `prev.night.min` > 0이고 05:00 대기 0, 일찍 충전한 밤은 0. `prev.night.mAh`가 120분에 700을 넘으면 `nightMin`을 줄인다.

**웹 보기 조각 상한 (v4.4 r25 검토):** 같은 파일에 `"kakao": {"webMax": 3000}`을 두면 폰이 하트비트 때 같이 읽어 다음 아침 보고부터 [웹으로 보기] 조각(`#d=`)의 상한(글자 수)으로 쓴다. 정수 1000~6000만 받고(검사기가 거절), 없거나 범위 밖·문자열이면 2,000(지금 잘 가는 약 1.7천 자 근처). 넘으면 덜 중요한 절부터 줄이고 웹 화면 맨 아래에 "더 많은 내용은 앱에서 볼 수 있어요". 카카오가 더 긴 템플릿 인자를 받는지 시험한 뒤 올린다. 하트비트 `kakao.webMax`(지금 쓰는 값), `kakao.webLen`, `kakao.webCut`.

**발주처 회의 초안 (v7.1):** 같은 `kakao`에 `"client"`를 두면 회의 날 초안을 다룬다. `"on"`(기본, 열쇠가 없어도 이것): 아침 보고 뒤 안내 글, 초안 글, 홈 카드. `"guide"`: 안내 글과 홈 카드만. `"off"`: 아무것도 보내거나 보이지 않고, state에 `clientDraft`를 싣지 않아 새벽 정리도 쓰지 않는다. 끌 때는 `webMax`를 그대로 둔 채 `"kakao":{"webMax":5900,"client":"off"}`로 올린다(빌드 필요 없음, 폰은 다음 하트비트 뒤). 05:30 전에 급하면 우편함의 그날 보고서에서 `client`를 뺀다(`python3 tools/report_check.py report/날짜.json --drop-client`). 이미 간 글은 되돌릴 수 없다. 초안이 안 간 것은 아침 보고 실패로 세지 않는다. 홈 [복사] 누름은 `use.clientCopy`.

**일정 날씨의 현장 위치 (v4.5 r26-1):** 같은 파일에 `"site": {"lat": 37.39, "lon": 126.64, "label": "송도"}`를 두면 폰이 하트비트 때 같이 읽어 다음 아침 보고부터 그 좌표의 예보를 받는다. 위도 33~39, 경도 124~132의 숫자, `label`은 한글·영문 12자 안(없으면 "현장"). 하나라도 틀리면 검사기가 거절하고, 폰은 없거나 틀린 블록을 인천시청 근처(37.4563, 126.7052, "인천")로 쓴다. 폰의 위치는 쓰지 않는다(위치 권한 없음). 날씨 자료는 Open-Meteo(열쇠 없음, 비상업 무료, 하루 1만 번 한도 — 폰은 하루 한 번), 자료 조건 CC BY 4.0이라 홈과 웹 보기의 일정 아래에 "날씨 Open-Meteo, <label> 기준"을 적는다. 상업 앱이 되거나 구독·광고를 붙이면 Open-Meteo 유료 조건을 다시 볼 것.

## 5. 배포와 업데이트 흐름

1. `feature/lean-calls`에 PR로 합친다(v5.5부터 `main`은 배포하지 않는다). 앱 작업은 시험 브랜치에서 CI를 통과시킨 뒤 합친다.
2. `ci`(android-ci.yml, `feature/**`·`main` push 중 `android/**`, `tools/**`, `run_gradle.py`, `third_party/**`, `docs/routines/**`, `docs/VERSION`, `docs/UPDATE_NOTE.txt`, ci·release 워크플로가 바뀐 것): 도구 시험(`tools/`, `tools/inbox/`, `tools/release/`의 파이썬 시험; 서명 키 교체 스크립트 시험은 임시 씨앗으로 실제 apksigner를 돌린다), 화면 규칙 검사, 내보내기 검사(`tools/scan_export.py`: 비밀 값은 실패, 개인 경로는 경고), 비밀 스캔(v3.8: `tools/secret_scan.sh`, gitleaks 8.24.3을 체크섬 확인 뒤 전체 이력에 돌림, `.gitleaks.toml`의 예외는 커밋 98ab599의 공개 시험 키 하나; 발견 1건 이상이면 실패, 도구를 못 받으면 경고), 업데이트 문구 알림(앱 코드가 바뀌었는데 `docs/UPDATE_NOTE.txt`가 그대로면 경고), JVM 단위 테스트와 lint(debug lint와 v3.8부터 `lintVitalRelease`).
3. `update-smoke`(update-smoke.yml): 같은 push에서 함께 돈다. 마지막으로 성공한 배포 이후 AndroidManifest.xml, IeumApplication, StartupReceiver, CallSinkImpl, 빌드 설정(*.gradle.kts, gradle.properties, Gradle wrapper) 중 하나라도 바뀌었으면(`tools/needs_update_smoke.sh`) 에뮬레이터에 직전 릴리스를 깔고 새 APK를 덮어 설치해 시작, 충돌 없음, 예약 작업 다섯 개 이상을 확인하고, 앱이 스스로 새 APK를 설치하는 경로도 본다(지금은 경고만, `IEUM_SELF_INSTALL_STRICT=1`이면 실패). 아니면 바로 끝난다. 에뮬레이터가 켜지지 않으면(러너 문제) 한 번 자동 재시도하고, 두 번 모두 안 켜지면 "Emulator did not boot (infra)" 단계가 실패로 남는다.
4. `release-apk`: 같은 커밋의 ci 통과를 기다린다(40분). 3의 조건에 해당하면 update-smoke의 "Install, update, start" 단계 통과도 기다린다(70분). 앱 설치·덮어 설치·실행 실패나 시간 초과면 배포하지 않는다. 에뮬레이터가 재시도 뒤에도 켜지지 않은 경우(인프라)만 경고를 남기고 배포한다. v3.8부터 빌드는 `assembleRelease`(디버깅 불가, 합성 도구 꺼짐, 축소 없음, debug와 같은 서명 설정)이다. 서명 키는 저장소 비밀에서 만들고(`IEUM_SIGNING_SEED`가 있으면 그것, 없으면 `IEUM_INBOX_TOKEN`에서; cryptography 50.0.2 고정), 직전 릴리스 APK와 서명 인증서 지문이 다르면 배포하지 않는다. 직전 APK를 못 받으면 version.json의 `certSha256`과 비교하고, 그것도 없으면 경고만 남긴다. `IEUM_ROTATE=1`이면 새 키(`IEUM_SIGNING_SEED_V2`)와 우편함의 계보로 다시 서명하고 계보 사슬을 검사한다(아래 "서명 키 교체"; 직전 배포를 전혀 알 수 없으면 경고가 아니라 배포 중지). 통과하면 ieum-inbox에 릴리스 `v<빌드 번호>`(빌드 번호 = 1000 + 실행 번호)를 만들고, 지시문 둘과 워치독을 `routines/`·`tools/`에 바뀐 것만 올린 뒤, `app/version.json`(versionCode, versionName=`docs/VERSION`, apk, sha256, size=APK 바이트 크기, notes=`UPDATE_NOTE.txt` 첫 줄 120자, promptVersion, tidyVersion, certSha256, v3.8부터 buildType, seedIndependent, 회전 서명이면 lineageSha256)을 올린다. 배포 뒤 비밀 스캔 건수를 `status/secrets-scan.json`에 올린다(실패해도 배포에는 영향 없음). 오래된 릴리스는 3개만 남긴다(정리 실패는 경고만). v5.5부터는 세 작업이다: `build`(여기까지, APK는 초안 릴리스로 올리고 version.json을 만든다) → `sign`(환경 `release-sign`, version.json만 받아 서명) → `publish`(봉투 검사, 초안 공개 → 키 계보(회전 때만) → 지시문·워치독 → `app/version.signed.json`(봉투) → `app/version.json` 순서로 올림, 정리, 비밀 스캔). 아래 "version.json 서명". 트리거는 `feature/lean-calls` push(v5.5부터 `main`은 뺌: 10월 코드라 배포되면 옛 앱이 깔린다) 중 폰이나 우편함에 실제로 가는 것이 바뀐 것과 수동 실행(v4.0 r21-4): `android/**`, APK 빌드 입력(`run_gradle.py`·`ops/update-key.pub`, `third_party/**`, `tools/build_android_whisper.py`), `docs/routines/**`, 우편함으로 복사하는 `tools/inbox/watchdog.py`·`tools/report_check.py`, `docs/VERSION`·`docs/UPDATE_NOTE.txt`, APK에 들어가는 공개 시험 음성 `tools/audio/**`, release 워크플로. 점수기·시뮬레이터·평가 도구·문서만 바꾼 push는 배포하지 않는다(도구 시험은 ci에서 그대로 돈다). 배포를 시작하는 경로는 모두 ci도 시작한다(ci 경로에 `docs/routines/**`, 버전 파일, `run_gradle.py`, `third_party/**`를 더함 — release-apk가 같은 커밋의 ci를 기다리므로; `tools/release/test_release_paths.py`가 배포 ⊆ ci를 확인).
5. 폰은 결과 받기 때마다 `app/version.json`을 ETag로 읽고(처음 보는 높은 versionCode면 바로 확인), 6시간 주기와 앱을 열 때도 확인한다. 네트워크 종류와 상관없이 받고, 가능하면 누르지 않고 설치하며(API 31+, 설치 허용), 아니면 notes(= `docs/UPDATE_NOTE.txt` 첫 줄)를 알림 문구로 보여 준다. 이름은 `docs/VERSION`(사용자에게 보이는 변경마다 0.1씩), 빌드 번호는 업데이트 순서에만 쓴다.

수동 배포(release-apk 수동 실행)는 update-smoke 실행이 없으면 경고만 남기고 진행한다.

에뮬레이터(update-smoke, device-test)에서 도는 앱은 v3.8 r18-lock부터 우편함에 쓰지 않는다(`pipeline/EmulatorInbox.kt`: generic·sdk_gphone 지문, goldfish·ranchu·vbox86 하드웨어 등이면 put·replace·delete를 버리고 읽기만 한다). 11/13 01:57·07:01·09:26에 에뮬레이터의 하트비트(빌드 1054~1056)가 `status/phone.json`에 섞였던 것을 막는다. 다만 덮어 설치 시험에서 먼저 까는 **직전 배포본(옛 코드)**은 v3.8 빌드 B가 배포될 때까지 계속 쓸 수 있다. 일부러 우편함에 쓰는 시험(inbox-e2e)은 앱이 아니라 CI 스크립트가 쓰므로 그대로다.

update-smoke는 v3.8부터 새 APK를 release로 만들고(지금 배포본은 debug), 덮어 설치 전 앱 폴더에 표시 파일을 써 두었다가 설치 뒤 root로 읽어 데이터가 남았는지 본다(root가 없으면 첫 설치 시각이 그대로인지로). 앱이 시작할 때 남기는 서명 자가 확인 로그(IEUM_CERT)가 `UNRELATED`면 실패한다. 수동 실행에서 `rotate_test=true`면 이 실행 안에서만 쓰는 임시 새 키로 첫 회전을 그대로 연습한다: 배포 키로 계보를 만들고 옛 키를 지운 뒤, **새 키 + 계보만으로** 두 빌드를 서명해 지금 배포본 위에 첫 빌드, 그 위에 둘째 빌드를 덮어 설치한다(둘째는 root가 있으면 앱이 직접 설치해 설치 전 서명 비교까지 지난다). 회전 APK에서 옛 인증서의 판정이 `ANCESTOR`가 아니면 실패한다. 수동 실행은 `IEUM_SIGNING_SEED_V2`가 있으면 그 새 키의 카카오 키 해시도 요약에 적는다.

### 서명 키 교체와 토큰 새 발급 (v3.8 r18-lock, 사용자가 할 일 — 이 순서대로만)

왜: 지금 서명 키는 우편함 토큰에서 나오고 토큰은 APK 안에 있다. 키를 토큰과 무관한 새 키로 옮기면, APK가 새어도 가짜 업데이트를 서명할 수 없다. 옛 키가 새 키를 보증하는 "계보"를 첫 회전 배포가 한 번 만들어 우편함에 두고, 이후 배포는 새 키와 그 계보만 쓴다. 그래서 그 뒤에는 토큰을 새로 발급해도 된다. 회전 APK는 Android 9 이상에서만 설치된다(Android 8.x 폰은 없음).

1. **비밀 값 만들기.** 앱 저장소 > Settings > Secrets and variables > Actions > Secrets(https://github.com/bllue583-commits/ieum-app/settings/secrets/actions) > New repository secret. 이름 `IEUM_SIGNING_SEED_V2`, 값은 비밀번호 관리자 등으로 만든 **무작위 40자 정도**(32자 미만이면 배포가 거부한다). 값의 사본을 비밀번호 관리자에 따로 보관한다: 회전 뒤 이 값을 잃으면 폰이 다시는 업데이트를 받지 못한다(폰에서 직접 지우고 새로 설치해야 하고, 그러면 폰의 기록이 사라진다).
2. **새 카카오 키 해시 등록.** Actions > update-smoke(https://github.com/bllue583-commits/ieum-app/actions/workflows/update-smoke.yml) > Run workflow(브랜치 `feature/lean-calls`, rotate_test는 꺼도 됨). 실행 요약의 "Kakao key hash of the rotated key" 값을 카카오 개발자 콘솔(https://developers.kakao.com/console/app) > 이음 앱 > [앱] > [플랫폼] > Android > 키 해시에 **추가**한다(옛 해시는 지우지 않는다). 안 하면 회전 배포 뒤 카톡 아침 보고가 멈출 수 있다(카카오 SDK가 어느 인증서로 해시를 만드는지는 확인 못 함 — 둘 다 등록하면 어느 쪽이든 된다).
3. **변수 켜기.** 같은 화면의 Variables 탭(https://github.com/bllue583-commits/ieum-app/settings/variables/actions) > New repository variable. 이름 `IEUM_ROTATE`, 값 `1`. 지켜볼 수 있을 때 켠다: 다음 배포부터 회전 서명이다.
4. **첫 회전 배포 확인.** 다음 release-apk 실행이 성공하고 로그에 "no stored lineage: the first rotated release makes it now", "key lineage stored in the mailbox"가 있는지, 우편함 `app/version.json`에 `"seedIndependent": true`와 `lineageSha256`이, 우편함에 `app/signing-lineage.bin`이 생겼는지 본다.
5. **폰 설치 확인.** 하트비트 `versionCode`가 그 배포의 번호가 되고 `security.certSelf`가 `ANCESTOR,SAME`이면 폰이 새 키로 넘어갔다. (`update.error`가 `CERT`이거나 버전이 오르지 않으면 여기서 멈추고 알린다.)
6. **그 뒤에만 토큰 새 발급.** GitHub > Settings > Developer settings > Personal access tokens > Fine-grained tokens(https://github.com/settings/personal-access-tokens/new): 저장소는 `ieum-inbox` 하나, 권한은 지금 토큰과 같게(Contents 읽기·쓰기, Issues 쓰기가 필요하면 그것도), **만료일을 정해서**. 새 토큰을 앱 저장소 비밀 `IEUM_INBOX_TOKEN`에 덮어쓴다. 옛 토큰은 아직 지우지 않는다.
7. **새 토큰 배포 확인.** 다음 배포(앱 코드 변경이 없으면 release-apk 수동 실행)가 성공하고, 폰 하트비트 `versionCode`가 그 배포 번호가 되는지 본다(그 APK 안에 새 토큰이 들어 있다).
8. **옛 토큰 폐기.** 7이 확인된 뒤에만 Fine-grained tokens 목록(https://github.com/settings/personal-access-tokens)에서 옛 토큰을 Revoke한다. 예약 작업(매시간·새벽)이 옛 토큰을 쓰고 있다면 그쪽도 새 토큰으로 바꾼다.

되돌리는 법:
- 3을 켰지만 폰이 아직 회전 배포를 설치하기 전: `IEUM_ROTATE`를 `0`으로 바꾸거나 지운다. 다음 배포는 예전과 같은 키·같은 지문으로 서명된다. `app/signing-lineage.bin`은 남겨 둬도 된다(같은 `IEUM_SIGNING_SEED_V2`로 다시 켜면 그대로 쓰인다).
- **회전 예행 기록.** 2026-12-06 update-smoke 수동 실행 `rotate_test=true`(feature/lean-calls 041e76e, run 47623161679) 성공: 배포 키(e4ee1db4…)로 계보를 만들고 옛 키를 지운 뒤 임시 새 키(593d858c…)와 계보만으로 서명한 두 빌드가 지금 배포본(v5.0 빌드 1074) 위에 차례로 덮어 설치됐고, 새 APK 자가 판정 `ANCESTOR,SAME`. `IEUM_SIGNING_SEED_V2`가 아직 없어 카카오 키 해시 단계는 건너뜀(1단계 뒤 다시 돌려 2단계 값을 얻는다). 실제 회전은 이 예행과 같은 경로다(로드맵 N6).
- 폰이 회전 배포를 설치한 뒤: **`IEUM_ROTATE`를 끄지 않는다.** 계보는 옛 키로의 되돌림을 허락하지 않으므로 옛 키 배포는 폰에 설치되지 않는다. 고칠 것은 `IEUM_ROTATE=1`인 새 배포로 고친다.
- `IEUM_SIGNING_SEED_V2`를 바꾸지 않는다. 바꾸면 계보의 끝과 맞지 않아 release-apk가 배포를 멈춘다(폰에는 아무 일도 없음). 원래 값으로 되돌리면 다시 된다.

계보 파일(`app/signing-lineage.bin`)을 잃었을 때:
- 6(토큰 새 발급) 전: 아무것도 잃지 않았다. 다음 배포가 같은 두 키로 계보를 다시 만들어 저장한다(인증서가 같아 사슬 검사를 지난다).
- 6 뒤: 옛 키가 없어 계보를 다시 만들 수 없다. 다음 배포는 새 토큰에서 다른 "옛 키"를 만들어 사슬 검사에서 멈춘다(폰은 안전). 우편함 릴리스(최근 3개) 중 회전 릴리스의 자산 `signing-lineage.bin`을 내려받아 `app/signing-lineage.bin`으로 다시 올린다. 릴리스 자산도 모두 없으면 복구할 수 없으므로 이 파일은 지우지 않는다.

### version.json 서명 (v5.5 K1, 사용자가 할 일 — 이 순서대로만)

왜: 지금은 우편함 토큰(APK 안에 평문)만 있으면 가짜 업데이트를 올릴 수 있다. v5.5부터 `app/version.json`을 토큰과 무관한 키로 서명해 `app/version.signed.json`(봉투)으로 같이 올리고, 폰은 그 서명을 세다가(관찰) 나중에 스위치가 켜지면 서명된 것만 설치한다. 서명은 release-apk의 `sign` 작업 하나만 하고, 그 작업만 비밀 값을 받는다. 비밀 값은 저장소 비밀이 아니라 **환경 비밀**이라 `feature/lean-calls`에서 도는 작업만 읽는다. `IEUM_SIGNING_SEED_V2`(APK 키 회전용)와는 다른 값이다. 섞지 않는다.

모든 걸음은 PC 한 대의 브라우저(github.com 로그인)에서 한다. 1과 2는 이어서, 3은 Claude가 API로 먼저 해 보고 막히면 사용자가 한다, 4는 Claude가 한다.

1. **무작위 값 만들기.** https://bllue583-commits.github.io/ieum-app/seed/ 을 열어 **[값 만들기]** > **[복사]**. 값은 화면에 보이지 않고, 저장되거나 어디로도 보내지지 않는다(페이지가 바깥으로 요청을 못 하게 막혀 있다). 바로 2-3에 붙여 넣고 이 창을 닫는다. 사본은 두지 않아도 된다: 이 값은 APK 서명 키와 따로라, 잃으면 새 값을 넣고 아내 폰에 한 번 손으로 설치하면 된다(아래 "강제가 켜진 뒤 업데이트가 막혔을 때"). 대화창·메모·파일에 붙여 넣지 않는다.
2. **환경과 환경 비밀.** https://github.com/bllue583-commits/ieum-app/settings/environments 에 `release-sign`이 이미 있으면 그것을 누른다(update-key 워크플로가 처음 돌 때 GitHub가 제한 없이 저절로 만든다). 없으면 **New environment** > 이름 `release-sign` > **Configure environment**.
   1. **Deployment branches and tags** > "No restriction"을 **Selected branches and tags**로 바꾸고 > **Add deployment branch or tag rule** > Ref type `Branch`, 이름 `feature/lean-calls` > **Add rule**.
   2. "Required reviewers"와 "Wait timer"는 켜지 않는다(켜면 배포가 사람을 기다리며 멈춘다).
   3. 같은 화면 아래 **Environment secrets** > **Add environment secret** > Name `IEUM_MANIFEST_SEED`, Value에 1에서 복사한 값을 붙여 넣기(Ctrl+V) > **Add secret**. 붙여 넣은 뒤 아무 글자나 한 번 복사해 클립보드를 덮어 둔다.
   - 1의 "제한" 설정(Selected branches)이 비밀보다 먼저다. 저절로 만들어진 환경은 제한이 없으니 꼭 바꾼다.
3. **feature/lean-calls 보호 규칙 (Claude가 API로 먼저 만들어 본다. 막히면 아래대로).** https://github.com/bllue583-commits/ieum-app/settings/rules > **New ruleset** > **New branch ruleset**.
   1. Ruleset Name `lean-calls`, Enforcement status **Active**. **Bypass list는 비워 둔다**(관리자도 직접 push 못 하게).
   2. Target branches > **Add target** > **Include by pattern** > `feature/lean-calls`.
   3. Branch rules에서 켜는 것: **Restrict deletions**, **Require a pull request before merging**(그 아래 Required approvals는 **0**), **Block force pushes**.
   4. 끄는 것(기본값 그대로 꺼 둠): Require status checks to pass, Require branches to be up to date, Require linear history, Require signed commits, Require deployments to succeed. 하나라도 켜면 Claude 스레드의 API 병합이 막히거나 늦어진다.
   5. **Create**.
   - 효과: 그 뒤로는 사람도 Claude도 `feature/lean-calls`에 직접 push 못 하고 PR 병합으로만 바뀐다. 병합은 지금처럼 PR로 한다(승인 0명이라 같은 계정이 병합 가능). `cleanup-branches`는 lean-calls를 건드리지 않는다.
4. **공개 키 넣기 (Claude가 함).** 2가 끝나면 Claude가 `update-key` 워크플로를 `feature/lean-calls`에서 돌린다(API 실행; 이 파일은 `main`에 없어 화면의 Run workflow 단추는 안 보일 수 있다. 파일이 lean-calls에 처음 합쳐질 때도 저절로 한 번 돈다). 요약에 나온 공개 키를 `ops/update-key.pub`에 PR로 넣는다. 공개 키는 비밀이 아니다. 이 파일이 비어 있는 빌드의 폰은 서명을 보지 않는다(잠듦).

확인: 다음 배포의 release-apk에 `build` → `sign` → `publish` 세 작업이 보이고, 우편함에 `app/version.signed.json`이 생긴다. `sign`이 "IEUM_MANIFEST_SEED … is not set"으로 실패하면 2-3이 빠진 것이다(그때는 아무것도 폰에 가지 않는다: 초안 릴리스만 남고 다음 실행이 지운다).

연습 실행(올리지 않음): 화면의 Run workflow 단추는 `main`에 이 워크플로 파일이 없어 안 보인다. API로 돌린다: `gh api -X POST repos/bllue583-commits/ieum-app/actions/workflows/release-apk.yml/dispatches -f ref=<가지> -F 'inputs[dry_run]=true'`(lean-calls가 아닌 가지는 저절로 연습). 빌드하고 버리는 키로 서명해 검사까지 하고 끝난다. 환경 비밀은 쓰지 않는다.

**실패했을 때.**
- `sign`이 실패했고 비밀(2-3)을 고쳤다면: 그 실행의 **Re-run failed jobs**. build의 산출물(version.json, 초안 릴리스)은 3일 남는다. 3일이 지났으면 새 push.
- 이미 공개된 실행(publish까지 끝남)의 **Re-run all jobs**는 일부러 실패한다(같은 태그가 공개돼 있으면 build가 멈춘다). 새 빌드는 새 push로만.
- `publish`가 중간에 실패하면 **Re-run failed jobs**가 안전하다: 초안 공개·계보·지시문·봉투·version.json 올리기가 모두 같은 값을 다시 써도 되는 걸음이다.
- update-smoke가 돌지 않았을 때의 옛 대처(수동 실행에서 4번째 대기 뒤 경고만 남기고 진행)는 그대로다.
- `release-sign-gate`(환경 제한 확인 워크플로)는 lean-calls가 아닌 가지에서 늘 빨갛다. 0단계에서 "Branch … is not allowed to deploy to release-sign" 문구로 거절되면 정상이다(제한이 걸려 있다는 증거). 단계가 하나라도 돌았다면 제한이 빠진 것이다.

**병합 전 확인(v5.5 PR).** 저장소 비밀에 `IEUM_MANIFEST_SEED`와 같은 이름이 없다(있으면 환경 비밀 대신 그 값이 쓰일 수 있다). 저장소 변수 `IEUM_UPDATE_KEY_CHANGE`가 비어 있다. lean-calls 보호 규칙이 Active다. 12/10 뒤 환경 비밀을 바꾸지 않았다(바꿨으면 공개 키 `35f1f1ab`와 어긋난다). 병합 전(12/17까지) 다른 가지에서 연습 실행을 돌리지 않는다.

**판정 예측.** `update.sig.okCodes`는 이 빌드 뒤에 나온 서명된 배포를 하나씩, 오르는 쪽으로만 센다(자기 번호와 옛 봉투는 안 센다). v5.5 설치 직후 0, v5.6 배포 뒤 1, v5.7 배포 뒤 2. `stale`은 봉투와 version.json이 다를 때, 그 봉투가 version.json보다 옛 번호면 `wouldBlock`도 오른다(강제였다면 업데이트를 놓쳤을 것).

강제 스위치: 우편함 `app/config.json`에 `"update": {"enforce": true}`. 폰이 이 빌드의 키로 맞는 서명을 한 번 이상 본 뒤에만 켜지고, 한 번 켜지면 설정에서 빼도 꺼지지 않는다(끄는 것은 키가 빈 새 빌드뿐). 하트비트 `update.sig{ok, okCodes, bad, missing, stale, wouldBlock, enforce}`. 켜는 조건은 설계 v5.5 4절(J10).

**키 교체(강제 중인 폰이 없을 때만).** 강제 중인 폰은 새 키의 봉투를 거절한다(`SIG_KEY`). 순서: 새 환경 비밀(2-3) → `update-key`를 API로 돌려 새 공개 키 받기 → `ops/update-key.pub`를 바꾸는 PR과 저장소 변수 `IEUM_UPDATE_KEY_CHANGE=1`을 **같은 날** → 병합(배포) → 배포가 끝나면 변수를 지운다. `update.sig`의 셈은 새 키 지문으로 처음부터 다시 시작한다(옛 셈은 버림).

**강제가 켜진 뒤 업데이트가 막혔을 때(손 설치 복구).** 하트비트 `update.error`가 `SIG_*`로 이어지고 버전이 안 오를 때. 원인별로:
- **폰의 검증 코드 버그**(맞는 봉투를 거절): 고친 빌드를 배포해도 강제 중인 폰은 옛 코드로 거절하므로, 고친 빌드를 아래대로 손으로 설치한다.
- **비밀 분실·교체**(공개 키가 바뀜): 위 "키 교체"로 새 키를 실은 빌드를 배포하고(`IEUM_UPDATE_KEY_CHANGE=1`), 그 빌드를 아래대로 손으로 설치한다.
아내 폰을 직접 만져야 한다.
1. PC에서 https://github.com/bllue583-commits/ieum-inbox/releases 의 맨 위 릴리스 > `ieum.apk` 내려받기 > 카카오톡 "나와의 채팅" 대신 USB나 구글 드라이브로 아내 폰에 옮긴다.
2. 아내 폰: 설정 > 보안 및 개인정보 보호 > **자동 차단**(보안 위험 자동 차단)을 잠깐 끈다. 파일 앱에서 `ieum.apk`를 눌러 "업데이트" > 설치.
3. 설치되면 자동 차단을 다시 켠다. 같은 서명 키(지금은 토큰에서 나온 APK 키)라 기록은 그대로 남는다. **APK 키 회전 뒤에는** 회전 값(`IEUM_SIGNING_SEED_V2`)이 있어야 같은 키로 빌드된다.

운영 규칙(K5):
- 이 GitHub 계정에 다른 GitHub Pages 사이트를 만들지 않는다(보고 페이지와 같은 주소 공간).
- 공개 저장소 `docs/` 아래에 스크립트(js)를 더하거나 바꿀 때는 독립 검토를 한 번 거친다.
- `ops/inbox-config.json`과 `ops/`의 어떤 파일에도 비밀을 넣지 않는다(공개 저장소).
- `IEUM_MANIFEST_SEED`를 바꾸면 공개 키도 바뀌어 강제 중인 폰은 업데이트를 못 받는다(release-apk가 막아 준다: 키가 바뀐 배포는 `IEUM_UPDATE_KEY_CHANGE=1` 없이 나가지 않는다). 바꿔야 하면 Claude에 먼저 말한다.

### 차례 배포 (v5.1~v6.0, 12/11부터)

- **병합 = 배포.** `feature/lean-calls`에 PR을 병합하는 순간 위 4의 조건(앱 코드·버전 파일 등)에 걸리면 release-apk가 돌아 폰까지 간다. 따로 "배포 버튼"은 없다. 그래서 병합은 그 버전의 배포 날, 지켜볼 수 있는 낮에 하고, 병합 뒤 release 실행 성공과 폰 하트비트 `versionCode`가 그 빌드 번호로 오르는지까지 확인한다. 배포 뒤 평일 하루 실측(판정)을 거쳐야 다음 버전을 병합한다.
- **쌓은 PR.** 버전마다 PR 하나를 앞 버전 PR의 가지 위에 쌓는다: v5.3(PR #11, `claude/project-thread-bdmjon` → `feature/lean-calls`, 12/11 병합) ← v5.4(PR #18, `claude/v54-counts-bdmjon`) ← v5.5(PR #19, `claude/v55-signed-bdmjon`). 앞 PR이 병합되면 다음 PR의 base를 `feature/lean-calls`로 바꾸고, 앞 가지에 고친 것이 생기면 바로 위 가지가 그것을 병합해 따라간다(#18 고침 → #19가 #18을 병합). 위 PR의 ci가 초록이어도 아래 PR이 먼저 병합되기 전에는 병합하지 않는다. 병합은 배포 스레드만 한다.
- **달력.** 버전별 배포일·판정일과 그 근거는 프로젝트 설계 폴더의 길잡이(`design/ieum-design-v5.x-roadmap.md`) 4-3절이 원본이다. 이 문서에는 날짜를 옮겨 적지 않는다(달력은 판정 결과에 따라 다시 펴진다). 각 PR 설명 끝에도 배포 예정일과 "병합이 곧 배포"를 적어 둔다.

## 6. 문제가 생겼을 때 볼 곳

| 증상 | 먼저 볼 곳 | 흔한 원인 |
|---|---|---|
| 통화가 정리되지 않음 | `status/last-run-hourly.json`(`endedMs`, `repoOk`, `pushed`, `leftover`), 예약 작업 실행 기록("확인 필요" 답), inbox 파일 개수와 가장 오래된 시각 | 구독 한도, 예약 작업 소스에서 ieum-inbox 빠짐, 저장소 접근 실패, 지시문 교체 누락 |
| 결과는 있는데 폰에 안 보임 | `status/phone.json`의 `atMs`, `lastResultMs`, `lastInboxError`; `results/`와 `bad/` | 폰 절전이나 네트워크, 토큰 만료, 결과 형식 오류 |
| 자막이 밀림 | `status/phone.json`의 `queuedCount`, `oldestQueuedMs`, `modelState` | 충전 안 함, 모델 문제, 처음 정리 중 |
| 폰 배터리가 빨리 닳음(이음이 배터리 사용량 상위) | `transcription.runs`(그날 실행 수·분; 60% 넘으면 자막이 하루 종일 돈 것), `transcription.decode`(조각당 ms, 누적), v3.6부터 `power` | 대기열이 한꺼번에 늘어남(재큐·처음 정리), 조각당 시간이 540초에 가까워 둘째 조각이 버려짐, 발열 스로틀링. v3.6 전력 정책 전에는 앱이 배터리 상태를 거의 보지 않음(DESIGN_V6 1절) |
| 업데이트가 안 됨 | GitHub Actions의 release-apk와 update-smoke 실행, `app/version.json`, 하트비트의 `lastUpdateError` | ci 또는 smoke 실패, 서명 지문 불일치, 설치 권한 |
| 장부 이름이나 업체가 이상함 | `ledger/ledger.json`의 rev와 updatedMs(내용은 옮기지 않고 앱에서 확인), `ledger/edits/` | 수정 반영 대기, 새벽 정리 전 |
| CI 실패 | 실행의 "Summarize results" 요약과 `android-test-results` 산출물 | 단위 테스트, lint, 내보내기 검사 |
| 모든 워크플로가 몇 초 만에 실패(단계 없음) | 실행 주석: "recent account payments have failed or your spending limit needs to be increased" | GitHub Actions 사용량·결제 한도. 사용자가 GitHub 설정 Billing에서 해결해야 하며 그동안 ci와 배포가 멈춘다(워치독은 v3.4부터 루틴 안에서 돌아 영향 없음). 에뮬레이터 시험(약 90분)이 사용량 대부분을 쓴다 |

### 봉인 저장소 정리와 정리 전 사본 (v3.8)

폰은 하루 한 번(`VaultPruneWork`)과 업데이트 5분 뒤 한 번(건너뛰면 1시간 뒤 다시, 하루 최대 6번) 녹음 수집 원장의 끝난 줄을 지운다(설계 DESIGN_V7 4.1 S3): 같은 내용을 다시 확인한 요청 행과 끝난 금고 접수 행 중, 영수증이 3일 넘고 진행 중·대기·복구 중인 수집이 가리키지 않는 것만. 불변 영수증은 지우지 않는다. 새 내용 요청은 v5.1부터 14일(v5.6 `db.requestKeepDays: 3`이면 3일) 뒤, 수집 줄(`discovery_queue_rows`)과 문서 행은 v5.6 `db.retireDays`를 켰을 때만 지운다(아래 "옛 기록 퇴역"). 결과는 하트비트 `dbPrune`. 통화 중이면 건너뛰고(`skipped`) 1시간 뒤 다시 한다. 이 빌드의 첫 정리가 끝날 때까지 매시간 등록도 한 번 더 넣는다. 첫 정리는 직전 3일치를 남기므로 `dbPercent`가 30 근처로 내려가는 것은 업데이트 3~4일 뒤에 판정한다.

**정리 전 사본.** 처음으로 무언가를 지우기 직전에 봉인 파일을 그대로 한 번 복사한다: `noBackup/protected-databases-prune-copy-v1/callbrief-local-v2.db.sealed`(원본은 `noBackup/protected-databases-v1/callbrief-local-v2.db.sealed`). 사본은 암호문 그대로지만 그 사이 지운 내용(개인 통화 처리로 지운 것 포함)이 남아 있으므로 **7일 뒤 반드시 지운다** — 매일 작업 맨 앞에서 DB 상태와 무관하게 파일 수정 시각으로도 지운다(`dbPrune.copy`가 `deleted`면 지워진 것). 사본은 다시 만들지 않는다. 사본을 3일 이어서 만들지 못하면(폰 저장공간 부족 등) 사본 없이 정리한다(`copy`=`none`).

**되돌리는 법(정리 때문에 녹음이나 기록이 사라졌다고 판단될 때만, 7일 안).** 사본은 **원래 경로로 되돌려야만 열린다** — Keystore 키 이름과 암호 검증값(AAD)이 원래 파일의 정규 경로에서 나오기 때문이다. 다른 폴더·다른 폰·앱을 지웠다 다시 깐 폰에서는 열리지 않는다(앱을 지우면 키도 사라진다).
1. 이음을 강제 중지한다(설정 → 애플리케이션 → 이음 → 강제 중지). 앱이 도는 동안 파일을 바꾸면 저장소가 "외부 변경"으로 잠긴다.
2. 앱 개인 폴더에서 사본을 원본 자리에 덮어쓴다: `noBackup/protected-databases-prune-copy-v1/callbrief-local-v2.db.sealed` → `noBackup/protected-databases-v1/callbrief-local-v2.db.sealed`. 같은 폴더의 `.lock`은 두고, `.bak`·`.new`가 있으면 지우지 말고 그대로 둔다(열 때 복구 로직이 판정한다). 이름·폴더를 바꾸지 않는다.
3. 앱을 연다. 하트비트 `dbRecovery`·`storeOpenError`가 비어 있고 `dbPercent`가 정리 전 값으로 돌아왔는지 본다.
주의: 정리 뒤부터 되돌릴 때까지 새로 저장된 통화·자막·결과는 사라진다. 다음 날 정리가 같은 줄을 다시 지우므로, 정리 자체가 원인이면 되돌리기 전에 정리를 끈 새 버전을 먼저 배포한다. 출시(release) 빌드는 `adb run-as`가 안 되므로 앱 개인 폴더에 손을 대려면 루팅이나 이 복사만 하는 별도 빌드가 필요하다(지금 앱에는 되돌리기 버튼이 없다).


### 옛 기록 퇴역과 버전 요청 보관 (v5.6, 설계 v5.7 9절)

원격 설정 `db.retireDays`(0 끔, 30·45·60·90)와 `db.requestKeepDays`(14 그대로, 3). 키가 없으면 그대로(0, 14)다.
- **키를 넣는 때.** v5.6이 설치되고 하트비트 `dbRetire`의 첫 값(설치 5분 뒤 정리에서 나온다)을 확인한 뒤에만 `ops/inbox-config.json`에 넣는다. 미리 넣으면 설치 5분 뒤 첫 정리에서 바로 지운다.
- **지금 값(12/29).** `retireDays: 30`, `requestKeepDays: 3`. 첫 삭제 12/30 02시. 두 키는 같은 push로만 바꾼다: 사본 파일은 하나라서 한쪽을 먼저 켜고 7일 안에 다른 쪽을 켜면 둘째 사본이 첫 삭제 전 사본을 덮는다.
- **되돌릴 수 없다고 본다.** 끄면 삭제만 멈춘다. 지운 줄과 올라간 컷오프(`storedCutoffMs`)는 그대로이고, 사본은 복원 전용 빌드 없이는 쓸 수 없다. 첫 실행과 그 뒤 7일의 정상 값·끄는 기준은 설계 `ieum-design-dbcap.md` 2절(프로젝트 파일 `design/`).
- **첫 삭제.** 켠 뒤 다음 정기 정리(하루 한 번) 때 일어난다. 판정은 `dbPrune.atMs`와 `dbPrune.deleted.queueRows`·`documents`로 한다. 첫 삭제 전에 봉인 파일 사본을 만든다(퇴역과 3일 보관이 각각 한 번, 같은 실행이면 한 번). 사본을 못 만들면 삭제하지 않고 기다린다(`dbRetire.copyWaitMs`).
- **끄기.** `retireDays: 0`, `requestKeepDays: 14`를 **명시적으로** 넣는다. 키를 빼는 것은 끄기가 아니다: 폰은 저장된 마지막 값을 계속 쓴다(설정 검사기 `--previous`가 키가 빠지는 push를 거부한다). 0은 삭제만 멈춘다. 한 번 올라간 컷오프(`dbRetire.storedCutoffMs`)는 내려가지 않으므로, 그 앞 날짜의 녹음 파일은 계속 읽지 않는다.
- **폰 시계.** v5.7부터 새 컷오프는 "가장 최근 녹음 시각(파일 이름의 시각, 없으면 수정 시각)의 날 − 일수"를 넘지 않는다. 폰 시계만 앞서 있던 날의 정리는 컷오프를 앞질러 올리지 않고, 녹음 시각을 하나도 모르면 올리지 않는다. v7.1.1부터는 다섯 번째로 새 녹음의 시각에서 세므로, 시계가 앞선 동안 녹음된 파일이 넷까지는 컷오프를 올리지 못한다(다섯 개가 안 되는 폰은 가장 새 녹음). 이미 올라간 컷오프는 새 빌드로만 내릴 수 있다. 워치독이 `storedCutoffMs`가 오늘에서 29일 전보다 늦으면 이슈를 연다.
- **사본에서 되살리기.** 먼저 `retireDays: 0`, `requestKeepDays: 14`를 넣고 폰이 받은 것을 `dbRetire.retireDays`·`keepDays`로 확인한 뒤, 위 "되돌리는 법"(강제 중지 → 사본을 원본 자리에 덮어쓰기 → 앱 열기)을 따른다. 사본은 7일 뒤 지워진다. 지금 빌드에는 되살리는 버튼이나 기능이 없다: 출시 빌드는 앱 개인 폴더에 손댈 수 없으므로 루팅이나 이 복사만 하는 별도 빌드가 필요하다. 되살려도 사본 뒤의 컷오프는 사본 시점 값으로 돌아간다.

정기 점검: 달에 한 번 예약 작업 실행 기록 1건을 열어 통화 원문이 남지 않았는지 확인한다.

관련 파일: `docs/routines/`(지시문, 자가 보고 요약 `self-report.md`), `tools/inbox/`(워치독), `tools/needs_update_smoke.sh`, `tools/update_smoke.sh`, `.github/workflows/`, `docs/DEVELOPMENT.md`(개발 환경).

## 7. v3.9 운영 자립 (r20-5, DESIGN_V7 6)

### 7.1 폰 분실·초기화 때 복원 (코드로 확인한 사실대로, 11/13)

**먼저 알아 둘 것.** 앱은 `android:allowBackup="false"`이고 봉인 저장소(`noBackup/protected-databases-v1/`)와 봉인 설정은 그 폰의 Android Keystore 키로만 열린다. 그래서 폰 안의 이음 데이터는 **어떤 방법으로도 새 폰으로 옮길 수 없다**(Smart Switch·Google 백업에도 안 들어가고, 파일을 복사해도 열리지 않는다). 원본으로 남는 것은 우편함 저장소와 폰의 통화 녹음 파일뿐이다.

| 무엇 | 복원되나 | 어디서 |
|---|---|---|
| 업체·사람·진행 중인 일·현장 메모(장부) | **된다.** 새 폰은 `LEDGER_REV`가 0이라 첫 결과 받기에서 우편함 `ledger/ledger.json`을 그대로 적용한다(`CallRecordWork` → `applyLedger`) | 우편함 `ledger/` |
| 지난 통화 요약·체크할 일 | 녹음 파일이 새 폰의 녹음 폴더에 있으면 처음 정리가 다시 만든다(자막을 폰에서 다시 만들고 매시간 분석이 다시 요약 — 수백 건이면 여러 날과 구독 한도를 씀). **`db.retireDays: 30`이 켜져 있으면(12/29부터) 최근 30일치만 다시 만든다**: 새 폰도 첫 정기 정리에서 컷오프를 "가장 새 녹음의 날 − 30일"로 올리고, 그보다 옛 녹음은 그 전에 이미 저장된 것만 남는다. 10월 1일부터 다시 만들려면 새 폰에 앱을 깔기 **전에** `ops/inbox-config.json`에 `"retireDays": 0`을 명시해 올리고, 하트비트 `firstPass`로 처음 정리가 끝난 것을 본 뒤 30으로 되돌린다. 이 길은 10월 1일 뒤의 녹음 파일이 2,000개를 넘기 전(1월 하순)까지만 된다: 넘으면 목록이 잘려 가장 새 2,000개만 읽는다. 녹음 파일이 없으면 **잃는다**(요약 결과 파일은 폰이 받은 뒤 우편함에서 지운다) | 폰 녹음 폴더(삼성 통화 녹음은 Smart Switch나 삼성 클라우드로 옮겨야 남는다) |
| 끝낸 일, 직접 적은 일, [틀렸어요] 표시, 고친 이름·합친 사람 되돌리기, 개인으로 둔 번호 | **잃는다.** 폰 안에만 있다(직접 고친 이름은 `ledger/edits/`로 올라가 장부에 반영된 만큼만 남는다) | 없음 |
| 카카오톡 연결, 내 정보, 알림 시각, 카드 설정 | **잃는다.** 다시 설정 | 없음 |
| 음성 인식 모델(574MB) | 동의하면 다시 받는다 | 공개 다운로드 |
| 하트비트·채점 숫자의 지난 값 | 우편함 `status/`의 지난 파일과 git 기록에 남는다. 폰 안의 누계(`use`, `feedback`, 카드 통계)는 0부터 | 우편함 `status/` |

**절차(관리하는 사람이 한다, 약 30분 + 처음 정리 며칠):**
0. 30일보다 옛 통화까지 되살릴 때만: 설치 전에 `ops/inbox-config.json`의 `db.retireDays`를 `0`으로 올린다(위 표). 아니면 그대로 둔다.
1. 새 폰에 이음 APK를 설치한다: 우편함 저장소의 최신 릴리스 자산(`app/version.json`의 `apk`가 가리키는 파일, `sha256`으로 확인)을 받아 설치(출처 허용 필요). 서명이 같으면 이후 업데이트는 저절로 된다.
2. 녹음 파일을 옮겼다면 먼저 녹음 폴더에 있는지 본다(삼성 "통화 녹음" 폴더).
3. 앱의 처음 설정을 끝까지 한다(새 설치라 통화 카드 단계가 필수로 나온다). 정리 동의 → 모델 받기 → 처음 정리가 시작된다.
4. 설정 › 아침 보고에서 카카오톡을 다시 연결한다.
5. 다음 날 아침 하트비트 `status/phone.json`에서 `appVersion`, `firstPass`, `kakao.linked`를 확인하고, 앱의 업체 탭에 장부의 업체가 들어왔는지 본다(장부 적용은 하트비트 키가 따로 없다).
6. 잃어버린 폰은 우편함 토큰이 APK 안에 있으므로, 회수하지 못하면 OPERATIONS 5절 "서명 키 교체와 토큰 새 발급"의 토큰 교체를 한다(새 토큰 → 배포 → 옛 토큰 폐기).

시험기에서 이 절차를 실제로 한 번 돌려 보는 것은 아직 하지 않았다(이 묶음에는 기기가 없음). 처음 한 번은 에뮬레이터나 남는 폰으로 1~3번만 해 보면 된다.

### 7.2 [틀렸어요] 주 1회 집계와 지시문 개선 (절차만)

주의: v3.9부터 녹음이 있는 통화는 통화별 알림이 없으므로 `use.notifTap`(알림으로 앱을 엶)이 줄어든다. 이것은 알림이 아쉽지 않다는 근거가 아니다(누를 알림이 없어서 준 것). 알림을 되살릴지는 설문과 `use.opens`·`kakaoOpen`·카드 펼침으로 판단한다.

1. 월요일 아침, 지난 7일의 `status/phone.json` git 기록에서 `feedback.wrong`·`feedback.undone`의 증가분과 `use.today.taskDone`의 합을 적는다. 틀림 비율 = (wrong 증가 - undone 증가) / (그 수 + taskDone 합).
2. 새벽 정리 state의 `wrong[]`(제목·업체가 있음)와 장부·`tidy/history/`에서 그 일이 어떤 통화의 어떤 약속이었는지 본다(관리자가 우편함 안에서만, 내용을 다른 곳에 옮기지 않는다).
3. 같은 종류가 2건 이상이면(예: 상대가 할 일을 내 일로, 인사말을 약속으로) `docs/routines/hourly.md`의 해당 규칙을 고치는 안을 만든다. hourly.md를 바꾸는 것은 자막·분석 묶음과 같은 절차(버전 올림, 정답지로 다시 재기, DESIGN_V7 7절)를 따른다.
4. 결과를 HANDOFF 4절 판정표의 채점 항목 4 옆에 한 줄로 적는다.

### 7.3 GitHub Actions 분량 (11/13 기준)

| 워크플로 | 언제 도나 | 바꾼 것(v3.9) |
|---|---|---|
| `ci` | 모든 `feature/**` push | 그대로(약 5분) |
| `device-test` | **`feature/lean-calls` push**와 수동 | 전에는 모든 `feature/**` push마다 10~40분 돌았고, 에뮬레이터 시험의 기존 실패 1건으로 작업 브랜치마다 빨간불이었다. 작업 브랜치는 필요할 때 수동(`gh api repos/<owner>/<repo>/actions/workflows/device-test.yml/dispatches -f ref=<브랜치>`) |
| `inbox-e2e` | `feature/lean-calls`에서 자기 파일 push와 수동 | 매시간 cron을 지웠다. GitHub는 예약 실행을 기본 브랜치(`main`)의 파일로만 하는데 `main`에 이 파일이 없어 cron은 한 번도 돌지 않았다(마지막 실행 11/4, push). 한 번 확인 = 수동 실행 두 번(합성 통화를 넣고, 한 시간쯤 뒤 다시 돌리면 결과를 검사하고 새 것을 넣음). 분석이나 파서를 바꿨을 때만 |
| `release-apk` | `feature/lean-calls` push(v5.5부터 `main` 뺌)와 수동(`dry_run`) | v5.5: build·sign·publish 세 작업 |
| `update-smoke` | `feature/lean-calls`·`main` push | 그대로 |
| `update-key` | 수동(`feature/lean-calls`, 환경 release-sign) | v5.5 새로: 서명 공개 키 출력 |
| `real-device-test` | 수동(하루 5번 한도) | 그대로 |

저장소가 공개인 동안 Actions 분은 무료다. 비공개로 돌리면(7.4) 무료 분(계정 플랜의 월 한도)에서 빠지므로 `device-test`(분 단위가 가장 큼)는 통합 브랜치에서도 수동으로 돌리는 것을 먼저 검토한다.

### 7.4 저장소 비공개 복귀 (사용자가 한다)

앱 저장소는 11/5부터 Actions 무료 때문에 공개다(비밀은 들어 있지 않다: 토큰·키는 Actions 비밀과 우편함에만 있음, `tools/scan_export.py`와 gitleaks ci가 검사). 비공개로 돌릴 때는:
1. GitHub 앱 저장소 › Settings › General › Danger Zone › Change visibility › Private. (Claude는 공개·비공개 전환을 하지 않는다.)
2. Settings › Billing에서 Actions 사용량을 확인한다. 한도를 넘으면 모든 워크플로가 몇 초 만에 실패한다(6절 표 마지막 줄).
3. 7.3 표대로 무거운 워크플로를 수동으로만 둘지 정한다.
4. 폰은 우편함 저장소(원래 비공개)만 보므로 앱 동작에는 영향이 없다.

### 7.5 설계도의 원본

설계도의 원본은 이 저장소의 `docs/DESIGN.md`다. Claude Docs의 "이음 설계도 개정안"은 더 이상 고치지 않는 옛 사본이다.


## 봉인 형식 2 (v5.2, DESIGN_V8 13)
- 켜기: `ops/inbox-config.json`에 `"db": {"format": 2}`. 끄기: 명시적으로 `1`(다음 쓰기부터 형식 1). 통화 저장소만 해당.
  `db` 블록을 지우거나 설정 파일이 없어도 **끄기가 아니다**(저장된 형식 유지).
- 하트비트 `dbFormat{want,limitMiB,heapMb,heapMaxMb,last,opened,plainBytes,proved,mismatches,errors,forced,proofMs}`(`proved`·`mismatches`·
  `errors`·`forced`는 프로세스를 넘어 누적).
  `want:2`인데 `last:1`이면 이 빌드가 증명에 실패해 형식 1로 쓰는 중이다. `forced`는 형식 1이 상한(기본 16MiB)을 넘어 형식 2로 대신 쓴 횟수(DESIGN_V8 13-6 P6):
  0보다 크면 선을 넘은 것이고 `format: 1`은 효과가 없다. 하루 한 번 재던 `oneBytes`·`oneLeanBytes`·`oneAtMs`는
  v7.1.1에서 없앴다: 저장소 잠금을 쥔 채 저장소의 몇 배 메모리를 쓰고, 형식 2 유지가 정해져 볼 일이 없다.
- **형식 2를 한 번이라도 켠 뒤로는 v5.2 이전 코드로 되돌림 빌드를 만들지 않는다**(그 빌드는 형식 2 파일을 못 열어 DB가 막힌다).
- `protected-databases-v1/<store>.lean-proved`(빌드 표시)와 `.lean-proof`(증명 중 표시, `빌드:시도 횟수`)는 내용 없는 작은 파일이다. v5.7부터 이 표시는 빌드 번호가 아니라
  고정값 `DbFormat.PROOF_TAG`(지금 `v5.8-line`)다. 새 빌드라고 다시 증명하지 않는다. `ProtectedDatabase.java`를 바꾸면
  이 값을 새 값으로 올리고 `DbFormatTest`의 짝 목록에 한 줄 더한다(안 하면 시험이 실패한다). 같은 표시로 두 번 실패하거나 결과가 다르면,
  표시를 올린 빌드가 나올 때까지 형식 1로 쓴다.

## 통화 저장소 상한 (v5.8, 설계 v5.7 10절)
- 원격 설정 `db.limitMiB`: 16(기본), 24, 32. 쓰기 상한만 바꾸고 다음 쓰기부터 걸린다. 읽기는 값과 상관없이 32MiB까지다.
- **올리기 전에 볼 것**: 하트비트 `dbFormat.heapMb`(이 프로세스에서 저장 직후 쓰던 자바 힙의 최댓값, 아직 안 치운 것 포함)와 `heapMaxMb`(앱이 쓸 수 있는 힙),
  device-test의 `t0_store_limit`(에뮬레이터에서 22MB 저장소의 쓰기·열기 시간과 힙). 폰 숫자 없이 32로 올리지 않는다.
- **24는 실제 크기 17MiB(`dbFormat.plainBytes` 17,825,792)까지만 쓴다(7.2 전).** 그 위에서는 메모리 부족 때 형식 1로 물러나는 길이 힙을 넘길 수 있다(하루 한 번의 형식 1 세기는 v7.1.1에서 없앴다). 올린 뒤에는 `dbPercent`가 24MiB 기준이라 앱의 80% 경고와 워치독의 70·80%가 16.8·19.2MiB에서야 뜬다. 올리는 날부터 감시는 `plainBytes`로 한다(워치독, 한도가 16보다 클 때 15,000,000부터 이슈, 17,825,792부터 안전선 넘음).
- **내리기**: 명시적으로 `16`. 키를 빼면 폰은 저장된 값을 계속 쓴다(설정 검사기가 빠지는 push를 거부한다). 저장소가 이미 16MiB를 넘었으면 내려도 쓰기는 멈추지 않는다:
  저장소가 있는 단계(24 또는 32)까지는 계속 쓰고, 16MiB 아래로 줄어든 뒤부터 16이 걸린다. 설정을 못 읽는 프로세스도 같다.
- **저장소가 한 번이라도 16MiB를 넘으면 v5.8 이전 코드로 되돌림 빌드를 만들지 않는다**(그 빌드는 파일을 못 연다).
- `dbPercent`는 지금 상한으로 나눈다. 올리는 순간 숫자가 떨어지는 것은 저장소가 줄어서가 아니다. 자막 보관 일수(60%부터 3일)는 올린 뒤에도 16MiB 기준 그대로다.

## 닫기 규칙 세기 (v5.9, 설계 v5.9)
- 원격 설정 `tasks.autoClose`: `count`(기본) 또는 `off`. 세는 일은 하루 한 번 정리 작업에서 읽기만 하고, 결과는 설정에 숫자로만 남는다. 끄기는 명시적으로 `off`(블록을 빼면 저장된 값을 계속 쓴다).
- 같은 판정(`AutoClose.tracks`)을 v6.0의 감추기도 쓴다. 규칙을 고칠 때는 `r1`, `r2`, `r3`(v6.7부터 `r1b`, `guard`)만 고친다. 지금 어느 규칙에 걸리는지는 `ruleOf` 하나가 답하고, 세기(`plan`)와 감추기(`quiet`)가 함께 쓴다.
- 세는 법을 바꾸면 `AutoClose.VERSION`을 올린다. v:4(v6.5)부터는 닫힐 때 있던 말로만 held를 정하고(뒤 통화가 "30톤"을 더했다고 빠지지 않는다), 닫힌 뒤 통화가 고친 일을 사용자가 끝냈으면 되살아난 것으로 센다. 다른 버전의 숫자는 남기지도 보내지도 않는다. v:2부터 닫힘은 규칙이 성립한 다음 새벽 05:00에 일어난 것으로 본다(실제로 감추는 때). v:3부터 통화가 할 일에 적은 업체(`tasks[].company`)도 그 통화가 말한 업체로 본다(직원이나 다른 상대가 다시 말한 일을 놓치지 않게).
- v:5(v6.7)는 규칙은 그대로이고 숫자를 더했다.
  - `plan{talk1, talk2}`: v6.8의 규칙 묶음(`AutoClose.PLANNED`)을 오늘 밤 적용한다고 치고 열린 일을 **한 번씩만** 나눈 수. 감출 것은 규칙별 `r1`, `r1b`, `r2`, `r3`, `guard60`, `now`, 남길 것은 까닭별 `user`(사용자가 고친 일), `lost`(만든 통화의 분석이 폰에 없음), `noKey`, `guarded`, `wound`(제목 낱말 하나가 다시 들려서만 남음), `young`, 그 합이 `left`. `talk1`은 지금 시계, `talk2`는 낱말 하나 겹침으로는 되감기지 않는 시계다.
  - `clock{both, two}`: 느린 시계로 r2(14일)와 r3(7일)이 닫았을 일을, 지금 시계로도 그때 닫혀 있었는지(`both`) 아닌지(`two`)로 나눠 되짚은 것. 시계를 바꾸는 조건(설계 6-2)은 둘 다 `seen` 30 이상이고 `two`의 되살아남 비율이 `both`보다 10%p 넘게 높지 않은 것이다.
  - `mentionMs{n, cut, p50, max}`(`cut` 1이면 5초를 다 써서 중간에 끊긴 것이고, `n`은 끝까지 훑은 통화 수, `max`에는 끊긴 통화가 쓴 시간도 들어 있어 실제보다 작을 수 있다): 오늘 감출 것이 있다고 치고 최근 통화 10건을 적용할 때 감춘 일을 훑는 데 드는 시간. 저장소에는 아무것도 쓰지 않는다. `ms`에는 안 들어간다.
- 닫힘이 기댄 마지막 통화보다 **앞선** 통화는, 분석이 늦게 와도 되살아남으로 세지 않는다("다 됐어요"보다 먼저 한 말이라서).

## 조용해진 일 감추기 (v6.0, 설계 v6.0, 꺼진 채 나감)
- 원격 설정: `tasks.autoClose:"on"`과 `tasks.rules`(`r1`,`r1b`,`r2`,`r3`,`guard60`,`now` 중) **둘 다** 있어야 감춘다. **기한이 오늘이거나 앞인 일은 어느 규칙으로도 감추지 않는다(v6.8).** `tasks.quietDays` 14/21(v6.8부터 기본 14, r2), `tasks.pastDays` 3/7/14(기본 7, r3). 켜는 조건은 설계 v6.6~v7.0 6-3(v6.7의 `autoClose.plan`으로 사흘 밤 오류 0, 계산 5초 안, 통화 적용에 더 드는 시간 1초 안). `r1b`, `guard60`, `now`는 v6.8부터의 이름이고, **옛 빌드는 모르는 이름이 하나라도 있으면 목록 전체를 무시하므로 v6.8 설치를 확인한 뒤에 넣는다.** **v6.1 빌드(설계 v6.0 10절의 고침)가 폰에 깔리기 전에는 켜지 않는다.** 상대도 업체도 모르는 일은 감추지 않는다(다시 들릴 길이 없다).
- 상태와 DB는 바꾸지 않는다. 밤에 새벽 정리 자료를 올리기 전 하루 한 번 감출 id를 계산해 설정(`autoCloseHidden`)에 두고, 모든 목록이 읽을 때 뺀다. 통화가 그 일을 말하면 결과를 적용한 직후 바로 다시 보인다. 새벽 정리 state에는 `quiet[]`로 따로 간다(tidy.md 버전 14).
- **끄기**: `"count"`나 `"off"`로 바꾸면 다음 하트비트에 모두 보인다. 규칙 하나만 빼면 그 규칙에 걸린 것만 보인다. 옛 빌드로 되돌려도 모두 보인다.
- 규칙(v6.8): `r1` 통화가 다 됐다고 했고 그 뒤 말이 없음. `r1b` "끝났는지 확인"이고 마지막 언급에서 3일(기한이 오늘 이후면 뺌). `r2` 기한 없이 14일. `r3` 기한과 마지막 언급 중 늦은 때에서 7일. `guard60` 돈·수량·안전·검사·계약 말이 든 일은 위 규칙에서 빠지고, 60일이면 감춘다. `now` 바로 도는 일로 표시됐고 만든 뒤 말이 없음(v7.1.1: 폰이 그 일을 안 날이 지난 뒤부터).
- 겹친 `create`로 돌아온 일은 그 통화가 마지막 언급보다 새로우면 "끝났는지 확인"을 풀고 다시 연다(v6.8).
- `guard60`이 켜져 있으면 기한이 8일 넘게 지난 일은 폰의 대신 보고에서 `important`를 받지 않고, 새벽 정리 state에 `demotePast:true`가 들어간다(v6.8).
- 하트비트 `autoClose`에 mode, hidden{규칙별}(지금), back{upd,near,talk2,talk1}(다시 보이게 된 누계, talk1은 talk2 포함), at(마지막 계산), hideErr(`FAILED`: 5초를 넘었거나 실패, 전날 집합 그대로. v7.1.1부터 그날 정리 자료를 올릴 때마다 다시 해 보고, 하루 네 번까지). v6.8: hide{규칙: hid 감춘 수, seen 감춘 뒤 같은 상대·업체의 통화가 있던 수, upd·near·talk2·talk1, stage(0 그대로, 1 날수를 늘림, 2 멈춤), sinceMs}, dupAfterHide(감춘 일과 같은 업체, 업체를 모르면 같은 상대에서 14일 안에 새로 생긴 일). 껐다 켠 규칙은 0부터 다시 센다.
- 멈춤(v6.8, 폰이 밤마다 스스로 본다): 처음 감춘 때부터 14일은 세기만 한다. 그 뒤 규칙별로 hid가 50을 넘고 (upd+near) ÷ seen이 15%를 넘으면 r2는 21일, r3는 14일로 늘리고 0부터 다시 센다(v7.1.1: 처음 14일도 새로 센다. 계산이 실패한 밤에는 늘리지 않고, 멈춤은 그대로 한다). 또 넘으면(또는 늘릴 날수가 없는 규칙이면) 그 규칙을 멈춘다(`stage` 2). 다시 켜려면 `tasks.rules`에서 한 번 뺐다가 넣는다. **`tasks.autoClose`를 `count`나 `off`로 바꿨다가 `on`으로 되돌려도 폰이 건 멈춤과 늘린 날수가 모두 풀리고 0부터 센다.** 끄기 전에 `hide`의 `stage`를 적어 두고, 2였던 규칙은 빼고 켠다. 규칙이 바뀐 일(예: `now`에서 `r2`로)은 새 규칙의 hid에 한 번 더 센다. 고장 경보이지 안전의 증거가 아니다. **감춘 수를 성과로 쓰지 않는다.**

## 끝난 것으로 보이는 일 접기 (v7.0.3, 설계 v7.0.3)
- 상태가 `needs_confirmation`이고 기한이 오늘이거나 앞인 날짜가 아닌 일은 모든 목록과 개수, 홈, 업체·사람 화면, 통화 카드, 아침 알림, 폰의 대신 보고, 분석 요청에서 빠지고 체크할 일 맨 아래 "끝난 것으로 보이는 일 n개 보기"에만 있다. 끝났는지 묻지 않는다. 저장된 상태는 그대로다(`CallRecordStore.folded`, 읽을 때의 조건). 새벽 정리 state에는 지금처럼 실린다.
- 돌아오는 길: 마지막 언급보다 새로운 통화가 같은 업체의 같은(또는 가까운) 제목을 `create`로 내거나 `update`를 내면 `open`이 되고, 마지막으로 말한 때 순서로 앞에 온다. 낱말만 다시 나온 통화로는 돌아오지 않는다. 산 일은 표시된 일에 합쳐지지 않는다.
- 원격 스위치는 없다. 되돌리려면 이 변경을 되돌린 빌드를 낸다(옮길 자료 없음). 위 "조용해진 일 감추기"와 따로다: 접힌 일은 감춘 집합과 그 숫자에 들어가지 않는다.
- 하트비트 `autoClose.fold{markCall, markTidy, backCreate, backUpdate}`(설치 뒤 누계): 통화가, 새벽 정리가 새로 표시한 수와 겹친 `create`로, `update`로 다시 연 수. 판정(보기 전에 정함): 14일 뒤 표시한 수가 30 이상일 때 돌아온 수 ÷ 표시한 수가 10% 이하면 둔다, 25%까지면 표시 뒤 3일은 접지 않는 안을 회의에 올린다, 넘으면 접기를 그만둔다. 설치 전에 표시된 일이 돌아온 것도 섞여 처음에는 높게 나온다. **접힌 수를 성과로 쓰지 않는다.**

## 약속 시각 (v6.3)
- 분석 결과 tasks의 `dueTime`("HH:MM")을 `workflow_items.due_time`에 둔다. 스위치는 없다. 폰은 `quote`에 그 시각으로 읽히는 말이 없으면 비운다(`DueTime.said`). quote가 자막과 글자까지 같지 않으면 자막에도 있어야 한다.
- 시각 읽기(`DueTime.read`): "밤 9시"는 21:00, "오후에 네 시"는 16:00처럼 때를 나타내는 말대로 읽고, 때를 말하지 않았으면 7~12시와 1~4시만 받는다(07:00~16:59, 5시와 6시는 비운다). 두 가지로 읽힐 수 있으면(밤 12시, 1~2시, 두 세시쯤, 9시 10시쯤, 네시 십분 전, 세 시 이후, "저녁 먹고 7시에") 비우고, 안 된다고 한 시각과 "아까 2시에"도 비운다. quote가 글자까지 같지 않으면 quote가 있던 줄 가까이(앞뒤 30초)에서만 찾고, 받아쓰기가 자신 없다고 한 숫자면 비운다. 통화 당일인데 통화 시각보다 이른 시각도 비운다.
- 시각이 바뀌었는데 새 시각이 분명하지 않으면 옛 시각도 지운다(update에서 비운 시각, "none"). 사용자가 고친 일은 날짜는 두고 시각만 지운다. 같은 업체(또는 업체를 모르는 쪽)의 같은 제목이 뒤 통화에서 새 일로 또 오면 update처럼 날짜와 시각을 받고, "끝났는지 확인"이었으면 다시 연다. 옛 날짜가 아직 앞인데 다른 날짜로 오면 새 일로 만든다. 업체가 다르면 옛 일은 건드리지 않는다. "끝났는지 확인"인 일에는 시각을 보이지 않는다.
- 바뀔 때: 새 날짜만 오면 시각을 비우고, 시각만 오면 날짜를 둔다. 새벽 정리가 날짜를 바꾸면 시각을 비우고, 합칠 때 날짜가 없는 쪽은 날짜와 시각을 함께 넘겨받는다.
- 화면과 카드는 오늘이나 그 뒤의 약속만 "내일 14:00"으로 보인다. 시각 없는 날짜는 지금처럼 보이지 않는다.
- 하트비트 `dueTime{given, unquoted, open}`: 분석이 준 시각, 말에 없거나 분명하지 않아 비운 시각(누계), 시각이 있는 열린 일(지금). `unquoted`가 `given`의 30%를 넘으면 [분석 규칙] 8번의 말을 본다.

## 아침 알림의 소리(v6.9, 꺼진 채 나감)

- 원격 설정 `morning.mode`: `old`(기본, v6.8까지와 똑같음), `new`. 빠지거나 다른 값이면 폰이 저장값을 지킨다. 되돌리기는 명시적으로 `old`.
- `new`에서 달라지는 것: ① 아침 알림 기본 시각이 6시에서 7시(손수 고른 시각은 그대로). 켜진 날 이미 6시에 알렸으면 7시에 다시 알리지 않는다. ② 소리는 평일(월~금, `HOLIDAYS`에 없는 날)에, 오늘 남은 약속 시각이 있거나 어제부터 새로 생긴 일이 있을 때만 난다. 나머지 날은 같은 알림이 소리 없이 온다. 카톡이 간 날과 안 간 날이 같다. 새 버전 대기와 "늦게 정리된 통화"만으로는 소리를 내지 않는다. ③ 제목은 오늘 첫 약속("오늘 14:00 제목, 업체"), 없으면 가장 최근에 생긴 일. 본문은 많아야 두 줄이고 "카카오톡에 보냈어요"는 마지막 줄. ④ 저녁 알림은 `notif` 장부에 어제까지 14일이 다 있고 그동안 누름이 3번 미만이면 쉰다. 저녁 작업(자가 복구, 점검, 늦은 통화 기록)은 그대로 돌고, 통화 뒤 확인 알림은 저녁 보고가 거두지 않으므로 제 수명(이틀)까지 남는다. 쉬는 동안에는 누를 알림이 없어 `old`로 되돌릴 때까지 쉰다.
- 켜기 전에 볼 것(설계 7절): `notif`가 14일 쌓였고, v6.6 뒤 평일 10일 중 9일의 포함률이 95% 이상.
- 켠 뒤 판정: 첫 14일은 버리고, 뒤 14일의 `notif.morningLoud`에서 left/posted가 70% 이상이면 아침은 더 고치지 않는다. posted가 8 미만이면 14일 더 센다.
- 공휴일 표는 2027년까지다. 그 뒤에는 `ClaudeCallAnalyzer.HOLIDAYS`에 해를 더한다.

## 약속 시각 전 한 줄 (v6.4, 세기만 하는 채 나감)
- 원격 설정 `remind.mode`: `off`, `count`(기본: 깨어나 세기만 하고 아무것도 안 보인다), `on`. `remind.leadMin` 30/60/90(기본 60). 빠진 칸은 폰이 저장값을 지킨다. 끄기는 명시적으로 `off`.
- 대상: 열려 있고 감춰지지 않은 일 가운데 날짜와 시각(07:30~21:00)이 있고 "끝났는지 확인"이 아닌 것. `leadMin` 전에, 07:00보다 이르면 07:00에 한 번. 그 안에 처음 알게 된 약속은 20분 넘게 남았을 때만 바로 한 번. 한 시간 안의 약속은 한 알림으로, 하루 5번까지.
- 알람은 가장 가까운 한 건만 건다. 울릴 때 DB를 다시 읽으므로 끝났거나 옮긴 일은 울리지 않는다. 다시 거는 때: 울린 뒤, 분석 결과를 적용한 뒤(밤 계산 포함), 하트비트, 재부팅과 업데이트. 통화 중이면 3분마다 다시 보고 약속 시각 전일 때만 알린다.
- 잠금 화면에는 "14:00 약속이 있어요"까지만 보인다. 알림 통로는 "이음 약속".
- 하트비트 `remind{mode, would, shown, late, inCall, capped, inexact, blocked, fired, short, afterHour, changedAfter, missed{inCall, late}}`(누계): `would` 알렸을(알린) 알림 수, `late` 정한 때보다 10분 넘게 늦은 수, `capped` 하루 5번을 넘어 뺀 수, `inexact` 정확한 알람이 거절된 수, `blocked` 알림이 꺼져 있어 못 보인(`count`에서는 못 보였을) 수, `fired` 알람이 직접 깨운 수, `short` 20분 이하로 남아 처음 알아 넘긴 수, `afterHour` 약속 시각이 지난 뒤에야 처음 안 약속(매시간 분석이라 당일 약속에서 생긴다), `changedAfter` 알린 뒤 약속 시각 전에 바뀌거나 취소되거나 끝난 수, `missed` 미리 알고도 못 알린 약속(`inCall` 통화가 끝나지 않아, `late` 폰이 깨어나지 않아).
- 켤 조건: `count`로 `would` 10 이상, `late`가 그 20% 이하, `capped` 0, `missed`의 둘을 더한 값이 `would`+`missed`의 10% 이하, `blocked` 0(0이 아니면 알림 권한과 통로부터 본다). `short`+`afterHour`가 `would`보다 많으면 알려 줄 수 있는 약속이 적다는 뜻이니 켜는 것보다 분석을 앞당기는 것을 먼저 본다. 넘으면 켜지 않고 v6.3의 시각 규칙을 본다.
- 켜기 전까지 고칠 것: 묶은 알림에서 약속 하나가 바뀌면 남은 약속을 다시 알리기.

## 바로 도는 일 세기 (v6.5, 세기만 하는 채 나감)
- 분석이 새 할 일에 `nature` "now"(통화 뒤 그날 안에 전달, 이동, 전화로 끝나는 일)를 붙이면 폰이 한 번 더 본다(`NowJobs.sure`): 시각이 있거나, 날짜가 통화 날 뒤거나, 돈·수량·안전·계약 말, 회신을 기다리는 말, 내일·모레·요일, 누수·보수·설치·레미콘·공문·이체가 있거나, 알아보겠다 정도(tentative)거나, 말에 시각이 있으면 "now"로 치지 않는다.
- 원격 설정 `tasks.skipNow`: `off`, `count`(기본: 지금처럼 만들고 `applied`에 `now:true`만 남긴다), v6.8에서 `on`은 없앴다(폰에 남은 `on`은 `count`로 읽는다). 대신 `tasks.rules`의 `now`가 만들어진 일을 다음 밤에 감춘다. 끄기는 명시적으로.
- 하트비트 `autoClose.skipNow`: 만든(늦게 분석된 통화면 분석된) 다음 날 0시부터 14일을 `r1`~`r3`과 같은 방법으로 센다. `made` 표시하고 만든 수, `left` 만들지 않은 수(최근 90일, v6.8부터 늘 0). 하루 한 번 세기(`tasks.autoClose`가 `count`나 `on`)에 함께 나온다.
- 판정 조건: 되살아남(`upd`+`near`+`talk2`) ÷ `seen`의 윌슨 95% 상한이 20% 이하. `seen` 30까지 약 40일로 보고, 판정은 `seen` 60에서 한 번만 한다. 날마다 보다가 처음 통과한 날 켜지 않는다. v6.6~v7.0 설계에서 `on`은 쓰지 않기로 했다(만들되 감추는 쪽으로 바꾼다).
- 고칠 것(적어만 둠): "5시에 갈게요"처럼 때를 말하지 않은 5시와 6시는 시각으로 읽히지 않아 "now"로 통과한다.
