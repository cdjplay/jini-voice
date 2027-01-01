지니 3.6.29-wake-tight (versionCode 82) — v3.6.28-wake-loud 전체 포함 + 실사용 로그의 호출 오탐 3가지 정밀 수정
0) 최우선 원칙: 8095/8096 서버 무변경 · 본문(QuietCommandAudio) · 구글 온라인 STT 기본 · LocalNotifyPoller(ACK) · v3.6.28 4단계 자동 전환 유지 · 고정 서명 키 그대로 · 매니페스트·레이아웃·리소스 무변경 · dex 내 ToneGenerator/AudioTrack 0건.
1) [목적] 2027-01-02 오전 v3.6.28-wake-loud 실사용 로그에서 확인된 3가지 결함을 고친다.
   - 08:21:51 오호출: 배경=43 · 발화=229 · 피크=790 이 "조용한 방 자동 통과" 로 통과 → 구글 STT 무음 오류 7 이 3연속(대화 종료).
   - 08:20:31 엇박자: 08:20:28 TV 수준(0.125 · boost 2.4 · 배경 210.7) 전환 3초 뒤 배경=124 로 내려가자 "조용한 방 완화(+4.5dB · 최소 발화 204 · 피크≥248)" 가 열림.
   - 3.9초 재로드 공백: 08:03:05 · 08:05:08 · 08:05:19 · 08:20:28 전환마다 호출어 모델 재로드 3.9초(그동안 호출어 듣기 중단).
2) [QuietWakePolicy.kt]
   - 매우 조용한 방(배경 < 50) 물리 바닥: VERY_QUIET_MIN_UTTER_RMS = 280.0 · VERY_QUIET_MIN_PEAK = 900. decide() 의 매우 조용한 방 자동 통과는 이 바닥(발화 ≥280 && 피크 ≥900)을 함께 만족할 때만 통과한다(quietAutoPass). dB 게이트 OFF·학습 전(settled=false)에도 바닥은 유지. 08:21:51(발화 229·피크 790) 차단, 같은 배경의 실제 호출(발화 700·피크 2600)은 통과.
   - TV/큰 소음 잠금(roomLockedNoisy): decide() · inputDivisor() · targetGain() · adaptiveMinRms() · peakFloor() · effectiveQuietFactor() 에 선택 인자 추가(기본 false = v3.6.28 과 동일). true 이면 완화 계수 0 — dB −2.0dB 완화 · 소프트 게인 ≤4배 · 정규화 바닥(6800) 낮춤 · 매우 조용한 방 자동 통과가 모두 닫힌다. 08:20:31 잠금 판정: 최소 발화 348 · 기준 +6.5dB · 피크 하한 400(완화 없음) → 실제 호출(발화 9781·피크 30572)은 그대로 통과. 배경 150 이상에서는 잠금 전후 판정 동일.
   - GateDecision 에 roomLockedNoisy · quietAutoPass · floorOk · lockBlockedRelief 추가(로그 사유 표시용). quietZone 은 "완화가 실제로 열렸는가(f>0)" 로 정리.
3) [KwsModelConfig.kt]
   - WakeRoom.TV boost 2.4 → 2.0(STANDARD_KEYWORD_BOOST) 통일 · wakeFile(0.125, 2.0) = keywords-tv-0.125-b2.0.txt (soft 기본 0.080/2.4 의 keywords.txt 와 분리 · 기존 감도 '기존' 은 엔진 wakeFileFor 가 keywords.txt 고정 사용).
   - WakeRoomTracker: 하강 유지 경계를 "지금 그 방일 때만" 적용 — MID 방 >122.0 · TV 방 >140.0 · LOUD 방 >230.0. 상승 진입은 130 / 150 / 250 그대로. 유지 프레임 상승 30(3초) · 하강 60(6초 · v3.6.28 50). lockedNoisy = TV·LOUD.
     (v3.6.28 은 MID 유지 조건이 room != QUIET && rms > 125 라 LOUD/TV 에서 125~130 구간이면 MID 로 한 번 내려섰다가 다시 QUIET 으로 갔다 — 실로그 08:05:08 → 08:05:19.)
   - 실로그 재생: 08:03:05 큰 소음(965.6) → 08:05:08(127.9) LOUD→QUIET 직행(전환 1회) → 08:05:19(102.5) 추가 전환 없음 → 08:20:28(210.7) TV. v3.6.28 은 LOUD→MID→QUIET→TV 4회 재로드.
4) [SherpaKwsWakeEngine.kt]
   - 매 프레임 roomTracker.lockedNoisy 를 decide() · inputDivisor() · targetGain() 에 전달 — TV·LOUD 방에서는 순간 배경이 150 미만(또는 50 미만)이어도 완화·자동 통과가 열리지 않는다.
   - 4단계 시작 로그: "4단계 자동 시작 · 조용한 환경 0.080 / 중간 소음 0.100 / TV 수준 0.125(보정 2.0) / 큰 소음 0.155(보정 2.0) · 전환 유지 상승 3.0초/하강 6.0초 · TV·큰 소음 잠금".
   - 전환 로그: "호출어 전환 재로드 시작 — 이전 방 → 새 방 · 재로드 동안 호출어 듣기 잠시 중단" → 완료 줄에 " · 모델 재로드 3.9초 · 듣기 중단 3900ms · TV/큰 소음 잠금 시작/해제/유지" 추가.
   - 호출 감지 로그: 조용한 방 자동 통과(물리 바닥 ≥280·피크≥900) · TV/큰 소음 잠금 (조용한 방 완화 닫힘). 후보 보류 사유에 "매우 조용한 방 물리 바닥 미달 (발화=229·피크=790 < 기준 발화≥280·피크≥900)" 추가.
   - 3.9초 재로드 공백: 백그라운드 스레드 선행 로드 + 원자적 교체는 하지 않았다 — KeywordSpotter(네이티브 onnxruntime)를 두 개 동시에 살리면 네이티브 메모리 2배(OOM 시 앱 크래시)와 네이티브 동시성 위험이 있는데 실기기 검증 수단이 없다. 대신 ① 자기 방 유지 규칙·하강 6초·복귀 여유 확대로 전환 횟수 자체를 줄이고(실로그 4회 → 3회) ② 재로드 시작/완료와 듣기 중단 시간을 로그로 남긴다. 스레드·스트림 소유 구조는 v3.6.12 그대로.
5) [시험] JVM 14종 ALL PASS — run_room_test.sh 3,921프레임(v3.6.28 1,431) · run_quiet_wake_check.sh 125,354 검사 · 나머지 12종 동일. checks/VoiceDiagnostic.kt 사본도 3.6.29 로 맞춰 run_diag_test 가 새 버전 문자열을 실제로 검증.
6) [설치] AI음성비서-v3.6.29-wake-tight.apk · versionCode 82 · versionName 3.6.29-wake-tight · 기존 앱 삭제 없이 덮어쓰기. 실기기에서의 오호출 감소·전환 횟수·배터리·OOM 은 별도 확인 필요.

지니 3.6.28-wake-loud (versionCode 81) — 3.6.27-wake-mid 전체 포함 + 4단계 자동 호출 전환(큰 소음 0.155 · 보정 2.0 추가)
0) 최우선 원칙: 8095/8096 서버 무변경 · v3.6.27 기능(3단계 자동 0.080/0.100/0.125 · 알림 ACK · 글자 우선 · STT · 호출 대기 로직) 한 줄도 변경 없음 · 고정 서명 키 그대로 · 매니페스트·레이아웃·리소스 무변경.
1) [목적]
   - TV 수준(배경 ≥150)에서 가끔 혼자 호출되는 오호출을 줄이기 위해, 더 큰 소음(배경 RMS ≥250) 구간을 4번째 단계(큰 소음)로 추가했다.
   - 큰 소음에서는 문턱값을 0.155 로 올리고 키워드 가산점(boost)도 2.4 → 2.0 으로 낮춘다.
2) [KwsModelConfig.kt]
   - WakeRoom 4단계 + boost 분리: QUIET(조용한 환경 · 0.080 · 2.4) / MID(중간 소음 · 0.100 · 2.4) / TV(TV 수준 · 0.125 · 2.4) / LOUD(큰 소음 · 0.155 · 2.0).
   - WakeRoomTracker.step: LOUD 진입 rms ≥ 250.0 · 유지 room == LOUD && rms > 235.0. 상승 30프레임(3초) · 하강 50프레임(5초) · 직행 점프 1회 hold 기존 그대로.
   - wakeFile(threshold, boost): threshold 와 boost 를 함께 반영해 충돌 없이 고유 파일 이름 — 기본 soft 0.080/2.4 = keywords.txt, soft 0.100/0.125 = keywords-soft-0.100.txt / keywords-soft-0.125.txt, 큰 소음 0.155/2.0 = keywords-loud-0.155-b2.0.txt.
3) [SherpaKwsWakeEngine.kt]
   - 시작 시 MID · TV · LOUD 키워드 파일을 미리 생성(단계별 threshold·boost)하고, 방 전환 때 threshold 와 boost 를 함께 바꿔 해당 파일로 호출어 모델을 다시 연다.
   - 시작 로그: "4단계 자동 시작 · 조용한 환경 0.080 / 중간 소음 0.100 / TV 수준 0.125 / 큰 소음 0.155(보정 2.0)" · 전환 로그에 단계 라벨·문턱·보정(boost) 표시.
   - 기존 감도('기존')는 슬라이더 문턱값과 무관하게 keywords.txt 하나를 그대로 사용(v3.6.26 동작 보존).
4) [시험] WakeRoomTest 1,431프레임 — QUIET↔MID↔TV↔LOUD 진입/히스테리시스(125·145·235)/직행 점프/3초·5초 유지 프레임/파일 이름 전수. JVM 14종 ALL PASS.
5) [설치] AI음성비서-v3.6.28-wake-loud.apk · versionCode 81 · versionName 3.6.28-wake-loud · 기존 앱 삭제 없이 덮어쓰기. 실제 큰 TV 소음에서의 오호출 횟수는 실기기 별도 확인 필요.

지니 3.6.27 | 서명키 찾기 및 업데이트
새 폴더에 모두 풀고 SIGN.cmd를 실행하세요. JDK 17 이상, Android SDK Build Tools 34.0.0 필요.
현재 폴더, D:\Jini-Signing-Backup, 사용자 .android, 바탕화면, 다운로드, 문서, C·D 루트와 바로 아래 Jini 관련 폴더를 제한된 깊이로 검색합니다.
.jks, .keystore, .p12, .pfx 후보 중 MATCH는 인증서 일치, MISMATCH는 불일치입니다.
번호만 표시된 파일은 잠겨 있거나 아직 확인할 수 없는 후보입니다. 본인의 지니 서명키만 선택하세요.
번호 입력 후 Enter. 다른 폴더는 B로 직접 선택, 종료는 Q. 비밀번호는 해당 PC에서 직접 입력합니다.
잠긴 키는 인증서 확인과 서명 단계에서 비밀번호를 각각 요청할 수 있습니다. 키와 비밀번호를 공유하지 마세요.
서명과 검증을 모두 마치고 SIGNATURE MATCH가 뜨면 Jini-3.6.27-wake-mid-VERIFIED.apk만 설치합니다.
원본 인증서 SHA-256 3cb82c26dc424bcad29943066271e3d5e29355143b5ccd745b8913b28c8ae0e8
키가 없으면 3.6.26을 만든 PC나 기존 빌드 환경에서 원본 키를 확인하세요. 기존 앱은 삭제하지 마세요.
wake-mid.bin은 올려주신 3.6.27 APK입니다. 재빌드할 필요가 없습니다. 소스 재빌드 시에만 BUILD.cmd 사용.
Windows 실서명과 설치는 미검증입니다.

2. 전용 호출어 모델 사용, 호출 감도 '작은 목소리 (기본)' 선택 후 호출 대기 재시작
   '기존' 감도는 종전 슬라이더 유지. 본문 인식, 알림, 서버 변경 없음.
3. 마이크 배경 RMS에 따라 자동 전환. TV 실제 전원은 조회하지 않음.
   최초 약 5초 학습. 상승 3초 연속 130 이상 중간, 150 이상 TV 수준
   하강 5초 연속 145 이하 중간, 125 이하 조용함. 크게 변하면 한 번에 이동.
   호출어 문턱값 0.080 / 0.100 / 0.125. 단계별 호출어 파일과 엔진 설정을 함께 적용.
4. 같은 거리, 같은 목소리로 조용함 → 약한 TV → 평소 TV → 약한 TV → 조용함 순서로 시험
   환경 변경 후 15초 이상 기다리고 KWS 전환 로그에서 실제 단계와 배경값 확인
   각 환경에서 평소 목소리 5회, 작은 목소리 5회. 매번 호출 대기로 돌아온 뒤 다음 호출.
   말하지 않는 1분간 오호출 수도 기록. 중간 소음 로그가 없다면 볼륨을 조금씩 조정.
   기록 예시  | 단계 ___ | 배경 ___ | 평소 __/5 | 작게 __/5 | 오호출 __회
   PC 빌드, 서명, 실제 음성 인식률은 별도 확인 필요. 아래는 구버전 이력임.

# 📱 AI음성비서 (안드로이드 · sherpa-onnx 한국어 스트리밍) — 설치 방법

> v3.0부터 호출어 인식 엔진이 **Vosk → sherpa-onnx 스트리밍 한국어 음성인식**으로 바뀌었습니다.
> **v3.1-kws**는 여기에 **전용 호출어 모드(`KeywordSpotter` · `kairess/ko-kws-zipformer-tiny` 약 8.9MB)** 와
> **실시간 자막·음량(RMS/dB) 오버레이**를 더했고, 설정에서 기존 자유 받아쓰기(약 132MB)와 골라 쓸 수 있습니다.
> 앱 이름 **`AI음성비서`**, 패키지 ID **`com.jini.voice`**, 고정 서명 키는 그대로라 기존 앱 위에 **덮어쓰기 설치**됩니다.

> **회원가입 0번 · API 키 0개 · 100% 무료 · 100% 오프라인 인식**
> 보조폰(갤럭시 S10+, Android 12)에서 `HotwordPlugin Free` + `MacroDroid`를 대신하는 앱입니다.
> - 호출어를 부르면 → "네" 하고 듣고 → **8095 `POST /voice`** 에 물어보고 → 답을 소리로 읽고 → **연속 대화**
> - "끝/그만/종료" 또는 무음이 계속되면(3번째) → **종료음(뾰로롱 50%)** → 다시 호출어 대기
> - 호출어 대기는 **sherpa-onnx `streaming-zipformer-korean-2024-06-16` (int8 · 약 126MB · Apache 2.0)** 이 실시간으로
>   한국어 문장을 그대로 전사하고, 그 안에 호출어(정확 또는 발음 유사)가 들어오면 즉시 깨웁니다.
>   (TV 흡수 단어·Grammar 같은 꼼수 없이 진짜 문장을 읽습니다)
> - **v3.1-kws**: 호출어 대기는 기본이 **전용 호출어 모드** — `sherpa-onnx KeywordSpotter` +
>   `kairess/ko-kws-zipformer-tiny` (int8 · 약 8.9MB · 한국어 5,559시간 학습 · Apache 2.0)로 설정한 호출어만 정확히 잡습니다.
>   설정에서 **기존 자유 받아쓰기 모드**(`streaming-zipformer-korean-2024-06-16`, int8 · 약 132MB)로 언제든 바꿀 수 있으며,
>   두 모델은 폴더가 달라(`sherpa-kws` / `sherpa-korean`) 서로 지우지 않습니다.
> - **실시간 자막·음량 오버레이**(기본 켜짐): 호출어 대기·대화 중 화면 위쪽에 듣는 글자/호출 감지 배지와 `RMS · dB` 레벨을 띄웁니다.
>   '다른 앱 위에 표시' 권한이 없으면 앱은 그대로 동작하고 오버레이만 표시되지 않습니다.
> - 인터넷은 **8095 호출**·**모델 1회 다운로드**와(v3.6.2부터) **온라인 음성인식(구글 SpeechRecognizer · 기본 켜짐)** 에 씁니다. 설정에서 끄면 오프라인 모델만 씁니다.

---

## v3.6.26-notify-ack 변경 (2027-01-01 · `versionCode 79`) — 8095 알림 읽음 확인(ACK) · attempt 재전송 대응 · 구서버 404 하위 호환

> v3.6.25-local-notify(`c56ea1e0`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. v3.6.25 기능(7초 폴링 · 대화 중 끼어들지 않기 · 404 백오프 · 구글 STT 기본 · Whisper 선택 · 429/네트워크 쿨다운 · 빠른 첫 듣기)은 그대로이며 매니페스트·레이아웃·리소스 무변경입니다.

- **① 목적** — `8095 HOTFIX9.6`(`JINI_NOTIFY_R2`)이 알림을 지니앱에 내려보낸 뒤 **실제로 낭독이 끝났는지(ACK)** 를 확인하고, 실패하면 **최대 2회(attempt 1→2→3) 재전송**합니다. 지니앱이 그 왕복에 맞춰 중복 없이 한 번만 읽고, 실패는 정확한 사유로 알려 다시 받습니다.
- **② `LocalNotifyPoller.kt` (Android 의존 0 · JVM 시험 가능)**
  - **`attempt` 파싱** — `GET /voice/notify/poll?since=<id>` 응답의 각 alert 에서 `id · event · text · ts · attempt`(없으면 1 · 비정상 값 1)를 읽습니다. `LocalNotifyAlert.attempt` 추가(기본 1 · 기존 호출 호환).
  - **중복 낭독 방지** — 이미 `played` 로 기록한 id(`ackedPlayedIds`)는 **다시 읽지 않습니다**(서버가 재전송으로 내려오면 `played` ACK 만 다시 보냄). 같은 id · 같은 `attempt` 는 한 번만 처리하고, 서버가 `attempt` 를 올려 보내면(1→2→3) 아직 `played` 가 아니므로 **다시 재생**합니다.
  - **`POST /voice/notify/ack`** — 같은 Bearer 토큰 · 연결/응답 3초 타임아웃 · **백그라운드 데몬 스레드 1개(`jini-notify-ack`, UI 블로킹 없음 · `stop()` 에서 정리)** 로 보냅니다. 본문은 `{"id","attempt","status","reason"?}` — `deferred`(`busy_conversation`, 대화 중 보류) · `speaking`(재생 시작) · `played`(실제 재생 완료) · `failed`(`tts_timeout` · `tts_error` · `tts_start_failed` · `tts_exception` · `tts_unavailable` · `no_tts_engine` · `interrupted` · `cancelled` · `no_speaker`).
  - **`since`(lastSeenId) 관리** — `lastSeenId` 는 **`played` 완료된 연속 id** 에서만 전진합니다(중간이 비면 점프하지 않음 · `lastAckedId` 도 함께 전진). 재전송 대기 중인 id 는 `attempt` 추적으로 계속 받아 서버가 `id <= since` 로 재전송해도 놓치지 않습니다.
  - **구서버(`HOTFIX9.5`, `/voice/notify/ack` 404) 하위 호환** — ACK 가 404 를 돌려주면 로그 1줄만 남기고 **10분간 ACK 를 조용히 생략**하며, 지금까지 전달한 id 까지 `since` 를 전진시켜 **v3.6.25 와 똑같이 정상 낭독**합니다. 10분 뒤 다시 ACK 를 시도해 2xx 면 신서버 규칙으로 복귀합니다.
  - `LocalNotifyQueue`: 같은 id 는 새로 넣지 않되 **`attempt` 가 올라온 재전송은 최신 attempt 로 갱신**합니다.
- **③ `VoiceService.kt` · `Speaker.kt` 연동**
  - 폴러 → 메인: 새 알림을 대기열에 넣고, 호출어 대기(idle)가 아니면(대화·녹음·STT·응답·다른 낭독 중) **`deferred(busy_conversation)` ACK** 를 보내고 보관했다가 idle 복귀 즉시 낭독합니다(대화 중 끼어들지 않음 유지).
  - 낭독 시작 시 `speaking` → **`Speaker.speakResult`** 로 실제 재생 결과를 받아 성공(`onDone`)이면 `played`, 실패(엔진 없음 · 시작 실패 · 예외 · 오류 콜백 · 타임아웃)면 `failed(reason)` ACK 를 보냅니다. 기존 `Speaker.speak(text, rate, onDone)` 시그니처·동작은 그대로입니다.
  - 낭독 도중 새 대화 · 글자 질문 우선 · 빈 전송 중단으로 중단되면 `failed(interrupted)`, 일시 중지 · 서비스 종료면 `failed(cancelled)` → 서버가 attempt 를 올려 다시 보내면 그때 재생합니다. 이미 `played` 인 id 는 대기열에서 건너뜁니다.
  - 낭독 로그는 attempt 1 이면 기존과 동일(`서버 알림 낭독 · id=… · event=… · text=…`), 재전송이면 `· attempt=N` 이 붙습니다.
- **④ 버전 `3.6.26-notify-ack` / `versionCode 79`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: JVM 단위시험 13종 **ALL PASS(총 1,733,391 checks)** — 신규 `LocalNotifyAckTest` 232(상수·`ackUrl`·ACK JSON·로그 · HOTFIX9.6 `attempt` 파싱 · deferred/speaking/played/failed 전송·토큰·3000ms · attempt 1→2→3 재전송 허용·같은 attempt 무시·played 뒤 재전송은 played ACK 만 · played 중복 방지·서버 재시작 초기화 · 404 구서버 10분 백오프·since 전진·복구 · localhost 실제 HTTP 왕복·실제 404 · 비동기 ACK UI 비블로킹·스레드 누수 0 · queue attempt 갱신·종합 시나리오) · `LocalNotifyPollerTest` 197(v3.6.25 181 + played 커서 16) · 기존 11종 전체 통과(WhisperSttTest 1,131 · MicLifecycleTest 598 · OnlineSttTest 110 · WakeWordGuardTest 478 · EndCommandTest 298 · SimpleGptTest 215 · ChimeTest 755 · VoiceDiagnosticTest 380 · Wake114Test 1,602,827 · QuietWakePolicyTest 125,153 · TypedQuestionTest 1,017) · 로컬 `kotlinc` 컴파일(48파일 + 스텁) 오류 0(경고 26 = v3.6.25와 동일) · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명 3cb82c26…8ae0e8) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰·S23+ 덮어쓰기 설치, `8095 HOTFIX9.6` 실연동 ACK 왕복(played 확인 · failed → attempt 2/3 재전송 낭독), 대화 중 deferred 뒤 대화 종료 후 낭독, 실제 TTS 완료 콜백 시점, 화면 회전·생명주기.

## v3.6.25-local-notify 변경 (2027-01-01 · `versionCode 78`) — 8095 HOTFIX9.5 로컬 알림 대기열 수신 · 지니 목소리 즉시 낭독

> v3.6.24-google-stt-default(`427de948`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. v3.6.24 기능(구글 온라인 STT 기본 · Whisper 선택 · 1회 마이그레이션 · 429 10분/네트워크 3분 쿨다운 · 빠른 첫 듣기)은 한 줄도 바꾸지 않았습니다. 매니페스트·레이아웃·리소스 무변경.

- **① 목적** — TV 가 꺼져 있을 때 `8095 HOTFIX9.5` 가 MacroDroid 웹훅 대신 인메모리 대기열(`GET /voice/notify/poll?since=<id>`)에 세탁/건조 완료·3분 재알림 문구를 넣어 두면, 지니앱이 상시 대기 중에 이 알림을 받아 **지니 목소리(TTS)로 바로 낭독**합니다.
- **② 신규 `LocalNotifyPoller.kt`** (Android 의존 0 · JVM 시험 가능)
  - `GET <base_url>/voice/notify/poll` · `Authorization: Bearer <token>` · 연결 3초 · 응답 4초.
  - 앱/서비스 시작 뒤 **첫 폴링은 `?since=` 없이** 호출해 서버의 현재 `latest_id` 만 기억(옛 알림 재낭독 방지). 이후 **7초 간격**으로 `?since=<lastId>` 호출 — `id > lastId` 인 새 알림만 오름차순으로 대기열에 넣고 `lastId` 를 갱신합니다(중복 id 무시).
  - `404`(HOTFIX9.4 이하 · 미지원)는 **로그 1회만** 남기고 **60초 백오프**, 그 밖의 네트워크/HTTP 오류는 조용히 무시(크래시·마이크 방해·로그 도배 없음).
  - 서버 재시작으로 `latest_id < lastId` 가 되면 `lastId = latest_id` 로 자동 재동기화해 이후 새 알림을 놓치지 않습니다.
  - `LocalNotifyQueue`: 대화·녹음·STT·응답 중에는 보관만 하고 호출어 대기(idle)일 때만 꺼냅니다.
- **③ `VoiceService.kt` 연동**
  - 서비스 시작(`running=true`) 직후 백그라운드 데몬 스레드(`jini-local-notify`)로 폴링 시작 · `stopEverything`/`onDestroy` 에서 즉시 중지(누수 0).
  - 새 알림이 오면: **활성 마이크 녹음/STT/대화 응답 중에는 절대 끼어들지 않고** 대기열에 보관했다가, 호출어 대기(idle)로 돌아오는 즉시 기존 `Speaker.speak` 경로로 지니 목소리 낭독 + 화면·로그 `[알림] 서버 알림 낭독 · id=… · event=… · text=…` · 상태 문구 `서버 알림 낭독 중… · <문구>`.
  - 낭독 전 호출어(KWS) 엔진을 내리고(`stopWakeForIdle`) 낭독 완료 + 기존 꼬리 여유(`postCueGuardMs` 220/120ms) 뒤 호출어 대기를 다시 엽니다 — KWS 마이크가 자기 TTS 를 호출어로 오인하지 않습니다. 낭독 중에는 `startWakeEngine` 을 막고, 빈 문구는 건너뜁니다.
  - 글자 질문 우선·일시 중지·빈 전송 중단·새 대화 시작 때 진행 중 낭독 예약을 취소하고, 대기 알림은 호출어 대기 복귀 때 순서대로 낭독합니다.
- **④ 버전 `3.6.25-local-notify` / `versionCode 78`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: JVM 단위시험 12종 **ALL PASS(총 1,733,143 checks)** — 신규 `LocalNotifyPollerTest` 181(초기 since 없음 동기화 · 새 알림 오름차순 · 중복 id 무시 · 서버 재시작 재동기화 · 404 로그 1회/60초 백오프 · 네트워크 예외/HTTP 오류 무해 · HOTFIX9.5 실제 JSON 파싱 · localhost 실제 HTTP 왕복/Bearer/404/연결 거부 · idle 대기 후 낭독 · 폴러 스레드 start/stop 누수 0) · 기존 11종 전체 통과(WhisperSttTest 1,131 · MicLifecycleTest 598 · OnlineSttTest 110 · WakeWordGuardTest 478 · EndCommandTest 298 · SimpleGptTest 215 · ChimeTest 755 · VoiceDiagnosticTest 380 · Wake114Test 1,602,827 · QuietWakePolicyTest 125,153 · TypedQuestionTest 1,017) · 로컬 `kotlinc` 컴파일(48파일 + 스텁) 오류 0(경고 26 = v3.6.24와 동일) · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명 3cb82c26…8ae0e8) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰·S23+ 덮어쓰기 설치, `8095 HOTFIX9.5` 실연동 낭독 체감(세탁/건조 완료·3분 재알림), TV 꺼진 상태에서 실제 수신·지니 목소리 낭독·호출어 대기 복귀, 대화 중 알림 도착 시 끼어들지 않고 대화 종료 뒤 낭독되는지, 화면 회전·생명주기.

## v3.6.24-google-stt-default 변경 (2027-01-01 · `versionCode 77`) — 구글 온라인 STT 기본 우선(Whisper 는 설정에서 켜는 선택) · 업그레이드 1회 자동 전환

> v3.6.23-stt-timeout-cooldown(`02ba0ca6`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. v3.6.23 기능(429 10분 쿨다운 · 연결 실패·시간 초과 2회 연속 3분 쿨다운 · 응답음 꼬리 보정 · `구글 인식으로 전환 중…`)은 한 줄도 바꾸지 않았습니다. 매니페스트 무변경.

- **① 문제 (실사용 로그 2027-01-01 13:44:41~13:45:08)**
  - 무료 Groq Whisper 쿨다운이 풀린 직후 `4.9s 무음 + 20s 상한 녹음 + HTTP 429`로 **26초 멈춰 말을 두 번 해야 했습니다**. 반면 구글 STT 는 준비 0.2~0.3초 · 429 없음 · 지연 없음으로 훨씬 안정적입니다.
  - 사용자가 구글 STT 우선 기본 전환을 승인 — 앱의 기본 인식 경로를 구글 온라인 STT 로 바꿉니다.
- **② 기본값 전환 (`Settings.kt` · `WhisperSttClient.kt`)**
  - `WhisperSttClient.DEFAULT_WHISPER_STT = false` → `Settings.whisperStt(ctx)` 기본값이 **꺼짐(false)** 입니다. `onlineStt(ctx)` 기본값은 **켜짐(true) 유지**.
  - 새 설치의 인식 경로는 `commandSttMode(false, true)` = **구글 STT**(`MODE_GOOGLE`)이고, Whisper 는 설정에서 직접 켜는 **선택**입니다.
- **③ 업그레이드 1회 자동 전환 (`Settings.kt` · `MainActivity.kt` · `VoiceService.kt`)**
  - `Settings.MIGRATION_WHISPER_OFF_FLAG = "whisper_default_off_v3624"` · `migrateWhisperDefaultOffOnce(context)`: 플래그가 없을 때만 `whisper_stt=false` · `online_stt=true` 로 저장하고 플래그를 남깁니다(전환이 일어나면 `true`).
  - `MainActivity.onCreate` 맨 앞과 `VoiceService.onCreate`(`LogBus.init` 뒤)에서 호출 — v3.6.23 에서 덮어설치해 이미 `whisper_stt=true` 가 저장된 기기도 **최초 1회 자동으로 구글 STT 기본**으로 전환됩니다(부팅 후 서비스만 시작돼도 실행, 전환 시 `[설정] 음성인식 기본값을 구글 STT로 전환했어요 (Whisper는 설정에서 켤 수 있어요)` 로그 한 줄).
  - 그 뒤로는 플래그가 있어 다시 덮어쓰지 않습니다 — 사용자가 설정에서 Whisper 를 다시 켜면 그 값이 서비스 재시작 뒤에도 그대로 유지됩니다.
- **④ 설정 화면 문구·순서 (`activity_settings.xml`)**
  - **온라인 음성인식**을 음성 인식 카드의 **첫 항목**으로: 제목 `온라인 음성인식 (구글 · 권장)` · 부제 `빠르고 안정적이에요 (인터넷 필요)`.
  - **고정밀 Whisper**는 아래 항목으로: 제목 `고정밀 음성인식 (Whisper · 선택)` · 부제 `외래어 인식은 좋지만 무료 한도(429) 지연이 생길 수 있어요`.
  - 스위치 id(`swOnlineStt` · `swWhisperStt`)와 기존 저장·reload 로직은 그대로입니다.
- **⑤ 버전 `3.6.24-google-stt-default` / `versionCode 77`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: JVM 단위시험 11종 **ALL PASS(총 1,732,962 checks)** — `TypedQuestionTest` 1,017(v3.6.24 15부 +40 checks: 새 설치 기본값 `whisperStt=false` · `onlineStt=true` · `commandSttMode=구글` · 첫 실행 1회 플래그 저장 · v3.6.23 상태 `whisper_stt=true`/`online_stt=false` → 1회 전환 · 같은 시작·재시작(새 Context)에서 재실행 안 함 · 사용자 수동 Whisper ON 유지 · 사용자가 끈 설정 유지 · 토큰/다른 설정 유지 · AppConfig 반영) · `WhisperSttTest` 1,131(기본값 확인을 v3.6.24 로 갱신) · `VoiceDiagnosticTest` 380(앱 3.6.24-google-stt-default) · `MicLifecycleTest` 598 · `OnlineSttTest` 110 · `WakeWordGuardTest` 478 · `EndCommandTest` 298 · `SimpleGptTest` 215 · `ChimeTest` 755 · `Wake114Test` 1,602,827 · `QuietWakePolicyTest` 125,153 · 로컬 `kotlinc` 컴파일(47파일 + 스텁) 오류 0(경고 26 = v3.6.23과 동일) · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명 3cb82c26…8ae0e8) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰·S23+ 덮어쓰기 설치, v3.6.23 → v3.6.24 덮어쓰기 첫 시작 뒤 전환 로그와 실제 구글 STT 인식 체감, 설정에서 Whisper 수동 ON 뒤 재시작에도 유지, 화면 회전·생명주기.

## v3.6.23-stt-timeout-cooldown 변경 (2027-01-01 · `versionCode 76`) — Whisper 시간 초과·연결 실패 2회 연속 3분 쿨다운 · 응답음 꼬리 버림 보정 · 구글 전환 문구

> v3.6.22-whisper-cooldown(`f6639317`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. 레이아웃·리소스·매니페스트 무변경, 429 10분 쿨다운 · 빠른 첫 듣기(`FastListenPolicy` · 응답음 실제 재생 완료 뒤 Whisper 60ms/구글 100ms · 끄기 0ms 즉시 · 응답음이 우는 동안 마이크 미리 열기) · GPT 스위치 위치(v3.6.20) · 빈 입력 중단(v3.6.18) · TV 문턱 강화(v3.6.18) · URL 자동 복구·위치 전송(v3.6.17) · Whisper 힌트 보호(`isHintEcho`) · `evaluateSpeech`(꼬리·저대비 다중 판정·짧은 발화) · 1글자 `"아"` 조각 차단 · `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건) · 마이크 수명주기 그대로입니다.

- **① 문제 (실사용 로그 2027-01-01 13:02:37 서비스 재시작 · 외부 DuckDNS 주소)**
  - 429 10분 쿨다운은 정상 동작(`12:45:01` 429 → 이후 구글 STT 직행)했지만, 재시작 뒤 **외부 주소** 상태에서 `Whisper 실패(시간 초과(12000ms)) → 구글 STT로 대체` 가 세 번 연속(전송 `13:02:48`→실패 `13:02:53` · `13:03:25`→`13:03:30` · `13:03:44`→`13:03:49`) 났습니다.
  - 세 번 모두 **전송 뒤 꼭 5초** — 실제로는 `connectTimeout = min(12000, 5000) = 5000ms` 에 걸린 **연결 시간 초과**인데, v3.6.22 는 `SocketTimeoutException` 을 모두 `시간 초과(12000ms)`(응답 제한 값)로 적었습니다. 시간 초과·연결 실패는 429 쿨다운 대상이 아니라서 매 호출마다 녹음 2.3초 + 전송 대기 5초 = 7초씩 멈춘 뒤 구글 STT 로 넘어갔습니다.
  - 같은 로그의 `응답음 꼬리 800ms 버림` 은 **완료 뒤에 꼬리를 800ms 버린 것이 아니었습니다** — 응답음이 우는 동안(3번 딩동뎅 620ms) 미리 열어 둔 마이크에서 게이트가 열릴 때까지 버린 전체 시간(응답음 620 + 완료대체 여유 90 + 꼬리 여유 60 + 경계 프레임 20)이었고, 실제로는 반대로 MediaPlayer `OnCompletion` 이 시작 + 845ms 에 왔는데 완료 대체(710ms)가 먼저 '완료'로 처리해 게이트가 응답음이 아직 울리는 중에 열렸습니다(녹음이 응답음 끝보다 약 55ms 빨리 시작 → 응답음 꼬리가 녹음에 섞임).
- **② 시간 초과·연결 실패 2회 연속 → 3분 쿨다운 (`WhisperCooldownPolicy.kt` · `WhisperSttClient.kt` · `Settings.kt` · `VoiceService.kt`)**
  - 429 / rate_limited **10분 쿨다운은 그대로** 두고, **연결 실패·시간 초과**(빈 발화 · `no_speech` · 404/401/413/5xx · 빈 응답 · 토큰/주소 없음 제외)가 **연속 2회**(`NETWORK_FAILURE_THRESHOLD = 2`) 나면 **3분(180,000ms) 쿨다운**(`NETWORK_COOLDOWN_MS`)을 겁니다. 그동안 다음 "지니야" 호출부터는 Whisper 녹음·전송 없이 구글 STT 로 바로 듣습니다(v3.6.22 와 같은 경로).
  - 연속 카운터(`whisper_net_fail_streak`)와 쿨다운 사유(`whisper_cooldown_reason` = `rate_limit` / `network`)를 SharedPreferences 에 남겨 **서비스가 재시작해도 유지**합니다. **성공하거나**(또는 네트워크 실패가 아닌 결과) **설정에서 Whisper 를 끄기 → 켜기** 하면 연속 카운터 · 쿨다운 · 사유를 모두 초기화합니다.
  - 쿨다운을 건 뒤에도 카운터는 2로 남습니다 — 성공하기 전에는 한 번만 더 실패해도 다시 3분 쿨다운이라, 연결이 계속 안 될 때 5초 멈춤이 호출마다가 아니라 3분에 한 번으로 줄어듭니다. 3분이 지나면 다음 대화부터 자동으로 Whisper 를 다시 시도합니다.
  - 로그: `[인식] Whisper 실패(연결 시간 초과(5000ms)) → 구글 STT로 대체` · 1회째 `[인식] Whisper 시간 초과·연결 실패 1/2회 연속 — 한 번 더 실패하면 3분 쿨다운` · 2회째 `[인식] Whisper 시간 초과·연결 실패 2회 연속 — 3분 쿨다운 시작 · 다음 호출부터 구글 STT로 바로 듣습니다` · 쿨다운 중 `[인식] Whisper 시간 초과·연결 실패 쿨다운 중 (남은 약 3분) → 구글 STT로 바로 시작`. 429 문구(`Whisper 속도 제한(429) — 10분 쿨다운 시작 …`)는 그대로입니다.
  - `WhisperSttClient.timeoutErrorText(connected, elapsedMs, connectMs, limitMs)`: 연결이 끝나지 않았거나 응답 제한보다 250ms 이상 먼저 끝나면 **`연결 시간 초과(5000ms)`**, 연결 뒤 응답을 기다리다 걸리면 **`응답 시간 초과(12000ms)`**. 제한 값 자체(연결 5초 · 응답 12초)는 늘리지 않았습니다.
- **③ 응답음 꼬리 버림 보정 (`FastListenPolicy.kt` · `WakeChimePlayer.kt` · `VoiceService.kt`)**
  - **완료 대체가 실제 재생 경과를 따르게**: `WakeChimePlayer` 가 `OnCompletion` 이 올 때마다 재생 지연(`실제 경과 − WAV 길이`, 실측 225ms)을 기억해 완료 대체 시각 = 실제 시작 + WAV 길이 + **재생 지연** + 90ms 로 계산합니다(실측 전 기본 250ms `DEFAULT_PLAYBACK_OVERHEAD_MS` · 상한 1000ms `MAX_PLAYBACK_OVERHEAD_MS`). `OnCompletion` 이 정상으로 오면 예전처럼 먼저 도착해 달라지는 것이 없고, 콜백이 오지 않을 때만 쓰이던 대체가 응답음 도중에 끼어들지 않습니다.
  - **경계 프레임 과잉 폐기 제거**: 워밍업(20ms 프레임)에서 게이트가 열린 프레임을 통째로 버리던 것을 `boundaryKeepSamples()` 로 **게이트가 열린 뒤 부분(샘플 단위)** 만 남깁니다. 실제 폐기는 '남은 응답음 + 꼬리 여유 60ms' 로 맞춰지고(최대 20ms 덜 버림 → 첫 음절 보호), 꼬리 여유 60ms · `isHintEcho` · `evaluateSpeech` 의 `fadingTail` 차단은 그대로입니다.
  - 버린 양 로그를 정확히: `[인식] 응답음 구간 800ms 버림 (응답음 620ms 재생 포함 · 재생 끝 + 60ms 꼬리 여유 · 경계 10ms 유지) — 지금부터 Whisper 녹음 시작 · 세대=2`.
- **④ 구글 STT 전환 안내 문구 (`OnlineSttPolicy.kt` · `VoiceService.kt`)**
  - Whisper 실패로 같은 턴에서 구글 STT 로 떨어지는 동안 상태를 **`구글 인식으로 전환 중…`** 으로 보여 주고, 구글 인식이 실제로 열리면(`onReadyForSpeech`) 기존 **`마이크 준비 중…`** 로 돌아갑니다. 일반 구글 경로(처음부터 구글)는 문구가 그대로입니다.
- **⑤ 버전 `3.6.23-stt-timeout-cooldown` / `versionCode 76`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: JVM 단위시험 11종 **ALL PASS(총 1,732,922 checks)** — `WhisperSttTest` 1,131(v3.6.23 17부 126 checks: 시간 초과 문구 종류 판정 · 연결 실패/시간 초과 판정과 제외 대상 · 연속 1회 미쿨다운 → 2회 3분 쿨다운 · 성공 시 리셋 · 429 10분 유지 · `no_speech` 미카운트 · 로그 문구 · 실제 `uploadWav` 응답 시간 초과/연결 실패/연결 시간 초과 왕복 · 실사용 로그 시나리오) · `TypedQuestionTest` 977(14부 53 checks: 실제 `Settings.kt` 연속 카운터·쿨다운 사유 저장 · 새 Context 유지 · 끄기→켜기 초기화 · 다른 설정 독립) · `ChimeTest` 755(9부 62 checks: 실측 재생 지연 · 완료 대체 250/1000ms 경계 · 경계 프레임 유지 경계 · 로그 문구) · `OnlineSttTest` 110(5부 11 checks: 전환 문구) · `VoiceDiagnosticTest` 380(앱 3.6.23-stt-timeout-cooldown) · `MicLifecycleTest` 598 · `WakeWordGuardTest` 478 · `EndCommandTest` 298 · `SimpleGptTest` 215 · `Wake114Test` 1,602,827 · `QuietWakePolicyTest` 125,153 · 로컬 `kotlinc` 컴파일(47파일 + 스텁) 오류 0(경고 26 = v3.6.22와 동일) · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명 3cb82c26…8ae0e8) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰·S23+ 실설치·덮어쓰기, 외부 DuckDNS 주소에서 실제 연결 시간 초과 2회 → 3분 쿨다운 체감(단위시험은 정책 계산과 로컬 시간 초과/연결 실패 왕복만), 실제 `MediaPlayer` `OnCompletion` 지연 실측과 완료 대체, 경계 프레임 유지(최대 20ms)가 첫 음절에 주는 체감 차이, 전환 문구 표시, 화면 회전·생명주기.

## v3.6.22-whisper-cooldown 변경 (2027-01-01 · `versionCode 75`) — Whisper 429(무료 한도) 10분 쿨다운: 다음 호출부터 구글 STT 로 바로 듣기

> v3.6.21-fast-listen(`5e4864de`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. 레이아웃·리소스·매니페스트 무변경, 빠른 첫 듣기(`FastListenPolicy` · 응답음 실제 재생 완료 뒤 Whisper 60ms/구글 100ms · 끄기 0ms 즉시 · 응답음이 우는 동안 마이크 미리 열기) · GPT 스위치 위치(v3.6.20) · 빈 입력 중단(v3.6.18) · TV 문턱 강화(v3.6.18) · URL 자동 복구·위치 전송(v3.6.17) · Whisper 힌트 보호(`isHintEcho`) · `evaluateSpeech`(꼬리·저대비 다중 판정·짧은 발화) · 1글자 `"아"` 조각 차단 · `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건) · 마이크 수명주기 그대로입니다.

- **① 문제 (v3.6.20/v3.6.21)**
  - 무료 Groq Whisper(`/voice/stt`)가 **`HTTP 429 rate_limited`** 를 돌려주면 그 대화에서만 `whisperFallbackInTurn = true` 로 구글 STT 로 대체했습니다.
  - 그런데 다음 `"지니야"` 호출에서 `beginConversation()` 이 `whisperFallbackInTurn = false` 로 되돌려 → **또 Whisper 로 5~8초 녹음·업로드 → 또 429 → 그제야 구글 STT("마이크 준비 중…")**. 사용자에게는 "문장을 듣고 있어요" 상태로 5~8초 멈춘 것처럼 보였습니다.
- **② 429 10분 쿨다운 (`WhisperCooldownPolicy.kt` 신규 · `WhisperSttClient.kt` · `Settings.kt` · `VoiceService.kt`)**
  - `/voice/stt` 실패 결과에 HTTP 상태 코드(`SttResult.httpCode`)와 서버 `Retry-After`(`SttResult.retryAfterMs`)를 담습니다(`HTTP 429 rate_limited` · `groq_http_429` · `rate_limited`).
  - **429 / rate_limited 일 때만** 쿨다운: `whisperCooldownUntilMs = now + 10분(600,000ms)`. 서버가 `Retry-After`(초 또는 HTTP-date)를 주면 **1분 ~ 30분** 안으로 다듬어 씁니다. 빈 발화 · 짧은 잡음 거르기 · 시간 초과 · 연결 끊김 · 404/401/413/5xx · `no_speech` · 빈 텍스트는 쿨다운을 걸지 않습니다.
  - 쿨다운 중에는 `usesWhisperCapture()` 가 false → **첫 듣기부터** 응답음 뒤 구글 STT 로 바로 듣습니다(v3.6.21 빠른 첫 듣기 그대로: 응답음 실제 재생 완료 + 100ms, 응답음 끄기·재생 실패면 0ms). 5~8초 Whisper 시도가 사라집니다.
  - 로그 한 줄: `[인식] Whisper 속도 제한 쿨다운 중 (남은 약 N분) → 구글 STT로 바로 시작` · 429 를 받은 순간 `[인식] Whisper 속도 제한(429) — 10분 쿨다운 시작 · 다음 호출부터 구글 STT로 바로 듣습니다`.
  - 쿨다운은 SharedPreferences(`whisper_cooldown_until_ms`)에 남겨 **서비스가 빠르게 재시작해도** 곧바로 다시 429 를 받지 않습니다. 만료되면(`now >= until`) 다음 대화부터 자동으로 Whisper 재시도. **30분 넘게 남은 값은 비정상(시계 되돌림·깨진 값)으로 보고 무시**합니다.
  - 설정에서 Whisper 를 **끄면 → 다시 켜면** 쿨다운을 지워 바로 수동 재시도할 수 있습니다.
- **③ 버전 `3.6.22-whisper-cooldown` / `versionCode 75`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: JVM 단위시험 11종 **ALL PASS(총 1,732,670 checks)** — `WhisperSttTest` 1,005(v3.6.22 16부 113 checks: 429/rate_limited 판정 · 비429 미적용 · 10분 쿨다운 · Retry-After 초/HTTP-date 파싱과 1~30분 다듬기 · 실제 `uploadWav` 429+Retry-After 왕복 · 쿨다운 중 건너뛰기 · 만료 뒤 재시도 · 30분 초과 미래 값·시계 되돌림 무시 · 로그 문구) · `TypedQuestionTest` 924(13부 28 checks: 실제 `Settings.kt` 쿨다운 저장·새 Context 유지 · 끄기→켜기 해제 · clear/0/음수 · 만료·비정상 값 · 다른 설정 독립) · `VoiceDiagnosticTest` 380(앱 3.6.22-whisper-cooldown) · `ChimeTest` 693 · `MicLifecycleTest` 598 · `OnlineSttTest` 99 · `WakeWordGuardTest` 478 · `EndCommandTest` 298 · `SimpleGptTest` 215 · `Wake114Test` 1,602,827 · `QuietWakePolicyTest` 125,153 · 로컬 `kotlinc` 컴파일(47파일 + 스텁) 오류 0(경고 26 = v3.6.21과 동일) · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명 3cb82c26…8ae0e8) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰·S23+ 실설치·덮어쓰기, 실제 Groq 429 발생 시 10분 쿨다운 동작(단위시험은 정책 계산·로컬 HTTP 429 왕복만), 쿨다운 중 구글 STT 로 바로 들리는 체감, 서비스 재시작 뒤 유지, 설정 끄기→켜기 뒤 바로 Whisper 재시도, 화면 회전·생명주기.

## v3.6.21-fast-listen 변경 (2027-01-01 · `versionCode 74`) — 호출 응답음 직후 첫 질문을 바로 듣는 '빠른 첫 듣기'

> v3.6.20-gpt-label(`65b5a881`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. 레이아웃·리소스·매니페스트 무변경, Whisper 힌트 보호(`isHintEcho`) · `evaluateSpeech`(꼬리·저대비 다중 판정·짧은 발화) · 1글자 `"아"` 조각 차단 · `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건) · 마이크 수명주기 그대로입니다.

- **① 사용자 보고와 원인**
  - 사용자 보고: `"앱에서 호출하고 호출음 나오고 말하면 안되네 약간 딜레이가 있네? 그 다음질문부턴 바로 되는데?"`
  - v3.6.20은 `WakeChimePlayer.play()` 를 **부른 시각** + 응답음 길이(240/420/620ms) + 220ms(Whisper)/120ms(구글) 를 `postDelayed` 로 한 번에 기다린 뒤에야 `startListening()` 을 불렀습니다. 그 뒤에야 Whisper 스레드가 `AudioRecord` 를 만들고 `startRecording()` 을 해서, 응답음이 끝나고 **300ms 안팎**(고정 220ms + AudioRecord 생성·시작 시간) 뒤에야 첫 PCM 이 들어왔습니다. 게다가 `MediaPlayer` 재생 시작은 비동기(작업 스레드 WAV 준비 → 메인 prepare/start)라 호출 시각과 실제 재생 시각이 어긋났습니다.
  - 두 번째 질문부터는 응답음이 없어 바로 들었기 때문에 "그 다음질문부턴 바로" 되었습니다.
- **② 빠른 첫 듣기 (`FastListenPolicy.kt` 신규 · `WakeChimePlayer.kt` · `VoiceService.kt`)**
  - 기준을 '호출 시각 + 고정 지연' 에서 **실제 재생 완료 시각**(`MediaPlayer` `OnCompletionListener`)과 **실제 WAV 길이**로 바꿨습니다.
  - **Whisper 경로(기본)**: 응답음이 우는 동안 Whisper 녹음기(마이크 소유권·`AudioRecord`·`NoiseSuppressor`)를 미리 열어 두고, 실제 재생이 끝난 뒤 **60ms**(v3.6.20 220ms) 부터 PCM 을 모읍니다. 그 전에 들어오는 응답음 꼬리 프레임은 20ms씩 읽어 버리기만 하고 `QuietCommand`·`CommandEnd`·`analyzeSpeech`·Whisper 입력 어디에도 넣지 않습니다(경계 20ms 프레임 1개도 버림).
  - **구글 SpeechRecognizer 경로**: 실제 재생 완료 + **100ms**(v3.6.20 120ms) 뒤 시작.
  - **응답음 4번 끄기·재생 요청 실패**: 기다리지 않고 **즉시(0ms)** 듣습니다(v3.6.20은 끄기여도 Whisper 220ms·구글 120ms 를 기다렸습니다).
  - **지연·실패 대비**: 재생이 늦게 시작되어도 호출 시각 기준 어림 타이머로 마이크를 열지 않습니다. 완료 콜백이 오지 않으면 실제 재생 시작 + WAV 길이 + 90ms 를 완료로 보고, 재생 시작 자체가 1000ms 넘게 안 되면 재생을 취소하고 바로 듣습니다. `VoiceService` 도 최종 안전 마감을 따로 겁니다.
  - 첫 대화(`startCueThenSpeechListen`)뿐 아니라 **본문 중 호출어 재시도**(`handleWakeOnly`)와 **답변 중 중단(바지인)** 뒤 응답음에도 같은 경로를 씁니다. TTS 답변 뒤 듣기(220/120ms)와 무음 재시도는 v3.6.20 그대로입니다.
  - `WakeChimePlayer.play(context, option, volume, onComplete, onError)` — 완료 알림은 메인 스레드에서 정확히 한 번(완료 · 실패 · 시작 시간 초과 · 완료 대체). 설정 미리 듣기 호출은 그대로 컴파일됩니다.
- **③ ms 비교 (Whisper 기본 경로 · 응답음 끝 → 첫 PCM)**

| 항목 | v3.6.20 | v3.6.21-fast-listen |
|---|---|---|
| 응답음 꼬리 여유 | 220ms (고정) | **60ms** (실제 재생 완료 기준) |
| 마이크·AudioRecord 여는 시점 | 타이머가 끝난 뒤 생성·시작 | **응답음이 우는 동안 미리 열기** |
| 타이머 기준 | `play()` 호출 시각 (재생 시작 지연만큼 어긋남) | **실제 재생 완료 시각** |
| 1번 띵 · 호출 기준 마이크 열기 | 240+220 = 460ms | 완료+60ms (호출 기준 약 300ms, 재생 시작 지연은 그대로 추종) |
| 2번 딩동 | 420+220 = 640ms | 완료+60ms (약 480ms) |
| 3번 딩동뎅 | 620+220 = 840ms | 완료+60ms (약 680ms) |
| 4번 끄기 | 220ms (소리 없음에도 대기) | **0ms 즉시** |
| 구글 STT 경로 | 120ms (호출 기준) | 100ms (실제 완료 기준) |
| 재생 시작이 늦어질 때 | 타이머는 호출 시각 기준 → 어긋남 | 완료 콜백을 기다림 (어긋나지 않음) |
| 완료 콜백이 없을 때 | 없음(고정 타이머) | 실제 시작 + WAV 길이 + 90ms 를 완료로 처리, 시작 1000ms 초과 시 재생 취소 |

- **④ 버전 `3.6.21-fast-listen` / `versionCode 74`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: JVM 단위시험 11종 **ALL PASS(총 1,732,529 checks)** — `ChimeTest` 693(v3.6.21 8부 92 checks: 꼬리 여유 60/100ms · 실제 WAV 길이 · 완료 기준 시작 시각 · 완료 지연 추종 · 끄기 0ms 즉시 · 고정 지연 없음(-1) · 완료 대체(시작+길이+90ms) · 시작 감시 1000ms · 최종 안전 마감 · `FastListenGate` 경계/이른 시각 우선/시뮬레이션) · `VoiceDiagnosticTest` 380(앱 3.6.21-fast-listen) · `WhisperSttTest` 892 · `MicLifecycleTest` 598 · `OnlineSttTest` 99 · `WakeWordGuardTest` 478 · `EndCommandTest` 298 · `SimpleGptTest` 215 · `Wake114Test` 1,602,827 · `QuietWakePolicyTest` 125,153 · `TypedQuestionTest` 896 · 로컬 `kotlinc` 컴파일(MainActivity·SettingsActivity 포함 46파일 + 스텁) 오류 0(경고 26 = v3.6.20과 동일) · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명 3cb82c26…8ae0e8) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰·S23+ 실설치·덮어쓰기, 실제 스피커 응답음 직후 말할 때 첫 음절이 잡히는지·체감 딜레이, 실제 재생 완료 콜백 시점(기기·출력 경로별 지연), 워밍업 중 마이크 점유·권한, 응답음 꼬리 누출("아") 재발 여부, 바지인·호출어 재시도 응답음 경로, 화면 회전·생명주기.

## v3.6.20-gpt-label 변경 (2027-01-01 · `versionCode 73`) — `GPT` 스위치를 `음성 비서` 제목 글자 바로 옆으로 이동

> v3.6.19-gpt-header(`2b07ed7c`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. 동작(Kotlin 로직)은 무변경이고 `GPT` 스위치의 **레이아웃 위치만** 옮겼습니다. 설정 화면에는 `GPT` 카드가 없습니다(메인 한 곳에만 존재).

- **① `GPT` 스위치를 `음성 비서` 글자 바로 옆으로 (`activity_main.xml`)**
  - 사용자 요청: `"그리고 gpt스위치는 음성비서 글자 옆으로 안되는거야?"`.
  - v3.6.19에서 맨 위 헤더(`지니` … `설정`)에 있던 **`GPT` 라벨 + `SwitchCompat(swGptMain)`** 를 그대로 떼어 내어, 메인 히어로 카드 첫 줄의 **`음성 비서` 제목 바로 오른쪽**에 인라인으로 옮겼습니다. 같은 줄 오른쪽 끝에는 `대기 중` 상태 배지가 그대로 있습니다(사이에 빈 여백 `View` weight 1로 밀어 둠).
  - `음성 비서` 제목은 `wrap_content`로 바꾸고, `GPT` 라벨은 어두운 히어로 배경(`hero_jini`) 위에서 보이도록 **흰색 15sp bold**, 스위치는 밝은 색(`app:thumbTint`/`app:trackTint` → `res/color/sw_gpt_thumb.xml` · `res/color/sw_gpt_track.xml`)으로 켜짐 = 민트 트랙(`#A3F0DE`) · 꺼짐 = 흰 손잡이 · 불러오기 전 잠금(`enabled=false`) = 흐린 색으로 보이게 했습니다.
  - 설명 문구·상태줄·`다시 불러오기` 버튼 없음, id `swGptMain` 그대로, Kotlin 로직·문구 무변경. `onResume`마다 `GET /voice/ai/config` → 토글 시 `POST /voice/ai/config` → 재조회 확인 → 실패 롤백의 안전 로직도 v3.6.19 그대로입니다.
- **② 버전 `3.6.20-gpt-label` / `versionCode 73`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: JVM 단위시험 11종 **ALL PASS(총 1,732,437 checks)** — `VoiceDiagnosticTest` 380(앱 3.6.20-gpt-label) · `WhisperSttTest` 892 · `MicLifecycleTest` 598 · `OnlineSttTest` 99 · `WakeWordGuardTest` 478 · `EndCommandTest` 298 · `SimpleGptTest` 215 · `ChimeTest` 601 · `Wake114Test` 1,602,827 · `QuietWakePolicyTest` 125,153 · `TypedQuestionTest` 896 · 로컬 `kotlinc` 컴파일(MainActivity·SettingsActivity 포함 46파일 + 스텁) 오류 0 · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명 3cb82c26…8ae0e8) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰·S23+ 실설치·덮어쓰기, `음성 비서` 옆 `GPT` 라벨 + 스위치가 실제로 어떻게 보이는지(작은 화면·큰 글자 설정·세로/가로 회전), 실제 터치로 8095 적용/실패 롤백/토스트·불러오기 전 탭 시 재확인, 화면 회전·생명주기.

## v3.6.19-gpt-header 변경 (2027-01-01 · `versionCode 72`) — GPT 스위치를 메인 상단 헤더 한 줄로 옮기고 설정 화면 GPT 카드 제거

> v3.6.18-empty-stop(`29df6593`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. 빈 입력 `전송(대기)` 즉시 중단, TV 켜진 방 호출어 문턱 자동 강화, 외부 주소 자동 복구·현재 위치 같이 보내기, 음성 인식, TV 대응, 배터리 절약, `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건), Whisper 힌트 보호, 마이크 수명주기, 타이핑 답변 TTS 스위치, 기존 설정/데이터는 **무변경**입니다. 매니페스트 무변경, 레이아웃은 아래 두 파일만 바뀝니다.

- **① `GPT` 스위치를 메인 화면 상단 헤더 한 줄로 (`MainActivity.kt` · `activity_main.xml`)**
  - 사용자 요청: `"설정안 GPT사용은 삭제해야지"`, `"그리고 화면 상단 그러니까 음성비서 옆에 나오게 하라니깐 설명은 빼도 됨"`.
  - v3.6.18이 헤더 아래에 따로 넣었던 큰 카드(`GPT 사용` 스위치 + 상태줄 + 짧은 상태 문구 + `다시 불러오기` 버튼)를 통째로 없앴습니다.
  - 대신 맨 위 헤더 한 줄(`지니` … `설정`)의 `지니` 제목 바로 오른쪽에 **`GPT` 라벨 + `SwitchCompat(swGptMain)`**만 인라인으로 놓았습니다 — 설명 문구·상태줄·다시 불러오기 버튼 없이 화면을 차지하지 않습니다.
  - 동작은 안전 로직 그대로: 화면을 열 때와 돌아올 때마다 `GET /voice/ai/config`로 서버 상태를 읽고, 불러오기 전에는 토글을 저장하지 않습니다(스위치는 마지막 확인 상태로 되돌리고 짧은 토스트 + 서버 재확인 시도). 켜고 끄면 `POST /voice/ai/config` 저장 → 곧바로 다시 `GET`으로 실제 적용값 확인, 실패하면 스위치를 되돌리고 짧은 토스트(`GPT 설정 저장에 실패했어요`), 성공하면 `GPT 사용 켜짐`/`GPT 사용 꺼짐` 토스트. 적용 후 재확인이 안 되면 잠그고 `적용 후 재확인이 안 돼요` 토스트 후 다시 누르면 재확인합니다.
  - `GptConfigPolicy.kt` · `JiniClient.fetchGptConfig`/`saveGptConfig`는 그대로 유지합니다.
- **② 설정 화면의 `GPT` 카드 제거 (`activity_settings.xml` · `SettingsActivity.kt`)**
  - 설정 화면에 있던 `GPT` 카드(제목 `GPT` · `GPT 사용` 스위치 · 한 줄 설명 · 상태 `GPT: 확인 중…` · `다시 불러오기` 버튼)와 관련 상태·핸들러를 모두 제거했습니다. 이제 GPT ON/OFF는 메인 화면 상단 헤더 한 곳에만 있습니다.
  - 설정 화면의 다른 항목(음성 인식·호출어·호출 응답음·위치 전송 등)은 그대로입니다.
- **③ 버전 `3.6.19-gpt-header` / `versionCode 72`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: JVM 단위시험 11종 **ALL PASS(총 1,732,437 checks)** — `VoiceDiagnosticTest` 380(앱 3.6.19-gpt-header) · `WhisperSttTest` 892 · `MicLifecycleTest` 598 · `OnlineSttTest` 99 · `WakeWordGuardTest` 478 · `EndCommandTest` 298 · `SimpleGptTest` 215 · `ChimeTest` 601 · `Wake114Test` 1,602,827 · `QuietWakePolicyTest` 125,153 · `TypedQuestionTest` 896 · 로컬 `kotlinc` 컴파일(MainActivity·SettingsActivity 포함 46파일 + 스텁) 오류 0 · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명 3cb82c26…8ae0e8) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰·S23+ 실설치·덮어쓰기, 상단 헤더 한 줄에서 `GPT` 라벨 + 스위치가 실제로 어떻게 보이는지(작은 화면·큰 글자 설정), 실제 터치로 8095 적용/실패 롤백/토스트·불러오기 전 탭 시 재확인, 설정 화면에서 GPT 카드가 사라진 화면, 화면 회전·생명주기.

## v3.6.18-empty-stop 변경 (2027-01-01 · `versionCode 71`) — 빈 입력 `전송` = 읽기·대화 즉시 중단 후 호출어 대기 · 버튼 `전송(대기)` · TV 켜진 방 호출어 문턱 자동 강화

> v3.6.17-url-loc(`0675d9cc`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. v3.6.16 글자 전송 우선 · v3.6.17 외부 주소 자동 복구·현재 위치 같이 보내기 · 음성 인식 · TV 대응(`NoiseSuppressor` · 저대비 다중 판정 · 높은 바닥 발화 끝) · 배터리 절약 · `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건) · Whisper 힌트 보호 · 마이크 수명주기 · 타이핑 답변 TTS 스위치 · 기존 설정/데이터는 **무변경**입니다. 레이아웃은 `sendTyped` 버튼 글자 변경과 메인 상단 `GPT 사용` 카드 추가만 있고 매니페스트도 그대로입니다.

- **① 빈 입력으로 `전송`을 누르면 즉시 중단하고 호출어 대기로 (`TypedQuestion.kt` · `TypedPriorityPolicy.kt` · `VoiceService.kt`)**
  - 사용자 보고: "글자 입력하고 전송 버튼 있는데 아무것도 입력하지 않고 전송 버튼 누르면 읽기 멈춤 하고 호출대기 상태로 가는게 좋을듯".
  - 이제 입력이 비었거나 공백만일 때 **오류 안내(`질문이나 명령을 입력해 주세요.`) 대신** `TypedQuestion.stopAllToStandby()`가 실행됩니다.
  - **늦은 응답·콜백 무효화** — 질문 회차 `jobToken`을 올리고 낭독 안전 타이머(`guardTimer`)를 해제해, 이전 회차의 늦은 HTTP 응답·낭독 `onDone`·안전 타이머가 화면·낭독·미디어를 다시 건드리지 못합니다. `TypedPriorityPolicy.invalidate`로 음성 세대(`turnGen`·`requestSeq`·`whisperGen`)도 함께 올립니다.
  - **모두 정지** — 보조 Speaker의 타이핑 낭독, 서비스 Speaker 낭독, 음성 대화(말하기·듣기·생각), 바지인(`지니야`) 감시, Whisper 녹음, 구글 `SpeechRecognizer`, 호출 응답음·종료음, 실시간 오버레이·지연 듣기를 모두 멈춥니다.
  - **미디어는 정확히 1회 해제** — `VoiceService.stopAllForEmptySend(this)`가 `mediaOwner === TypedQuestion`일 때만 놓아 호출어 대기로 복귀합니다(첨부 처리 등 다른 소유자는 건드리지 않음). 이미 받은 답변은 화면에 남기고, 아직 답을 기다리는 중이면 그 대기 문구만 지웁니다.
  - **로그 한 줄** — `LogBus`: `빈 전송 → 읽기/대화 중단, 호출어 대기로 복귀`. **상태 문구** — 호출어 대기로 돌아가면 배지 `호출 대기` · `중단하고 호출어 대기 중` (호출어 대기 서비스가 꺼져 있으면 `대기` · `중단했어요 · 호출어 대기 꺼짐`, 다른 기능이 미디어를 쥐고 있으면 `대기` · `중단했어요 · 다른 작업 뒤 호출어 대기`).
  - **비어 있지 않은 입력의 전송은 완전히 그대로** — 1,500자 제한·설정 안내·`preemptForTypedQuestion`·글자 질문 우선 처리(낭독 끊고 새 질문)가 기존과 동일하게 동작합니다.
- **② `전송` 버튼 라벨 → `전송(대기)` (`MainActivity.kt` · `activity_main.xml`)**
  - `sendTyped` 버튼 글자를 `전송`에서 **`전송(대기)`**로 바꿨습니다. 버튼 위치·크기·동작은 그대로이며, 비어 있으면 중단·호출어 대기로 간다는 표시입니다.
- **③ TV 켜진 시끄러운 방에서 호출어 문턱 자동 강화 (`QuietWakePolicy.kt` · `KwsModelConfig.kt` · `SherpaKwsWakeEngine.kt`)**
  - **조용한 방(`ambient < 150`)은 100% 그대로** — 호출 감도 `soft`(작은 목소리)의 boost `2.4` · threshold `0.080`, 조용한 방 판정·게이트 수치가 변하지 않습니다.
  - 배경 5초 학습(`settled`) 뒤 **배경 RMS가 150 이상으로 3초(30프레임) 지속**되면(TV ON 등) `KeywordSpotter` 문턱을 **`0.080 → 0.125`**로 자동 강화합니다(오탐 감소). **135 이하로 5초(50프레임) 지속**되면 `0.080`으로 되돌립니다 — 135~150 사이는 히스테리시스 구간이라 오르내리지 않습니다.
  - 전환 때 KWS 로그 한 줄: `시끄러운 방(TV) 감지 — 호출어 문턱 0.080 → 0.125 …` / `조용한 방 복귀 — 호출어 문턱 0.125 → 0.080 …`. `standard` 호출 감도는 민감도 슬라이더 식 그대로입니다.
  - 새 순수 정책: `QuietWakePolicy.noisyRoomStep(noisy, settled, ambient, streak)` → `NoisyRoomState(noisy, streak, switched)`, `KwsModelConfig.thresholdForWakeSensitivity(level, sliderSensitivity, noisyRoom = false)` · `SOFT_NOISY_THRESHOLD = 0.125f`.
- **④ 메인 상단 `GPT 사용` ON/OFF 스위치 (`MainActivity.kt` · `activity_main.xml`)**
  - 메인 화면 맨 위(헤더 `지니 · 설정` 아래, 음성 비서 카드 위)에 카드 하나로 **`GPT 사용` 스위치** + 상태(`GPT: 켜짐`/`GPT: 꺼짐`) + 짧은 상태 문구 + `다시 불러오기` 버튼을 추가했습니다.
  - 설정 화면과 **똑같은 8095 `/voice/ai/config` API**(`JiniClient.fetchGptConfig` · `saveGptConfig`)와 `GptConfigPolicy.simpleUseOn` · `simplePatch` · `compareAfterSave` · `saveBlockedMessage`를 그대로 사용합니다 — 켜고 끄면 바로 저장 후 재조회로 확인, **실패하면 마지막 확인 상태로 스위치 되돌림** + 토스트, 확인 실패면 스위치 잠금 + `다시 불러오기` 표시, 불러오기 전에는 저장 차단.
  - 메인 화면 `onResume`마다 서버 상태를 다시 읽어 **설정 화면에서 바꾼 값도 메인에 반영**되고, 설정 화면도 열 때 서버에서 읽어 항상 같은 상태를 보여 줍니다.
- **⑤ 버전 `3.6.18-empty-stop` / `versionCode 71`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: `checks/TypedQuestionTest.kt`(**896 checks · 12부** — 기존 1~11부 721 유지 + v3.6.18 12부 175 checks: 빈 전송 즉시 중단·호출어 대기 복귀·로그 한 줄·서비스 꺼짐 문구 · 서비스/보조 Speaker 낭독 정지·타이머 해제 · 늦은 HTTP 응답·onDone·타이머 무시 · 음성 대화/말하기/듣기/바지인/Whisper/구글 인식/오버레이 정지 · 미디어 정확히 1회 해제·누수 0 · 비어 있지 않은 전송 유지 · 반복 빈 전송 누수 0) · `checks/QuietWakePolicyTest.kt`(**125,153 checks · 7부** — 기존 125,078 유지 + 7부 75 checks: 조용한 방(<150) soft 2.4·0.080·판정 동일, 시끄러운 방(≥150) 30프레임 뒤 0.125 강화, 135 이하 50프레임 뒤 복귀 히스테리시스, 학습 전 0.080, 경계 149.9/150.0) · `VoiceDiagnosticTest`(380, 앱 3.6.18-empty-stop) · `WhisperSttTest`(892) · `MicLifecycleTest`(598) · `OnlineSttTest`(99) · `WakeWordGuardTest`(478) · `EndCommandTest`(298) · `SimpleGptTest`(215) · `ChimeTest`(601) · `Wake114Test`(1,602,827) **ALL PASS(총 1,732,437 checks)** · 로컬 `kotlinc` 컴파일(MainActivity 포함 46파일 + 스텁) 오류 0 · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰(S10+)·S23+ 실설치·덮어쓰기, 실제 스피커로 낭독/음성 대화 중 빈 전송 시 즉시 중단·호출어 대기 복귀 체감, 실제 Whisper/구글 인식 녹음 중 빈 전송의 마이크 해제, 버튼에 `전송(대기)`가 보이는지, 실제 TV 켜진 방에서 문턱 0.125 전환·복귀와 오탐 감소 체감(실기기 라이브), 메인 상단 GPT 사용 스위치 실제 터치·8095 적용/실패 롤백·설정 화면과의 동기화, 화면 회전·생명주기. (메인 상단 GPT 스위치는 설정 화면과 같은 `GptConfigPolicy`·`JiniClient` 경로를 쓰며 `SimpleGptTest` 215 checks + 로컬 컴파일로 확인 · JVM 단위시험 11종 · 로컬 컴파일 · aapt2 · GitHub Actions 빌드 · 서명/정렬/dex 검증까지만 확인)

## v3.6.17-url-loc 변경 (2027-01-01 · `versionCode 70`) — 외부 주소에 내부(LAN) 주소가 복사되던 버그 수정 · 현재 위치 같이 보내기(`client_net` · `client_lat`/`client_lon`)

> v3.6.16-typing-priority(`1ca2a301`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. 글자 전송 우선 · 음성 인식 · TV 대응(`NoiseSuppressor` · 저대비 다중 판정 · 높은 바닥 발화 끝) · 배터리 절약 · `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건) · Whisper 힌트 보호 · 마이크 수명주기 · 타이핑 답변 TTS 스위치 · 기존 설정/데이터는 **무변경**입니다. 매니페스트는 `ACCESS_COARSE_LOCATION` **한 줄만** 추가합니다(백그라운드 위치 권한 없음).

- **① 외부 주소에 내부 주소가 복사되는 버그 수정 (`AutoUrlPolicy.kt` · `Settings.kt`)**
  - 사용자 보고: "앱 외부주소가 내부주소랑 같이 들어가 있네 다음 업데이트에 수정해줘". 원인은 `AutoUrlPolicy.resolveExternalUrl` 이 예전 `base_url` 을 외부 주소로 이어받을 때 기본값(`https://myhome8095.duckdns.org`)과 다른지만 확인했기 때문입니다. 예전 `base_url` 에 LAN 주소(`http://192.168.75.130:8095`)가 들어 있으면 그것을 **외부 주소**로 복사해 버렸습니다.
  - **`AutoUrlPolicy.isPrivateLanUrl(url)` 신규** — 호스트만 뽑아(`hostOf`: 스킴 · 사용자정보 · 포트 · 경로 제거) `192.168.x.x` · `10.x.x.x` · `172.16~31.x.x` · `127.x.x.x`(루프백) · `localhost`/`*.localhost` · `*.local` · `::1` 이면 사설 LAN 주소로 봅니다. `10.0.0.5.evil.com` · `192.168.1.1@evil.com` · 공개 도메인은 사설이 아닙니다.
  - **`resolveExternalUrl(rawExternal, rawBaseUrl)`** — 저장된 외부 주소가 사설 LAN 주소면(예전 버그로 내부 주소가 복사된 상태) **자동으로 기본 외부 주소(`https://myhome8095.duckdns.org`)로 복구**합니다. 외부 주소가 비어 있을 때 예전 `base_url` 을 이어받되, 그것도 사설 LAN 이면 이어받지 않고 기본 외부 주소로 갑니다. 정상적인 공개 HTTPS/도메인 사용자 값은 그대로 보존합니다.
  - **`Settings.kt`** — `externalUrl()` 이 위 규칙으로 읽는 즉시 복구해 설정 화면 **'외부 주소 (밖)'** 칸에 복구된 주소가 보입니다. `setExternalUrl()` · `saveUnifiedUrlSettings()` 는 사설 LAN 주소를 기본 외부 주소로 복구해 저장하고, `syncUnifiedUrl()`(설정 화면을 닫을 때)이 복구값을 `external_url` · `base_url` 에 저장해 예전 버그 상태를 자동으로 치유합니다.
- **② 현재 위치 같이 보내기 — `client_net` · 선택 `client_lat`/`client_lon` (`ClientInfoPolicy.kt` 신규 · `ClientLocation.kt` 신규 · `JiniClient.kt` · `VoiceService.kt` · `TypedQuestion.kt`)**
  - **`client_net` 은 항상** `/voice` POST 본문에 들어갑니다 — 실제로 고른 주소가 사설 LAN 이면 `"internal"`, 그 밖(외부 도메인 · 공인 주소)이면 `"external"`. 음성 질문과 글자 질문이 같은 `JiniClient.ask` 를 쓰므로 둘 다 해당합니다(예약 `/voice/schedule` 도 같은 본문).
  - **`client_lat` · `client_lon` 은 설정이 켜져 있고 위치 권한이 있을 때만** 붙습니다. `ClientLocation.lastKnownIfAllowed()` 가 `LocationManager.getLastKnownLocation` 중 가장 최근 값(30분 넘게 오래된 값은 제외)을 백그라운드 요청 스레드에서 읽습니다 — GPS 를 새로 켜거나 기다리지 않습니다(블로킹 없음). 위치는 **소수 3자리(~110m)** 로 반올림해 보내고, 값이 없거나 권한이 없으면 **키 자체를 넣지 않고 조용히 생략**하며 요청은 그대로 진행합니다.
  - **설정 스위치 `현재 위치 같이 보내기`** — 설정 화면 **'서버 주소'** 카드 아래(`swShareLocation`)에 추가, 안내 문구 **"켜면 밖에서도 내 위치 기준으로 날씨·길찾기해요"**. **기본 꺼짐**이라 앱을 켤 때 권한 창이 뜨지 않습니다. 스위치를 켤 때 위치 권한이 없으면 스위치를 잠시 되돌리고 `ACCESS_COARSE_LOCATION`(대략 위치)만 요청합니다 — 허용하면 켜짐을 저장, 거절하면 "위치 권한이 없으면 위치를 보내지 않아요." 안내와 함께 꺼짐 유지. 끄면 저장값 `false`.
  - **`ClientInfoPolicy.kt`** (Android 의존 0 · JVM 시험 가능) — `clientNet` · `shouldAttachLocation(enabled, permissionGranted)` · `roundedCoord`(범위 · NaN · 무한대 · 한쪽만 있는 경우 null) · `buildVoicePayload(text, sessionId, chosenBaseUrl, lat, lon)`.
  - **`AndroidManifest.xml`** — `ACCESS_COARSE_LOCATION` 한 줄 추가(백그라운드 위치 권한 없음).
- **③ 버전 `3.6.17-url-loc` / `versionCode 70`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: `checks/SimpleGptTest.kt`(**215 checks · 6부** — 기존 1~5부 유지 + v3.6.17 6부 92 checks: `isPrivateLanUrl` 31종 · `resolveExternalUrl` 예전 LAN `base_url` 이어받기 금지/저장된 LAN 외부 주소 자동 복구/공개 사용자 값 보존 · `client_net` internal/external · 위치 첨부 조건 · 3자리 반올림 · 범위/NaN 검사 · `/voice` payload 키·직렬화) · `checks/TypedQuestionTest.kt`(**721 checks · 11부** — 기존 679 checks 유지 + 11부 42 checks: 실제 `Settings` 위치 공유 기본 OFF·저장/유지/독립 · 실제 `Settings` 외부 주소 자동 복구(`externalUrl` · `syncUnifiedUrl` · `saveUnifiedUrlSettings` · `setExternalUrl`) · 글자 질문의 위치 전달/없으면 null) · `VoiceDiagnosticTest`(380, 앱 3.6.17-url-loc) · `WhisperSttTest`(892) · `MicLifecycleTest`(598) · `OnlineSttTest`(99) · `WakeWordGuardTest`(478) · `EndCommandTest`(298) · `ChimeTest`(601) · `Wake114Test`(1,602,827) · `QuietWakePolicyTest`(125,078) **ALL PASS(총 1,732,187 checks)** · 로컬 `kotlinc` 컴파일(MainActivity 포함 46파일 + 스텁) 오류 0 · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰(S10+)·S23+ 실설치·덮어쓰기, 설정 화면 '외부 주소 (밖)' 칸에 복구된 DuckDNS 주소가 실제로 보이는지, 실제 집 Wi-Fi 밖에서 외부 주소가 DuckDNS 로 붙는지, '현재 위치 같이 보내기' 스위치 터치와 위치 권한 창(허용/거절), 실제 폰의 마지막 위치(대략)가 서버 `/voice` 로 전달되는지와 8095 서버가 `client_net`·`client_lat`/`client_lon` 을 활용하는지(서버는 이번에 수정하지 않음), 화면 회전·생명주기. (JVM 단위시험 11종 · 로컬 컴파일 · aapt2 · GitHub Actions 빌드 · 서명/정렬/dex 검증까지만 확인)

## v3.6.16-typing-priority 변경 (2027-01-01 · `versionCode 69`) — 글자 쓰고 전송하면 진행 중인 음성 대화·낭독·듣기를 즉시 중단하고 글자 질문 우선

> v3.6.15-typing-tts(`892f038`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. 음성 인식 · TV 대응(`NoiseSuppressor` · 저대비 다중 판정 · 높은 바닥 발화 끝) · 배터리 절약 · `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건) · Whisper 힌트 보호 · 마이크 수명주기 · 타이핑 답변 TTS 설정 스위치 · 입력창(`textMultiLine`) · 기존 설정/데이터는 **무변경**입니다. 권한·서비스·매니페스트도 변경 없습니다.

- **① 글자 전송 = 음성 대화 중단 · 글자 우선 (`TypedQuestion.kt` · `VoiceService.kt` · 신규 `TypedPriorityPolicy.kt`)**
  - 이제 음성으로 듣는 중 · 지니가 생각 중 · 답을 읽는 중 · 호출어 대기 중 어느 상태에서도 입력창에 글자를 쓰고 **전송**을 누르면 진행 중인 음성 대화가 즉시 끊기고 글자 질문이 먼저 처리됩니다. (전에는 음성 대화 중에는 "음성 대화나 첨부 처리가 끝난 뒤 전송해 주세요." 로 막혔습니다.)
  - **전송 버튼**은 답변을 기다리거나 낭독 중이어도 계속 활성(`전송`)입니다. 새 글자 질문을 보내면 이전 글자 질문의 HTTP 응답·낭독·안전 타이머는 회차(`jobToken`)가 바뀌어 모두 무시되고, 새 질문이 우선합니다. (단, 빈 입력·1,500자 초과·설정 누락 검증은 이전 질문을 건드리지 않고 안내만 합니다. `말하기` 버튼은 글자 질문 처리 중 비활성 유지.)
  - **`VoiceService.preemptForTypedQuestion(owner)`** — 메인 스레드에서만 호출. 다른 기능(첨부 처리 등)이 미디어를 쥐고 있으면 아무것도 바꾸지 않고 `false`(기존 보류 안내). 비어 있거나 이미 `TypedQuestion` 소유면 새 질문이 그 점유를 그대로 이어받아(중간에 호출어 대기가 끼어들지 않음) 즉시 `preemptVoiceForTyped()` 를 실행합니다.
  - **음성 대화 중단(`preemptVoiceForTyped`)** — `TypedPriorityPolicy.invalidate` 로 `turnGen`·`requestSeq`·`whisperGen` 을 모두 올려 늦게 도착한 음성 HTTP 응답·Whisper 결과·TTS 완료 콜백·지연 듣기를 무효화하고, `conversation=false` · 바지인(`BargeInListener.stop()`) · 인식 타임아웃 · 호출어 재시도 예약 · 오버레이를 정리합니다. `destroyRecognizer()` 로 구글 `SpeechRecognizer` 를 cancel/destroy 한 뒤 소유권을 강제 해제하고 Whisper 녹음 스레드는 자기 세대를 `finally` 에서 스스로 반납하게 합니다(강제 해제·중복 해제 없음). `speaker.stopSpeaking()` · `stopEndSound()` 로 낭독·종료음을 즉시 멈추고 `wakeEngine.stop()` 으로 호출어·1.14 캡처 엔진을 내립니다. Whisper 힌트는 초기화하고 상태 배지는 `대기 · 글자 질문 처리 중…` 으로 바뀝니다.
  - **늦은 음성 응답 차단** — `askJini` 의 메인 반영 조건을 `TypedPriorityPolicy.isVoiceReplyCurrent(seq, gen, requestSeq, turnGen, running, paused, conversation)` 로 바꿔, 중단 뒤 도착한 옛 음성 응답은 화면·낭독에 반영되지 않습니다. 1.14 캡처 호스트의 `speakPrompt`/`cancelPrompt` 도 글자 질문이 미디어를 쥐었거나 대화가 끝났으면 동작하지 않습니다.
  - **이전 글자 낭독 중 새 질문** — 새 질문이 접수되면 이전 낭독 안전 타이머를 해제하고 서비스 `Speaker` 와 보조 `Speaker` 를 모두 즉시 멈추며, 이전 회차의 늦은 `onDone`·타이머는 `isTypedJobCurrent(token, jobToken)` 로 무시합니다. 이전 답변의 늦은 HTTP 응답도 새 답변을 덮지 않습니다.
  - **끝나면 정상 복귀** — 글자 답변(과 TTS 낭독)이 끝나면 `releaseMedia` 가 미디어를 정확히 1회 풀고, 서비스가 실행 중이면 호출어 대기가 평소처럼 다시 시작됩니다.
- **② `TypedPriorityPolicy.kt` (신규 · 순수 정책)** — `invalidate` · `isVoiceReplyCurrent` · `isTypedJobCurrent` · `canTakeOverMedia`. Android 의존 없이 JVM 단위시험에서 실제 파일을 그대로 컴파일해 검증합니다.
- **③ `Speaker.kt`** — `stopSpeaking()` 이 TTS 불가 시의 지연 완료(`delayedDoneTask`)도 취소하고, `stopEndSound()` 가 종료음 안전 타이머(`endFallback`)를 취소하며 이미 멈춘 종료음은 늦게 `onDone` 을 부르지 않습니다.
- **④ `MainActivity.kt`** — `renderState()` 에서 `sendTyped` 는 항상 활성·라벨 `전송`, `btnTalkNow` 는 `TypedQuestion.busy` 동안 비활성. 입력창·키보드 처리·레이아웃은 그대로입니다.
- **⑤ 버전 `3.6.16-typing-priority` / `versionCode 69`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: `checks/TypedQuestionTest.kt`(**679 checks · 10부** — 기존 9부 479 checks 전부 유지 + v3.6.16 10부 200 checks: 정책 세대/늦은 응답 거절/미디어 인수 규칙 · 음성 듣기·말하기 중 글자 전송 즉시 중단과 미디어 확보 · 늦은 음성 응답이 새 글자 답변을 덮지 않음 · 호출어 대기 중 글자 우선 · 첨부 등 다른 소유자면 음성 대화를 끊지 않고 보류 · 보조 Speaker 낭독 중 새 질문이 즉시 중단·재사용 · 이전 서비스 낭독 중 새 질문 중단과 이전 onDone/안전 타이머 무시 · 이전 낭독 타이머 시각 경과에도 새 질문 busy/release 유지 · 실제 `MicOwnership` 으로 Whisper 자기 세대 반납·구글 인식 forceRelease·바지인 반납 시 활성 0/늦은 해제 0/동시 점유 최대 1 · 연속 8회 우선 전송에도 busy·미디어 누수 0) · `VoiceDiagnosticTest`(380, 앱 3.6.16-typing-priority) · `WhisperSttTest`(892) · `MicLifecycleTest`(598) · `OnlineSttTest`(99) · `WakeWordGuardTest`(478) · `EndCommandTest`(298) · `SimpleGptTest`(123) · `ChimeTest`(601) · `Wake114Test`(1,602,827) · `QuietWakePolicyTest`(125,078) **ALL PASS(총 1,732,053 checks)** · 로컬 `kotlinc` 컴파일(MainActivity 포함 44파일 + 스텁) 오류 0 · `aapt2` 리소스 컴파일 OK · GitHub Actions `assembleDebug` · `apksigner verify`(고정 서명) · `zipalign` · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰(S10+)·S23+ 실설치·덮어쓰기, 실제 스피커로 음성 답변 낭독 중 글자 전송 시 즉시 끊김·오디오 포커스 체감, 실제 Whisper/구글 음성인식 녹음 중 전송 시 마이크 해제와 다음 호출어 대기 복귀, 실제 8095 서버로의 음성·글자 교차 질문, 화면 회전·생명주기. (JVM 단위시험 11종 · 로컬 컴파일 · aapt2 · GitHub Actions 빌드 · 서명/정렬/dex 검증까지만 확인)

## v3.6.15-typing-tts 변경 (2027-01-01 · `versionCode 68`) — 타이핑 답변 음성으로 읽기(TTS) + 설정 스위치

> v3.6.14-typing(`46bb25b`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. 음성 인식 · TV 대응(`NoiseSuppressor` · 저대비 다중 판정 · 높은 바닥 발화 끝) · 배터리 절약 · `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건) · Whisper 힌트 보호 · 마이크 수명주기 · 기존 설정/데이터는 **무변경**입니다. 권한·서비스·매니페스트도 변경 없습니다.

- **① 타이핑 답변 TTS (`TypedQuestion.kt` · `VoiceService.kt`)** — v3.6.14에서는 화면에만 표시했던 타이핑 답변을 이제 **소리로도 읽어 줍니다**(기본 켜짐).
  - 답변 문구는 음성 대화와 같은 규칙입니다 — 화면에는 `AnswerGuide.answer(q, reply)[0]`(+ `paidAnswer` 면 "GPT 유료 답변" 접두 · `reply.evidence`), **낭독은 음성 답변용 문장 `[1]`** 을 읽습니다. "GPT 유료 답변" 접두와 `[근거]` 는 화면에만 표시하고 **읽지 않습니다**. 오류 응답은 `errorSpeech`(없으면 "응답을 확인할 수 없어요.")만, 빈 답변은 "답변이 비어 있어요. 실행 여부를 확인해 주세요.", 통신 예외는 "응답을 확인하지 못했어요. 기기 상태를 확인한 뒤 다시 보내세요." 를 읽습니다. 음성용 `[1]` 이 비어 있으면 표시용 `[0]` 을 대신 읽고, 둘 다 비면 TTS 를 건너뜁니다.
  - **기존 `Speaker` 를 그대로 재사용**합니다(새 TTS 엔진 없음). 서비스가 켜져 있으면 `VoiceService.speakTyped(...)` 로 그 서비스의 `Speaker` 를 빌려 쓰고, 서비스가 꺼져 있을 때만 같은 `Speaker` 클래스의 보조 인스턴스 1개(`applicationContext`)를 만들어 재사용합니다. TTS 속도는 설정의 `TTS 속도`(`ttsRate`)를 그대로 씁니다.
  - **답변 도착 → 화면에 먼저 표시 → 낭독 → 낭독이 끝나면 풀림**: 전송 때 잡은 `VoiceService.holdMedia(this)` 점유와 `TypedQuestion.busy` 를 낭독이 끝날 때까지 유지하고, TTS 완료(`onDone`)·오류·시간 초과 때 `busy=false` · `releaseMedia(this)` · 화면 알림을 **정확히 1회** 실행합니다. 낭독 중에도 답변 글자는 바로 화면에 보입니다. 낭독 중 새 입력은 "이전 답변을 기다려 주세요." 로 거절되고 "전송"·"말하기" 버튼은 비활성화됩니다.
  - **겹침 0**: media 점유 중에는 호출어 대기가 멈추고(`holdMedia`), 음성 대화·"지금 바로 말하기" 시작(`beginConversation`)과 새 `holdMedia` 가 모두 막힙니다. TTS 완료 뒤 `releaseMedia` 가 호출어 대기를 다시 시작합니다.
  - **busy 고착 방지**: `Speaker` 콜백이 끝내 오지 않아도(예: TTS 초기화 무응답 · 낭독 중 서비스 정지로 `stopSpeaking` 이 콜백을 지운 경우) 안전 타이머 `12000ms + min(90000ms, 8000ms + 350ms×글자수)` 가 지나면 풀립니다. `speakTyped`/`Speaker.speak` 가 던지는 예외는 즉시 잡아 풀고, 늦게 오거나 중복으로 온 `onDone` 은 무시합니다.
- **② 설정 스위치 — `타이핑 답변 음성으로 읽기` (`activity_settings.xml` · `SettingsActivity.kt` · `Settings.kt`)**
  - 설정 화면 **"대화와 목소리"** 카드(TTS 속도 · 보이스 선택 아래)에 스위치 `swTypedTts` 한 줄과 짧은 안내 **"끄면 화면에만 표시"** 를 추가했습니다.
  - **기본 켜짐**(`Settings.DEFAULT_TYPED_TTS = true` · SharedPreferences `typed_tts` · `AppConfig.typedTts`). 끄면 TTS 를 한 번도 호출하지 않고 화면에만 표시하며, 예전처럼 답변이 오는 즉시 풀립니다. 설정은 전송할 때마다 새로 읽으므로 서비스 재시작 없이 바로 적용됩니다.
- **③ 버전 `3.6.15-typing-tts` / `versionCode 68`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: `checks/TypedQuestionTest.kt`(479 checks · 9부 — 빈 입력·공백 8종 · 1,500/1,501 경계 · 특수문자 11종 원문 그대로 · idle/busy 거절과 재전송 · 설정 누락 · holdMedia 차단과 소유자 동일성 · 정상/유료/근거/오류/빈 답변/예외/AnswerGuide 폴백 · 스레드 이름 JiniTyped · 메인 예약 순서 · **TTS ON 낭독문 `[1]` · 유료 접두/근거 미낭독 · 오류는 errorSpeech 만 · hold → speak → release 순서 · TTS OFF 완전 생략 · 보조 Speaker 1개 재사용 · TTS 예외 2종 · 공백 낭독문 · 안전 타이머 경계 · onDone 중복 무시 · 실제 `Settings.kt` 기본 ON·저장 유지**) · `VoiceDiagnosticTest`(380, 앱 3.6.15-typing-tts) · `WhisperSttTest`(892) · `MicLifecycleTest`(598) · `OnlineSttTest`(99) · `WakeWordGuardTest`(478) · `EndCommandTest`(298) · `SimpleGptTest`(123) · `ChimeTest`(601) · `Wake114Test`(1,602,827) · `QuietWakePolicyTest`(125,078) ALL PASS(총 1,731,853 checks) · 로컬 kotlinc 컴파일(MainActivity + UI 제외 42파일 + 스텁) 오류 0 · aapt2 리소스 컴파일 OK · GitHub Actions assembleDebug · apksigner verify(고정 서명) · zipalign · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰(S10+)·S23+ 실설치·덮어쓰기, 실제 스피커로 타이핑 답변 낭독(음량·음성·오디오 포커스/미디어 스트림), 설정 화면 스위치 실제 터치, 실제 8095 서버 응답으로 긴 답변 낭독·중단 체감, 낭독 중 서비스 정지. (JVM 단위시험 11종 · 로컬 컴파일 · aapt2 · GitHub Actions 빌드 · 서명/정렬/dex 검증까지만 확인)
- **참고**: 낭독은 기존 `Speaker` 의 한국어 TTS(미디어 스트림 · 설정의 TTS 속도)를 그대로 씁니다. 음성 답변처럼 "지니야" 로 말을 끊는 바지인은 타이핑 낭독에는 붙이지 않았습니다(media 점유 중이라 호출어 대기 자체가 멈춤). 서비스가 켜져 있으면 별도 TTS 엔진을 만들지 않고, 꺼져 있을 때만 보조 `Speaker` 1개를 만들어 둡니다.

---

## v3.6.14-typing 변경 (2027-01-01 · `versionCode 67`) — 입력창으로 질문·명령 보내기(타이핑 모드)

> v3.6.13(`b46e5ed`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 앱 이름 · 패키지 ID `com.jini.voice` · 고정 서명(`3cb82c26…8ae0e8`) 그대로라 **덮어쓰기 설치**됩니다. 음성 인식 · TV 대응(`NoiseSuppressor` · 저대비 다중 판정 · 높은 바닥 발화 끝) · 배터리 절약 · `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건) · Whisper 힌트 보호 · 마이크 수명주기 · 기존 설정/데이터는 **무변경**입니다. 권한·서비스·매니페스트도 변경 없습니다.

- **① 타이핑 입력 UI (`activity_main.xml` · `MainActivity.kt`)**
  - 첫 화면 "음성 비서" 카드 아래 · "기기 예약 관리" 버튼 위에 **입력창(`typedQuestion`) + "전송" 버튼(`sendTyped`)** 한 줄을 추가했습니다. 여러 줄 입력(최대 5줄 표시)을 지원하고, 전송이 접수되면 입력칸을 비우고 키보드를 내립니다.
  - 전송 중에는 "전송" 버튼이 "전송 중"으로 바뀌고 비활성화되며 **"말하기" 버튼도 비활성화**됩니다. 답변이 도착하면 다시 활성화됩니다.
  - 화면이 다시 만들어져도(회전·재생성) 진행 중인 전송 상태(`TypedQuestion.busy`)를 유지하고, **이미 보낸 질문을 다시 보내지 않습니다**.
- **② 새 파일 `TypedQuestion.kt` — 타이핑 질문·명령 한 곳 처리**
  - 입력은 `trim()` 후 빈 문자열이면 "질문이나 명령을 입력해 주세요.", **1,500자를 넘으면** "한 번에 1,500자까지 입력해 주세요." 로 안내합니다(앞뒤 공백은 먼저 제거). 전송 중 새 입력은 "이전 답변을 기다려 주세요." 로 거절합니다.
  - `Settings.baseUrl` · `token` 이 비어 있으면 "설정에서 서버 주소와 인증 정보를 확인해 주세요." 로 안내하고 서버를 부르지 않습니다.
  - **음성 대화 중이거나 첨부(사진·문서) 처리가 진행 중이면**(`VoiceService.holdMedia` 가 false) "음성 대화나 첨부 처리가 끝난 뒤 전송해 주세요." 로 안내합니다. 전송이 접수되면 호출어 대기를 잠시 멈추고(`holdMedia`) 답변이 오면 다시 대기로 돌려보냅니다(`releaseMedia`). 전송은 작업 스레드(`JiniTyped`)에서 `JiniClient.ask(...)` 로 **기존 음성 대화와 같은 8095 `/voice` 경로**(예약 문장은 `/voice/schedule`)를 그대로 씁니다.
  - 답변 표시는 음성 경로와 같은 규칙입니다 — `AnswerGuide.answer(q, reply)[0]` 표시, `paidAnswer` 면 "GPT 유료 답변" 접두, `reply.evidence` 붙임. 오류 응답이면 `errorSpeech`(없으면 "응답을 확인할 수 없어요.") + "기기 명령은 실행 여부를 확인한 뒤 다시 보내세요.", 빈 답변이면 "답변이 비어 있어요. 실행 여부를 확인해 주세요.", 통신 예외면 "응답을 확인하지 못했어요. 기기 상태를 확인한 뒤 다시 보내세요." 로 안내합니다. **화면 표시만 하며 음성(TTS)으로 읽어 주지는 않습니다.**
  - 결과는 `AppState.answerQuestion` · `AppState.lastReply` 에 반영되고 화면은 기존 답변 카드에 그대로 표시됩니다.
- **③ `AppState.kt`** — 기존 `update()` 안의 화면 알림 코드를 `notifyScreen()` 공개 함수로 분리(동작 동일).
- **④ 버전 `3.6.14-typing` / `versionCode 67`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: `checks/TypedQuestionTest.kt`(311 checks — 빈 입력·공백 8종 · 1,500/1,501 경계 · 특수문자 11종 원문 그대로 · idle/busy 거절과 재전송 · 설정 누락 · holdMedia 차단과 소유자 동일성 · 정상/유료/근거/오류/빈 답변/예외/AnswerGuide 폴백 · 스레드 이름 JiniTyped · 메인 예약 순서·중복 실행 없음) · `VoiceDiagnosticTest`(380, 앱 3.6.14-typing) · `WhisperSttTest`(892) · `MicLifecycleTest`(598) · `OnlineSttTest`(99) · `WakeWordGuardTest`(478) · `EndCommandTest`(298) · `SimpleGptTest`(123) · `ChimeTest`(601) · `Wake114Test`(1,602,827) · `QuietWakePolicyTest`(125,078) ALL PASS · 로컬 kotlinc 컴파일(MainActivity + UI 제외 42파일 + 스텁) 오류 0 · aapt2 리소스 컴파일 OK · GitHub Actions assembleDebug · apksigner verify(고정 서명) · zipalign · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰(S10+)·S23+ 실설치·덮어쓰기, 실제 키보드·입력창 UX(한글 IME 조합·줄바꿈·키보드 내림), 전송 중 화면 회전·전화 수신 등 실제 생명주기, 실제 8095 서버와의 타이핑 질문·예약 전송, 음성 대화 중 전송 차단 체감. (JVM 단위시험·로컬 컴파일·Android 빌드까지만 확인)
- **참고**: 입력창은 `textMultiLine` 이라 키보드의 Enter/줄바꿈 키는 **줄바꿈**으로 들어가고, 전송은 "전송" 버튼으로 합니다. 타이핑 경로는 `AnswerGuide.request()` 의 "반값→방값" 보정 없이 trim 한 원문을 서버로 보냅니다(음성 경로만 보정).

---

## v3.6.13 변경 (2026-12-31 · `versionCode 66`) — TV 켜짐 환경 · 저대비 다중 판정(P1-2) · 높은 바닥 발화 끝 판정 + NoiseSuppressor 안전 연결(P1-3)

> v3.6.12(`c7d1d4b`) 전체가 그대로 들어 있습니다. 8095/8096 서버 무변경. 호출 감도 · 작은 목소리 · 1음절 제어 · 잠금화면 · 배터리 절약 · `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건) · anti-echo(힌트 메아리 26dB · 짧은 키워드 힌트) · 마이크 단일 소유권(`MicOpenFlow` · `NativeModelGate` · `MicRecreateBudget` · `AcceptGenerationGate` · `attachRecord`/`detachRecord`) · 220ms 여유 · 고정 서명(`3cb82c26…8ae0e8`)은 **무변경**입니다. 마이크 감도와 20초 상한은 **그대로**입니다(낮추거나 줄이지 않음). 특정 테스트 낱말·시간 하드코딩 없음.

- **① P1-2 저대비 다중 판정 — `contrast < 22dB` 통째 폐기 제거 (`WhisperSttClient.kt` `classifyLowContrast` · `analyzeSpeech` · `evaluateSpeech`)**
  - `LOW_CONTRAST_MAX_DB = 22.0` 기준은 **그대로** 둡니다. 바뀐 것은 "22dB 미만 = 길이와 무관하게 버림(`longLowContrast`)" 이 아니라, 저대비 녹음을 세 갈래로 나누는 **다중 조건 판정**입니다:
    - **(a) `SHORT_BURST` 짧은 잡음 조각** (연속 < 300ms 또는 신호 ≤ 250ms) → 차단 (13:53:27 · 13:53:52 · 13:54:19 · 13:54:38 · 14:23:40 · 14:23:47 · 14:23:50)
    - **(b) `STEADY_BACKGROUND` 꾸준한 배경음(TV·주변 소음)** — 연속 발화가 900ms 미만이거나 아래 신호가 3개 미만 → 차단 (13:53:06 · 15.8dB · 연속 660ms · 14.7초)
    - **(c) `FOREGROUND_OVER_FLOOR` 배경음 위의 실제 사용자 발화** → Whisper 로 **전송** (20:51:20 · 20:51:41 · 20:52:02 — TV 켜짐 · 대비 15.9~18.9dB · 유효음성 9.4~12.4초 · 연속 1.24~1.28초)
  - 통과 조건: **연속 발화 ≥ 900ms** 이고, 6개 신호 중 **3개 이상** — ① 발화량 ≥ 6초 ② 신호(활성) 시간 ≥ 6초 ③ 발화 비율(voicedMs/전체) ≥ 0.35 ④ 시작 상승폭(onsetRiseDb) ≥ 6dB ⑤ 동적범위(peakRms / 바닥) ≥ 19dB ⑥ 연속 발화 분포(≥200ms 구간 안의 발화 ≥ 60%).
  - `analyzeSpeech` 가 원음 20ms 프레임에서 새로 재는 값: `runCount` · `organizedVoicedMs` · `onsetRiseDb`(가장 긴 연속 발화 시작 전 200ms 바닥 대비 첫 100ms 최고 RMS) · `peakToFloorDb`. `SpeechEvidence` 끝에 기본값 있는 필드로만 추가해 기존 호출부 호환.
  - 차단 사유 문구는 그대로 `저대비 잡음(대비 X dB · 연속 Y ms · 짧은 잡음/배경음)` — 로그 `사유=저대비 잡음(...)` 유지. 통과 사유는 `배경음 위 발화(대비 … · 연속 … · 유효음성 … · 맞은 신호)`.
  - 힌트 메아리(`WhisperHintPolicy.isHintEcho`)·응답음 꼬리·작은 목소리 보호는 이 판정과 별개로 그대로 동작합니다.
- **② P1-3 높은 바닥(TV·배경 소음) 발화 끝 판정 + NoiseSuppressor 안전 연결 (`CommandEnd.kt` · `VoiceService.runWhisperCapture` · `MicLifecycle.kt` `NoiseSuppressorLifecycle`)**
  - 실사고 20:48~20:54(TV 켜짐): 10회 중 7회가 20초 상한 — 사용자가 말을 멈춰도 TV 대사가 문턱(2.2×바닥)을 넘어 "무음 2초"가 시작되지 않았습니다.
  - `CommandEnd`: 바닥이 높을 때(`floor ≥ ELEVATED_FLOOR_RMS` 60 — 조용한 방 바닥은 보통 30~52, TV 켜짐 실측 82~139) **앞쪽 발화 수준(`foregroundLevelRms`)** 을 기억하고, 그 수준의 **0.5배(−6dB) 이하**로 내려온 프레임은 문턱을 넘어도 "배경으로 돌아간 것"으로 보고 quiet 로 셉니다 → 말 끝 + 2초 뒤 정상 종료(20초 상한 아님). 말이 이어지면(수준 유지) 끝나지 않습니다.
  - **조용한 방(바닥 < 60)에서는 이 규칙을 쓰지 않습니다** — 느리게·쉬면서 말하는 사람을 끊지 않습니다(기존 1.14 문턱·2초 규칙 그대로). 마이크 감도·문턱·20초 상한 무변경. 높은 바닥 판정이 쓰인 녹음은 진단 한 줄(`Whisper 종료 판정 — 높은 바닥 모드 …`)을 남깁니다.
  - **NoiseSuppressor**: `NoiseSuppressor.isAvailable()` 이 true 인 기기에서만 Whisper `AudioRecord.audioSessionId` 에 조용히 연결합니다. 연결 결과를 로그(`노이즈억제(NoiseSuppressor) 연결 …` / `미지원` / `연결 실패(생성)` / `활성 실패`)로 남기고, `create` null·예외, `enable` 실패·예외, `release` 예외 모두 삼켜 **녹음을 절대 막지 않습니다**. 해제는 stop/release 경로에서 정확히 한 번(`finally`), `audioRecord.release()` **전에** 수행합니다(`NoiseSuppressorLifecycle` 순수 정책으로 JVM 시험).
  - 한계(문서·보고에 명시): 한 마이크 + 표준 `NoiseSuppressor` 로 **다른 스피커(TV)의 말소리를 완전히 분리하지 못합니다**. 화자 구분(등록 사용자 vs TV 화자)은 이번 버전에 넣지 않았고 별도 검토 메모로만 정리했습니다.
- **③ 버전 `3.6.13` / `versionCode 66`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: `checks/WhisperSttTest.kt`(892 checks = 801 + 15부 91 — TV 켜짐 실사고 3턴 통과 · 연속 900/899 경계 · 신호 2개뿐 차단 · 14:23:40~50 · 13:53:06 차단 유지 · 합성 PCM TV 대사 조각 차단 · 합성 PCM TV 바닥 위 발화 통과(시작 상승·연속 분포·runCount) · 작은 목소리 4종·1음절 3종 보존 · CommandEnd 높은 바닥 종료/연속 말 20초/중간 쉼/약한 TV 소리/조용한 방 쉼) · `checks/MicLifecycleTest.kt`(598 checks = 374 + 5부 224 — NoiseSuppressor 미지원·정상 연결·중복 attach·세션 없음·create null/예외·enable false/예외·release 예외·100회 반복) · `VoiceDiagnosticTest`(380) · OnlineSttTest(99) · WakeWordGuardTest(478) · EndCommandTest(298) · SimpleGptTest(123) · ChimeTest(601) · Wake114Test(1,602,827) · QuietWakePolicyTest(125,078) ALL PASS · GitHub Actions assembleDebug · apksigner verify(고정 서명) · zipalign · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰(S10+)·S23+ 실설치·덮어쓰기, 실제 TV 켜진 방에서 대화 끝 2초 종료 실측, 기기별 `NoiseSuppressor` 연결·효과 차이, TV 대사와 사용자 음성이 비슷한 크기일 때의 한계. (JVM 정책·합성 PCM 시험과 Android 빌드까지만 확인)

---

## v3.6.12 변경 (2026-12-31 · `versionCode 65`) — 독립 교차검증 P1 5건 + P2 최소 수정

> v3.6.11(`7e5c404`) 전체가 그대로 들어 있습니다. 호출 감도 · 작은 목소리 본문 인식 · 저대비 잡음 차단 · anti-echo · 배터리 절약 · `MediaPlayer` `.wav` 호출음(`ToneGenerator`/`AudioTrack` 0건) · 220ms 여유 · 잠금화면 · 고정 서명(`3cb82c26…8ae0e8`)은 **무변경**입니다. 특정 테스트 낱말을 예외 목록에 하드코딩하지 않았습니다.

- **① P1-1 마이크 소유권 누수 제거 (`MicLifecycle.kt` `MicOpenFlow` · `SherpaKwsWakeEngine.kt` · `SherpaWakeEngine.kt` · `BargeInListener.kt`)**
  - `MicOpenFlow.open`: `mic.acquire` 성공 **직후** `bindLease` 로 그 세대에 소유권을 저장하고, AudioRecord **생성자 예외** · 생성 실패(null) · 시작 실패 · 시작 예외 · 도중 취소 어느 경로에서도 `releaseAll`(stop→release→소유권 반납, 멱등)을 **정확히 한 번** 부릅니다.
  - BargeInListener 도 소유권을 얻은 즉시 세대와 함께 저장합니다.
- **② P1-2 오프라인 1.14 캡처 중 BargeIn 회귀 해결 (`SherpaKwsWakeEngine.runCaptureConversation` · `awaitCaptureCommand(timeout, mySession)`)**
  - 본문 캡처가 끝나면(`captureCommand` `mic.stop()` 완료) **그 자리에서 AudioRecord 를 stop+release 하고 소유권을 반납**합니다 — v3.6.11 은 stop 만 하고 KWS 소유권을 쥔 채 기다려 답변 낭독 중 BargeIn 이 800ms 뒤 실패했습니다.
  - 다음 문장 캡처 요청이 오면 그때 `openOwned` 로 **소유권을 다시 얻어 새 AudioRecord 로** 엽니다(기존 객체를 되살리거나 소유권만 강제로 풀지 않음). `awaitCaptureCommand` 는 세대(session)를 확인해 이전 세대가 새 세대 요청을 먹지 않습니다.
  - 인식 완료 → 답변 낭독 · BargeIn 감시(mic 해제) → 다음 본문 인식(재획득) 순서로 소유권이 인계됩니다. 온라인 Whisper · Google STT · 오프라인 직접 캡처 · 온라인 실패→오프라인 전환 4경로 시험.
- **③ P1-3 반복 마이크 장애 재생성 횟수 제한 우회 차단 (`MicInputHealth` · `MicRecoveryPolicy` · `MicRecreateBudget`)**
  - 정상 입력이 **`HEALTHY_RESET_MS`(10초) 연속**으로 이어져야만 장애 카운터(재연결 시도·dead object 횟수)를 초기화합니다 — `peak=1` 한 프레임으로 0 이 되던 우회 제거(`ERROR_DEAD_OBJECT ↔ peak=1` 반복 → 재생성 5회에서 `GIVE_UP`).
  - **시간창 상한**: 10분(`RECREATE_WINDOW_MS`) 안에 전체 재생성 **10회**(`RECREATE_WINDOW_MAX`). `MicRecreateBudget` 을 `VoiceService` 가 하나 만들어 모든 호출어 엔진에 넘겨 **서비스 자동 재시작(새 엔진 세션)** 으로 늘어난 `attempts=0` 도 우회하지 못하게 합니다.
  - 자유 받아쓰기(`SherpaWakeEngine`)의 입력 0 재연결도 같은 기준(정상 10초 연속 뒤 초기화 + 공유 예산)으로 맞췄습니다.
- **④ P1-4 작업 스레드 종료와 네이티브 자원 해제 경쟁 제거 (`NativeModelGate` · `BargeInListener` · 두 엔진)**
  - `NativeModelGate`: 살아 있는 작업 스레드를 추적해 `release()`/`retire()`(스포터 교체) 의 네이티브 모델 해제를 **마지막 스레드가 종료할 때**로 미룹니다(메인 스레드 join 없음 · 장시간 차단 금지).
  - `stop()` 은 스레드가 실제로 끝났을 때만 `thread` 를 비워 `release()` 가 살아 있는 스레드를 추적할 수 있게 했습니다.
  - `BargeInListener`: 세대별 `record/spotter/lease` — `stop()` join(600ms) 안에 스레드가 안 끝나면 메인 스레드에서 네이티브 객체를 풀지 않고 그 스레드가 자기 세대만 정리합니다. 모델 초기화(600ms+) 중 `stop()` 이 와도 중지·세대를 확인한 뒤 시작합니다. 이전 세대의 늦은 정리가 새 세대를 풀지 않습니다.
- **⑤ P1-5 Whisper 힌트 고유명사 과잉 삭제 수정 (`WhisperHintPolicy.kt`)**
  - `dedupeKeywords` · `buildKeywordHint`: 부분 포함(`k.contains(n)` / `n.contains(k)`) 삭제를 없애고 **정확히 동일한 낱말의 반복만** 제거합니다 — `부산 부산역 호텔` · `강남 강남구청역` · `전주 전주비빔밥` · `오류동 맛집` · `검색대 맛집` · `서울 서울역 롯데리아` · `Tokyo tokyo tower` 등 서로 다른 고유명사·복합명사·지역명·음식명·상호명·외국어 보존. 주제 낱말을 품은 다른 고유명사(`부산역`·`강남구청역`·`해운대역`)도 주제 낱말로 줄이지 않습니다.
  - `isNoiseHintWord`: `검색`·`오류` 같은 어절 **부분 포함** 폐기 — 낱말 전체가 실패 낱말이거나, 실패 응답 문장 구조(`isFailureReply`)이거나, `실패했어` 처럼 실패 어간+서술형 끝맺음일 때만 실패 낱말. 실패 차단은 `ReplyStatus` 구조화 상태 + 응답 문장 구조 기준 그대로. v3.6.10/11 정책(≤32 / ≤40 / 26dB / place_hint 비결합) 보존.
- **⑥ P2 최소 반영**
  1. 정상 입력 복귀 시 `afterConversationReturn` 해제(`MicRecoveryPolicy.shouldClearAfterConversation`).
  2. `isClientSilenced` 장기 무음 시 진단 라벨 명확화(`silencedStateLabel`: 감시 → 지속 → 장기 무음 — 재생성 금지).
  3. `AudioRecordingCallback` 은 목록의 첫 설정이 아니라 **내 AudioRecord 의 `activeRecordingConfiguration`**(세션 id 비교) 기준으로 확인.
  4. `SpeechRecognizer` 는 `cancel/destroy` **완료 후** 소유권 해제.
  5. 700ms 호출 수락 대기 만료 후 지연 실행 세대 검증(`AcceptGenerationGate`).
  6. `MicOwnership.attachRecord/detachRecord` 로 **실제 녹음 객체 수명주기**(동시 살아 있는 객체 최대 수 · 소유권 없는 등록 0)를 게이트 규약과 따로 추적.
- **⑦ 버전 `3.6.12` / `versionCode 65`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: `checks/MicLifecycleTest.kt`(374 checks = v3.6.11 146 + v3.6.12 228 — MicOpenFlow 생성자 예외 · DEAD_OBJECT↔peak=1 교차 반복 · 정상 10초 연속 초기화 · 시간창 10회 상한 · 재시작 공유 예산 · 장시간 0/30분 유지/재발 · 시스템 무음 장기 · NativeModelGate 650ms 지연 중 종료 · retire 보류/해제 · attach 수명주기 · 수락 세대 게이트 · 4경로 인계 · 120회 반복 · 모드 빠른 전환) · `checks/WhisperSttTest.kt`(801 checks = 675 + 14부 126 — 고유명사 보존 · 정확 반복만 제거 · 실패 낱말 낱말 단위/문장 구조/상태 · 정상 검색어 비삭제) · `VoiceDiagnosticTest`(380) · OnlineSttTest(99) · WakeWordGuardTest(478) · EndCommandTest(298) · SimpleGptTest(123) · ChimeTest(601) · Wake114Test(1,602,827) · QuietWakePolicyTest(125,078) ALL PASS · GitHub Actions assembleDebug · apksigner verify(고정 서명) · zipalign · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰(S10+)·S23+ 실설치·덮어쓰기, 실제 마이크로 오프라인 1.14 대화 중 "지니야" 끼어들기 실측, 실제 다른 앱 마이크 점유·시스템 무음 해제 시 동작, 실제 서버 `place_hint` 값으로 고유명사 보존 체감. (JVM 정책 시험과 Android 빌드까지만 확인)

---

## v3.6.11 변경 (2026-12-31 · `versionCode 64`) — 마이크 수명주기·복구 안정화 & Whisper 힌트 정리

> v3.6.10-anti-echo(`f8cefc7`) 전체가 그대로 들어 있습니다. anti-echo 환각 루프 차단(13.4dB/220ms · 14.1dB/160ms · 15.1dB/100ms · 반복 잡음 자동 종료/힌트 초기화) · `MediaPlayer` + `.wav` 호출음(`ToneGenerator`/`AudioTrack` 0건) · Whisper VAD · 220ms 여유 · 호출/본문 감도 · 배터리 절약 · 잠금/화면 꺼짐 호출 · 바지인 · 종료 명령 · 자동 URL 전환 · `WhisperHintPolicy` 실패 차단 · `VoiceDiagnostic` 카카오/채택 AI 진단 은 **무변경**입니다.
> 실사고(2026-12-31 14:20:28 ~ 14:21:05): 대화 종료 직후 KWS 호출 대기로 돌아가는데 약 35초 동안 PCM 피크 0 이었습니다(자동 재연결 3회: 기존 3초 → 10초 → 15초 + 300ms). 원인: SherpaKwsWakeEngine 워커 `finally` 가 공유 필드 `record` 를 다시 읽어 **이전 세대 워커가 새 세대의 AudioRecord 를 대신 stop/release** 할 수 있었고, stop 후 join 뒤 곧바로 새 AudioRecord 를 열어 release 완료 전에 겹쳤으며, Whisper 녹음은 업로드가 끝날 때까지 AudioRecord 를 쥐고 있었습니다.

- **① P1 마이크 소유권 상태 기계 (`MicLifecycle.kt` 신규 · Android 의존 0)**
  - `MicOwnership`: 한 시점에 마이크 소유자는 **최대 1명**(동시 점유 0). 소유자·세대(generation)가 맞는 `release` 만 유효해 이전 세대의 늦은 해제가 새 세대를 풀지 못합니다. `markStopped`(AudioRecord.stop 완료)와 `release`(release 완료)를 분리해 next 경로는 **stop+release 완료 뒤**에만 들어옵니다. 작업 스레드는 `acquire`(대기), 메인 스레드는 `tryAcquire`(절대 대기 안 함)만 씁니다.
  - 적용 경로: **호출어 대기(KWS)** · **Whisper 녹음** · **바지인 감시** · **구글 SpeechRecognizer** · 1.14 오프라인 캡처(KWS 엔진 내부). `VoiceService` 가 게이트 하나(`micOwnership`)를 공유해 모든 엔진에 넘깁니다.
  - 각 엔진 워커는 이 세대만의 `myAr`/`myLease` 로 `stop → release → 소유권 해제` 를 합니다(공유 `record` 를 finally 에서 다시 읽지 않음). 1.14 캡처 복귀 때의 `stop → 400ms → startRecording → 곧바로 종료` 중복 재시작을 제거했습니다.
  - **Whisper 원음이 메모리에 확보되면 네트워크 업로드(최대 12초) 전에 AudioRecord 를 즉시 stop/release + 소유권 해제**합니다.
  - `stop()` 의 join 을 800ms → 150ms 로 줄이고(메인 스레드 차단 금지), 모델 해제(`release()`) 때만 스레드를 더 기다립니다. 새 세대는 소유권 게이트에서 이전 세대 release 를 기다립니다(작업 스레드 · 최대 3초).
- **② P1 입력 0 원인 분류·복구 (`MicRecoveryPolicy` · `MicInputHealth` · `SherpaKwsWakeEngine.kt` · `VoiceService.kt`)**
  - **완전 PCM 0(피크 0)** 과 **조용한 환경(피크>0)** 을 구분합니다 — 조용한 방의 바닥 잡음은 재연결하지 않습니다.
  - `AudioRecord.read()` **ERROR_DEAD_OBJECT(-6)** → 객체를 즉시 재생성(세대 갱신 · 재시도 예산 안에서).
  - API 29+ `AudioRecordingConfiguration.isClientSilenced()` — 시스템이 명시적으로 무음을 처리하면 **재생성하지 않고 회복만 감시**(무한 재생성 금지 · 5초 간격 로그).
  - **대화 종료 직후 KWS 복귀 실패에 한해** 초기 재연결 대기를 **1차 1초 → 2차 2초 → 3차 4초**로 단축하고, 이후에는 기존 장기 정책(3초 → 10초 → 15초 … · 최대 5회)을 그대로 씁니다(평소에는 기존 3/10/15초 그대로).
  - 진단 로그(토큰·원음 없음): 소유자·세대·활성 녹음 수·최대 동시·`PCM피크`·연속 0 시간·`getRecordingState()`·`isClientSilenced()`·`getRoutedDevice()`(id·type)·재연결 사유/성공 여부·`AudioRecordingCallback`(다른 앱 녹음 수·내 무음·내 입력 소스).
- **③ P1 Whisper 힌트 중복·불필요 키워드 정리 (`WhisperHintPolicy.kt`)**
  - v3.6.10 정책 보존: 일반 키워드 **≤32자** · `place_hint` **≤40자** · 힌트 메아리 26dB.
  - `dedupeKeywords`: 같은 낱말·부분 포함 반복 제거(순서 유지 · 공백/문장부호/대소문자 무시). 사용자 키워드·서버 키워드·`place_hint`(객체·문자열) 모두에 적용합니다.
  - `pickPlaceHintFromJson`: `query` 안에 이미 있는 도시·지역·음식·목적은 앞에 다시 붙이지 않고, 합친 뒤 반복을 제거합니다.
  - `onReply`: `place_hint` 와 서버 키워드를 합치지 않습니다(하나만). 실패 문구·실패 낱말(`검색`·`결과`·`없어요`·`실패` 등)은 서버 힌트·place_hint·키워드 어디에도 들어가지 않고, 실패 응답·실패 문구 사용자 발화는 기존 정상 힌트를 덮어쓰지 않습니다.
- **④ 버전 `3.6.11` / `versionCode 64`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION). 고정 서명 키(`3cb82c26…8ae0e8`) 그대로라 덮어쓰기 설치됩니다.
- **검증**: `checks/MicLifecycleTest.kt`(146 checks 신규 — 소유권 상태 기계 · 동시 점유 0 · 세대 분리 · stop/release 선행 · 멀티스레드 경쟁 · ERROR_DEAD_OBJECT 재생성 · isClientSilenced 무한 재생성 금지 · 대화 직후 1/2/4초 · 14:20:28 사고 재현) · `checks/WhisperSttTest.kt`(675 checks = 626 + 13부 49 — 힌트 중복 제거 · 실패/오인식 미유입) · `VoiceDiagnosticTest`(380) · OnlineSttTest(99) · WakeWordGuardTest(478) · EndCommandTest(298) · SimpleGptTest(123) · ChimeTest(601) · Wake114Test(1,602,827) · QuietWakePolicyTest(125,078) ALL PASS · GitHub Actions assembleDebug · apksigner verify · zipalign · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.
- **미검증(실기기)**: 보조폰(S10+)·S23+ 실설치·덮어쓰기, 실제 마이크에서의 14:20:28 형 복귀 실측(합성·정책 시험 기준), 실제 다른 앱의 마이크 점유·시스템 무음 처리 시 동작, 제조사 무음 정책 차이.

---

## v3.6.10-anti-echo 변경 (2026-12-31 · `versionCode 63`) — Whisper 힌트 메아리·환각 루프 차단 (긴 AI 문장 힌트 → 짧은 키워드 · 저대비 잡음 전송 차단 · 힌트 복창 드롭)

> v3.6.9-final(`5790fa1`) 전체가 그대로 들어 있습니다. MediaPlayer + 캐시 WAV 호출음(240/420/620ms · 20ms 무음 간격 · `ToneGenerator`/`AudioTrack` 0건) · `AnswerGuide` 무지시문 · Whisper(Groq `whisper-large-v3-turbo`) · Whisper 여유 +220ms · Whisper VAD 무음 꼬리 차단(`analyzeSpeech` · `evaluateSpeech`) · 힌트 문맥 오염 방지(`WhisperHintState`) · 실패 응답 힌트 차단(`ReplyStatus` · `place_hint`) · 진단 표시 정확성 · `no_speech` 무음 판정 · 구글 STT → 오프라인 1.14 대체 · 1.14 호출어 KWS · `StandbyGate` 절전 · 바지인(0.120/2.0) · `CommandEnd` 무음 2초 · `WakeWordGuard` · `EndCommandMatcher` · GPT 사용 스위치 · 설정 '고정밀 음성인식 (Whisper, 권장)' 은 **무변경**입니다.
> 실사고(2026-12-31 13:53:06 ~ 13:54:39): "눈 예보" 답변(54자)이 힌트로 들어간 뒤, **200ms 저대비 잡음**(대비 18.6~20.0dB · 연속 140~160ms) 5턴이 Whisper 로 올라가 **"눈을 감고"** 로 환각됐고, 13:54:38 에는 AI 답변 100자 문장("눈을 감고 편안한 자세를 유지하며 방금 안내한 근육 이완법을 바로 시작해 보세요. …")을 Whisper 가 **토씨 하나 안 틀리고 그대로 복창**했습니다. 같은 시간 실제 발화 6턴은 대비 31.0~37.2dB 였습니다.

- **① Whisper 힌트를 "긴 AI 문장"이 아닌 "짧은 키워드"로 (`WhisperHintPolicy.kt`)**
  - 일반 대화에서 AI 답변 문장을 `whisperHint` 에 그대로 넣지 않습니다. 지니 답변에서는 지역·주제 낱말만 취합니다.
  - 서버 `place_hint`(확정 검색 조건, 예: "치앙마이 싼티탐 맛집")는 그대로 쓰되 **≤40자**(`PLACE_HINT_MAX_CHARS`).
  - 일반 대화는 사용자 발화의 지역·주제어·내용어만 **≤32자**(`KEYWORD_HINT_MAX_CHARS` · 최대 5낱말 · `buildKeywordHint`). 조사·서술형 어미·요청 어구·지시어는 뺍니다(예: "치앙마이 싼티탐 맛집 알려줘" → `치앙마이 싼티탐 맛집`). 뽑을 것이 없으면 빈 힌트(`""`, 힌트 없이 전송)로 교체해 이전 힌트도 지웁니다.
  - 서버 `stt_hint`·`hint`·`context_hint` 문자열은 **짧은 키워드(≤32자 · 문장부호/서술형 끝맺음 없음)** 일 때만 씁니다. 문장형·긴 문장(예: 94자 AI 답변)은 버립니다.
  - 힌트 원문은 로그에 남기지 않습니다(`Whisper 힌트 교체 · 사유 · N자`).
- **② Whisper 힌트 메아리(환각) 차단 (`WhisperHintPolicy.isHintEcho` · `VoiceService.kt`)**
  - Whisper 결과가 보낸 힌트의 **부분 문자열**이거나 공백·구두점 제거 후 **정규화 일치율 ≥ 0.6**(`ECHO_MATCH_RATIO`)이고, 동시에 **대비 < 26dB**(`ECHO_CONTRAST_DB`) 또는 신호 ≤ 300ms 이면 환각으로 드롭합니다.
  - 드롭 시 `[대화] 힌트 메아리 의심 — 다시 들을게요` 로그를 남기고 무음 재청취(`handleSilence`)로 돌아갑니다 — 그 문장을 지니에게 보내지 않습니다.
  - **대비 ≥ 26dB 인 정상 발화는 절대 드롭하지 않습니다.**
- **③ 저대비 주변 잡음 전송 차단 보강 (`WhisperSttClient.kt`)**
  - 기존 보호 조건(켜 · 꺼 · 네 · 응 · 예 · 아니 · 종료 · 그만 · 지니야 · 불 꺼 · 사무실 보조등 켜 11종 · 작은 목소리 한 음절(RMS 175) · 초기 200ms 한 음절 · 꼬리 모양 · 3프레임/300ms 규칙 · 220ms 여유 · 250ms 여백)은 그대로 유지합니다.
  - `isLowContrastNoise`: 대비 < 22dB(`LOW_CONTRAST_MAX_DB`) 인 저대비 잡음은 **짧든 길든** Whisper 로 보내지 않습니다.
    - 짧은 저대비 잡음: 대비 < 22dB && 연속 < 300ms — 13:53:27(15.0dB · 연속 160ms) · 13:53:52(19.2dB · 200ms) · 13:54:19(18.6dB · 200ms) · 13:54:38(20.0dB · 200ms)
    - 아주 짧은 저대비 잡음: 신호 ≤ 250ms && 대비 < 21dB
    - 긴 저대비 배경 잡음: 13:53:06(15.8dB · 14.7초 · 연속 660ms · 40/147프레임) — 길이와 무관하게 대비 < 22dB 이면 차단
  - 차단 사유 로그: `Whisper 전송 생략 · 사유=저대비 잡음(대비 15.8dB · 연속 660ms) · … → 올리지 않고 다시 듣기`.
  - 실제 발화 6턴(31.0~37.2dB) · 보호 발화 11종 · 조용한 방 작은 목소리(배경 대비 24dB 이상)는 그대로 통과합니다. 대비 22dB 경계(22.0 통과 · 21.99 차단)로 시험합니다.
  - ※ 대비 22dB 미만은 저대비 잡음으로 봅니다 — 기존 시험 ⑭(배경 60 · 음성 240 = 대비 12dB)는 차단으로 바뀌고, 조용한 방 배경 40 · 음성 700(대비 24dB) 통과로 검증합니다.
- **④ 버전 `3.6.10-anti-echo` / `versionCode 63`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION). 고정 서명 키(`3cb82c26…8ae0e8`) 그대로라 덮어쓰기 설치됩니다.
- **검증**: `checks/WhisperSttTest.kt`(626 checks — 12부 v3.6.10 신규: 환각 5턴 전부 차단 · 실제 발화 6턴(31~37dB) 통과 · 보호 발화 11종 통과 · 긴 AI 답변이 힌트로 안 들어감 · place_hint 정상 유지 · 힌트 메아리 판정) · `checks/VoiceDiagnosticTest.kt`(380 checks) · 나머지 7개 시험 ALL PASS · GitHub Actions assembleDebug · apksigner verify · zipalign · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.

---

## v3.6.9-final 변경 (2026-12-31 · `versionCode 62`) — Whisper 힌트 실패 차단 강화 · 진단 표시 정확성 (카카오 로컬 "구버전 서버" 오표시 수정 · 최종 채택 AI)

> v3.6.8-context-vad(`0ae50c3`) 전체가 그대로 들어 있습니다. MediaPlayer + 캐시 WAV 호출음(240/420/620ms · 20ms 무음 간격 · `ToneGenerator`/`AudioTrack` 0줄) · `AnswerGuide` 무지시문 · Whisper(Groq `whisper-large-v3-turbo`) · Whisper 여유 +220ms · Whisper VAD 무음 꼬리 차단 · Whisper 힌트 문맥 오염 방지 · `no_speech` 무음 판정 · 구글 STT → 오프라인 1.14 대체 · 1.14 호출어 KWS·`StandbyGate` 절전 · 바지인(0.120/2.0) · `CommandEnd` 무음 2초 · 쉼표 보존 · `WakeWordGuard` · `EndCommandMatcher`(단독 "꺼" 기본 종료 유지) · 통합 `서버 주소` · `GPT 사용` 스위치 · 설정 '고정밀 음성인식 (Whisper, 권장)' 은 **무변경**입니다.
> 실사고(2026-12-31 13:15:45): "못 갔다 맛집 찾아줘" → "치앙마이 싼티탐 무카타 맛집 찾아 줘" → 검색·모델 호출은 성공했지만 사실 검증에서 요약이 전부 차단되어 **"검색 자료는 받았지만 요약하지 못했어요."** 가 정상 응답으로 오판되어 기존 힌트(99자)가 51자로 교체됐습니다. 같은 시각 13:16:30 "서울 강남 맛집 알려줘." 카카오 로컬 정상 응답(약 0.5초 · HOTFIX8.5)에 **`[상세 진단] 미지원 (구버전 서버 — HOTFIX7 이상 필요)`** 로 오표시됐고, 13:16:08 Gemini 502 → Groq 성공 응답의 진단 AI 표시가 실제 채택(Tavily + Groq)과 달랐습니다.

- **① P1 Whisper 힌트 실패 차단 강화 (`WhisperHintPolicy.kt` · `JiniClient.kt` · `VoiceService.kt`)**
  - 실패 응답 문구 추가 차단: "검색 자료는 받았지만 요약하지 못했어요." · "검색 결과가 없어요." · "검색 결과를 찾지 못했어요." · "새로 확인된 다른 곳은 없어요(없었어요)." · "정보를 확인하지 못했어요." · "다시 말씀해 주세요." · "연결에 실패했어요." · "응답 시간이 초과됐어요." · 일시적 서버 오류 · 인식 실패/무음 · 의미 불명확("잘 못 알아들었어요" · 확인 질문).
  - 서버 구조화 상태(`ReplyStatus`) 우선 활용 — 있을 때만 쓰고 없으면 기존 API 100% 호환: `quality` · `evidence_fallback` · `no_new_place` · `no_evidence` · `error` · `route` · `place_hint`(객체/문자열). 최상위 · `g1` · `diagnostic` · `meta` · `status` 어디에 있어도 읽습니다.
  - `evidence_fallback` 자체는 실패가 아닙니다 — "검색 자료는 받았지만 요약하지 못했어요." 실패 문구면 **유지(KEPT)**, 검증된 최소 업체 답변("싼티탐에서 검색 자료로 확인되는 무카타 식당은 두 곳이에요 … 확인되지 않았어요.")이면 정상 **교체(REPLACED · 사유 `검증된 최소 답변`)** 로 구분합니다.
  - 요약이 실패해도 서버 `place_hint`(확정 검색 조건: country · city · district · cuisine · purpose · query)가 오면 실패 문구 없이 그 조건만 **교체**(사유 `서버 place_hint 조건 유지`) — 예: 치앙마이 싼티탐 무카타 맛집. `place_hint` 없이 실패 문구만 오면 직전 정상 힌트를 유지하고, 실패 응답에서는 임의 문자열 `stt_hint` 를 쓰지 않습니다.
  - `no_new_place` · `no_evidence` · `error`(`clarify_place85` · `search_failed` …) · `quality`(clarify/error/sources_only …) → 유지(KEPT).
  - 명시적 국내/해외 지역 전환은 교체(`새 주제·지역 전환`), 대화 종료/새 대화/세션 리셋 응답(`free_only` 포함)은 초기화(RESET), 민감정보·토큰 제거 · ≤160자 유지.
- **② P2 진단 표시 정확성 + 카카오 로컬 "구버전 서버" 오표시 수정 (`VoiceDiagnostic.kt` · `JiniClient.kt`)**
  - 상세 AI 진단 데이터가 없다는 이유만으로 구버전 서버로 판단하지 않습니다 — `responseKind` 로 응답 경로를 구분합니다.
    - 카카오 로컬: `[상세 진단] 카카오 로컬 검색` · `[응답 경로] smart_router` · `[AI 모델] 미사용` · `[응답 시간] 0.5초`(측정값이 있을 때만).
    - 일반 기기제어 · 예약 응답 · 일반 로컬 응답도 같은 블록(AI 미사용)으로 구분하고, 로컬 응답의 `error` 는 `[응답 경로]` 줄에 붙입니다.
    - AI 위임 응답에 상세 키가 없으면 "상세 진단 정보 없음 (서버 버전 미확인)" 또는 확인된 서버 버전을 표시합니다.
  - 실제 서버 버전이 확인되면 그 버전을 우선 표시(예: `8095 R11 / HOTFIX8.5`). 구버전 서버 경고 `미지원 (구버전 서버 — HOTFIX7 이상 필요)` 는 HOTFIX 숫자가 7 미만임이 **실제로 확인됐을 때만** 남깁니다.
  - 최종 채택 AI 표시 신설 `[진단 채택]` — `adopted_model` · `final_model` · `adopted_ai` · `final_ai` · `adopted_provider` · `final_provider` → `quality=evidence_fallback` 등이면 "검색 근거 기반 최소 답변" → `diagnostic.service`("Tavily + Groq") → `synthesis_provider`(+성공한 검색 서비스) → `ai_attempts` 파생(성공한 비검색 모델이 정확히 하나일 때) 순. Gemini 502 → Groq 성공이면 **`최종 채택 AI: Tavily + Groq · 대체 사유: gemini 실패(failed_http_502)`**. 마지막 호출·병렬 완료 순서를 채택으로 단정하지 않습니다.
  - 로컬 응답의 빈 레거시 3줄(`[문맥] 참조 가능 0쌍 · 처리= · AI= · 검증=`)은 더 이상 남기지 않습니다(레거시 필드가 있는 AI 응답에서만 유지).
  - 응답 시간은 `JiniClient` 가 잰 왕복 시간(ms)을 "0.5초" 형식으로 표기 — 측정값이 없으면 줄 자체를 만들지 않습니다.
- **③ 버전 `3.6.9-final` / `versionCode 62`** — `app/build.gradle.kts` · `VoiceDiagnostic.kt`(APP_VERSION).
- **검증**: `checks/WhisperSttTest.kt`(512 checks — 11부 v3.6.9) · `checks/VoiceDiagnosticTest.kt`(380 checks — 9부 v3.6.9) · 기존 9개 단위시험 전부 ALL PASS · GitHub Actions assembleDebug · apksigner verify(고정 서명 `3cb82c26…8ae0e8`) · zipalign · dex `ToneGenerator`/`AudioTrack`/`TONE_PROP_BEEP`/`MODE_STATIC` 0건.

---

## v3.6.8-context-vad 변경 (2026-12-31 · `versionCode 61`) — Whisper 힌트 문맥 오염 방지 · 무음 꼬리 전송 차단 · 진단 로그 강화

> v3.6.7-chime-fix(`4ed0e6f`) 전체가 그대로 들어 있습니다. MediaPlayer + 캐시 WAV 호출음(240/420/620ms · 20ms 무음 간격 · `ToneGenerator`/`AudioTrack` 0줄) · `AnswerGuide` 무지시문 · Whisper(Groq `whisper-large-v3-turbo`) · Whisper 여유 +220ms · `no_speech` 무음 판정 · 구글 STT → 오프라인 1.14 대체 · 1.14 호출어 KWS·`StandbyGate` 절전 · 바지인(0.120/2.0) · `CommandEnd` 무음 2초 · 쉼표 보존 · `WakeWordGuard` · `EndCommandMatcher`(단독 "꺼" 기본 종료 유지) · 통합 `서버 주소` · `GPT 사용` 스위치 · 설정 '고정밀 음성인식 (Whisper, 권장)' 은 **무변경**입니다.
> 실사고(2026-12-31 12:40): "치앙마이 싼티탐 맛집 알려줘" → 정상 검색 → "문과 따마 집으로 찾아줘" → **"검색 결과가 없어요."** → 오인식 문장과 실패 응답이 직전 정상 힌트("치앙마이 싼티탐 맛집")를 덮어써 이후 Whisper 인식이 계속 오염됐습니다. 같은 시각 `Whisper 녹음 2100ms · 신호 0ms · 발화 1/21프레임 · 1.8초 (55 KB)` 조각을 그대로 올려 Whisper 가 "아" 로 받아썼습니다.

- **① Whisper 힌트 문맥 오염 방지 (신규 `WhisperHintPolicy.kt` · `VoiceService.kt` · `JiniClient.kt`)**
  - 마지막 '정상 검색/대화 힌트'만 `WhisperHintState` 에 따로 보관합니다. 직전 발화·답변을 무조건 합치던 v3.6.7 동작을 대체합니다.
  - 검색 실패 응답(`검색 결과가 없어요` · `찾을 수 없어요` · `잘 못 들었` · `오류` · `시간 초과` 등) · 통신 오류(`reply.error`) · 잘린 인식/군말(`아` · `음 음` · 자모) · 의미 불명확 발화는 정상 힌트를 **덮어쓰지 않고 그대로 유지**(KEPT).
  - 정상 응답이면 새 힌트로 **교체**(REPLACED) — 새 주제·명시적 국내/해외 지역 전환도 이 경로이며 사유를 `새 주제·지역 전환` 으로 남깁니다.
  - 세션 리셋 응답(`질문을 처음부터 다시 말씀해 주세요.`) → **초기화**. 대화 종료(`finishConversation`) · 새 대화(`beginConversation`) · 정지 · 일시 중지 · 서비스 종료에서 **초기화**(RESET) — 이전 검색 힌트가 다음 새 대화로 유입되지 않습니다.
  - 서버 `/voice` 응답의 선택 필드 `stt_hint` · `hint` · `context_hint` 가 있으면 정상 응답일 때만 그 값을 힌트로 씁니다. 없으면 기존과 100% 동일하게 동작합니다.
  - 힌트 정리(`sanitizeHint`): 링크 · 메일 · 전화번호 · `Bearer`/JWT/`sk-`/긴 영숫자 토큰 모양 · 민감 낱말(토큰 · 비밀번호 · 인증키 · 계좌번호 등) 이후를 지우고 **≤160자**로 자릅니다.
  - 힌트는 Whisper `?hint=` 보조 자료로만 쓰이며 사용자 발화를 바꾸지 않습니다. 로그에는 힌트 원문 없이 `Whisper 힌트 교체/유지/초기화 · 사유 · N자` 만 남깁니다.
- **② Whisper 무음 꼬리 전송 차단 (`WhisperSttClient.kt` · `VoiceService.kt`)**
  - 예전 `hasEnoughSpeech` 마지막 예외(`다듬은 오디오 ≥ 500ms`)를 제거 — 앞뒤 여백을 포함한 전체 WAV 길이로 판단하지 않습니다.
  - 새 `analyzeSpeech(pcm, ambient)` 가 원음 20ms 프레임에서 **여백 제외 유효 음성 길이 · 가장 긴 연속 구간 · 발화 RMS · 배경 대비(dB) · 꼬리 모양(10ms 하위 프레임의 어택/단조 감쇠)** 을 잽니다. 바닥·문턱은 `trimSilencePcm16` 과 같은 식(`max(100, 바닥×2.2)`), **음성 수집·문턱·220ms 여유·250ms 여백은 그대로**입니다.
  - `evaluateSpeech(voicedFrames, activeMs, trimmedBytes, evidence)`:
    - `voicedFrames == 0` → 차단 유지.
    - `voicedFrames ≥ 3 && activeMs ≥ 300ms` → 길이와 무관하게 정상 통과(기존 유지).
    - 짧은 발화는 **유효 음성 ≥ 80ms · 연속 구간 ≥ 80ms · 발화 RMS ≥ 100 · 배경 대비 ≥ 6dB** 를 모두 만족해야 통과. 첫 200ms(`CommandEnd.SOUND_SKIP_SAMPLES`) 안에서 시작해 어택 없이 단조 감소하는 꼬리 모양이면 **호출 응답음·TTS 꼬리 의심**으로 차단 — 어택이 있는 초기 200ms 실제 한 음절은 보호합니다.
  - 실사고 재현(합성 PCM 2100ms · 꼬리 100ms + 흩어진 20ms 미세 잡음 2개 → 1.77초 · 55 KB): `발화 1/21프레임 · 신호 0ms` 그대로지만 이제 **전송 차단**. 350/570/600ms+ WAV 모두 차단. 떨어진 순간 잡음 2개(여백으로 길어진 1.17초)도 연속 20ms → 차단. 기침 60ms · 순간 충격음 20ms · 숨소리 · TV 배경음(발화 0프레임) · TTS 잔향 차단.
  - 정상 보호: `켜` · `꺼` · `네` · `응` · `예` · `아니` · `종료` · `그만` · `지니야` · `불 꺼` · `사무실 보조등 켜` 11종 전부 통과 · 작은 목소리 한 음절(RMS 175) 통과 · 녹음 시작 직후(초기 200ms) 실제 한 음절 통과 · 평소 목소리 장문 통과.
  - 무음 전송 생략 시 기존 `handleSilence` 다시 듣기(최대 2회 뒤 대화 종료) 그대로 — 무한 반복 없음.
- **③ 진단 로그 보강 (`formatRecordLog` · `formatRejectLog` · `formatSendLog`)**
  - 녹음 종료 로그에 전체 녹음 시간 · `activeMs` · `발화 N/M프레임` · **연속(ms)** · **유효음성(ms)** · **무음제거후(ms)** · 배경 RMS · 대비 dB 를 추가.
  - 차단 로그: `Whisper 전송 생략 · 사유=… · 발화 N/M프레임 · 신호 …ms · 녹음 …ms · 연속 …ms · 유효음성 …ms · 무음제거후 …ms (… KB) → 올리지 않고 다시 듣기`.
  - 전송 로그: `Whisper 전송 · …ms (… KB) · 사유=… · 힌트 N자`. 원음 저장 · 토큰 · API 키 · 힌트 원문은 로그에 넣지 않습니다.
- **④ 버전 3.6.8-context-vad / versionCode 61** — `app/build.gradle.kts` · `VoiceDiagnostic.APP_VERSION`. 고정 서명 키(`3cb82c26…8ae0e8`) 그대로라 덮어쓰기 설치됩니다.

검증: `checks/WhisperSttTest.kt`(403 checks — 7부 evaluateSpeech 경계 · 8부 WhisperHintState(실사고 미오염/지역 전환/세션 리셋/종료 초기화/서버 선택 필드/민감정보 제거) · 9부 진단 로그 · 10부 합성 PCM → analyzeSpeech → trimSilencePcm16 → WAV → evaluateSpeech 실제 경로) · `OnlineSttTest`(99) · `WakeWordGuardTest`(478) · `EndCommandTest`(298) · `SimpleGptTest`(123) · `ChimeTest`(601) · `VoiceDiagnosticTest`(269) · `Wake114Test`(1,602,827) · `QuietWakePolicyTest`(125,078) ALL PASS.

---

## v3.6.7-chime-fix 변경 (2026-12-31 · `versionCode 60`) — 호출 응답음 재생을 MediaPlayer + 캐시 WAV 로 교체 (1번 띵 · 2번 딩동 · 3번 딩동뎅이 실제로 서로 다른 소리)

> v3.6.6-chime-2x(`51b2444`) 전체가 그대로 들어 있습니다. `AnswerGuide` 무지시문(질문 원문만 전송) · Whisper(Groq `whisper-large-v3-turbo`) · `hasEnoughSpeech` · Whisper 여유 +220ms · `no_speech` 무음 판정 · 구글 STT → 오프라인 1.14 대체 · 1.14 호출어 KWS·`StandbyGate` 절전 · 바지인(0.120/2.0) · `CommandEnd` 무음 2초 · 쉼표 보존 · `WakeWordGuard` · `EndCommandMatcher` · 통합 `서버 주소` · `GPT 사용` 스위치 · 설정 '고정밀 음성인식 (Whisper, 권장)' 은 **무변경**입니다.
> 주인님 신고: **“호출음 1 2 3 소리가 똑같은데.. 라벨만 바꿨네...ㅋㅋㅋ 이걸 그냥”**
> 원인: `WakeChime.kt` 는 세 가지 벨을 서로 다르게 합성했지만, `WakeChimePlayer.kt` 의 `AudioTrack(MODE_STATIC)` 재생이 기기에서 실패하면 아무 기록 없이 `ToneGenerator(TONE_PROP_BEEP, 120ms)` 하나로 떨어졌습니다 → **1번·2번·3번이 모두 똑같은 120ms 삐 소리**.

- **① 재생기를 MediaPlayer + WAV 로 교체 (`WakeChimePlayer.kt`)** — 설정의 종료음 미리 듣기(`previewEndSound`)가 이 폰에서 잘 도는 바로 그 재생 엔진(MediaPlayer)과 같은 방식입니다.
  - 합성한 소리를 `context.cacheDir/jini_chime_<option>_<volume>.wav` 에 표준 44바이트 RIFF/WAVE(16-bit LE 모노 · 44100Hz)로 저장하고, `MediaPlayer.setAudioAttributes(USAGE_MEDIA · CONTENT_TYPE_SONIFICATION)` + `setDataSource(경로)` + `prepare()` + `start()` 로 재생합니다. 같은 이름·같은 크기의 WAV 가 이미 있으면 다시 합성하지 않고 재사용합니다.
  - **`AudioTrack(MODE_STATIC)` · `ToneGenerator(TONE_PROP_BEEP)` 대체를 완전히 삭제** — 세 선택지가 같은 삐 소리로 떨어지는 일이 없습니다.
  - 재생에 성공하면 로그 한 줄: `[응답음] 재생 · 2번 딩동 · 420ms · 볼륨 100 · MediaPlayer`. 실패하면 `WakeChimePlayer: fail <opt> <err>` logcat + `[응답음] 재생 실패 · <라벨> · <err>` 앱 로그 + 설정 미리 듣기에서는 토스트로 드러납니다(조용히 삼키지 않음).
- **② 세 소리가 길이·간격까지 분명히 다르게 (`WakeChime.kt`)** — 세 선택지 파형은 v3.6.6 과 같은 음높이(E6 / G5→E5 / C5→E5→G5)를 쓰되, 길이를 넓히고 음 사이에 **20ms 완전 무음**을 두어 세 소리가 귀에도 분명히 다릅니다:
  - **`1번 띵`** (`ding`) — E6 1318.5Hz 단음 벨, **240ms**
  - **`2번 딩동`** (`dingdong` · 기본) — G5 784Hz(0~190ms) → 20ms 무음 → E5 659.25Hz(210~420ms), **420ms**
  - **`3번 딩동뎅`** (`dingdongdeng`) — C5 523.25Hz(0~175ms) → 20ms 무음 → E5 659.25Hz(195~370ms) → 20ms 무음 → G5 784Hz(390~620ms), **620ms**
  - **`4번 끄기`** (`off`) — 소리 없음, **0ms** (WAV 도 만들지 않음)
  - 새 공개 함수: `WakeChime.toWavBytes(option, volume)` (표준 RIFF/WAVE 바이트) · `WakeChime.cacheFileName(option, volume)` (`jini_chime_<option>_<volume>.wav`) · `WakeChime.wavBytesFor(option)`.
  - **2배 볼륨 유지**: `FULL_VOLUME_PEAK = 0.92 FS` · tanh 소프트 리미터 · 볼륨 20~100(기본 **100**, 저장된 80 도 구동 1.08). 실측(볼륨 80): 최대 진폭 31,397 · RMS 띵 13,180 / 딩동 13,842 / 딩동뎅 13,872 (v3.6.5 딩동 6,960 · 띵띵 5,327 대비 **1.89~2.60배**). 볼륨 100: 최대 진폭 32,499(99.2% FS · ±32767 클리핑 0샘플) · RMS 13,936~14,662.
  - 예전 저장값 이전(`beep` → `ding`, `tingting` → `dingdong`) 은 그대로.
- **③ 설정 화면 (`SettingsActivity.kt`)** — 라디오 버튼을 고르면 **그 즉시 한 번 들려줍니다**(첫 화면 복원 때는 재생 안 함 · `4번 끄기`는 정지만). 미리 듣기 버튼은 저장값이 아니라 **지금 체크된 라디오 버튼**과 **지금 볼륨 슬라이더 위치**를 직접 읽어 재생하고, 실패하면 토스트로 알립니다.
- **④ 마이크 열기 지연 (`OnlineSttPolicy.kt`)** — 새 길이에 맞춰 자동 계산: 구글 STT = 응답음 길이 + 120ms (**띵 360 · 딩동 540 · 딩동뎅 740 · 끄기 120ms**), Whisper = 응답음 길이 + 220ms (**띵 460 · 딩동 640 · 딩동뎅 840 · 끄기 220ms**).
- **⑤ 버전 3.6.7-chime-fix / versionCode 60** — `app/build.gradle.kts` · `VoiceDiagnostic.APP_VERSION`. 고정 서명 키(`3cb82c26…8ae0e8`) 그대로라 덮어쓰기 설치됩니다.

검증: `checks/ChimeTest.kt`(601 checks — 길이 240/420/620ms · 20ms 완전 무음 간격 · 음 구조 · 마이크 지연 · 2배 볼륨 · **WAV 44바이트 머리/44100Hz/16-bit LE 모노/data 크기 = pcm.size×2/본문 일치/클리핑 0/1·2·3번 SHA-256 서로 다름/캐시 파일 이름 서로 다름/JDK AudioSystem 파싱**) · `WhisperSttTest`(235) · `OnlineSttTest`(99) · `Wake114Test`(1,602,827) · `EndCommandTest`(298) · `SimpleGptTest`(123) · `VoiceDiagnosticTest`(269) · `WakeWordGuardTest`(478) · `QuietWakePolicyTest`(125,078) ALL PASS.

## v3.6.6-chime-2x 변경 (2026-12-31 · `versionCode 59`) — 호출 응답음 새 PCM 벨(1번 띵 · 2번 딩동 · 3번 딩동뎅 · 4번 끄기) · 소리 2배

> v3.6.5-clean-prompt(`24c2d9b`) 전체가 그대로 들어 있습니다. `AnswerGuide` 무지시문(질문 원문만 전송) · Whisper(Groq `whisper-large-v3-turbo`) · `hasEnoughSpeech` · Whisper 여유 +220ms · `no_speech` 무음 판정 · 구글 STT → 오프라인 1.14 대체 · 1.14 호출어 KWS·`StandbyGate` 절전 · 바지인(0.120/2.0) · `CommandEnd` 무음 2초 · 쉼표 보존 · `WakeWordGuard` · `EndCommandMatcher` · 통합 `서버 주소` · `GPT 사용` 스위치 · 설정 '고정밀 음성인식 (Whisper, 권장)' 은 **무변경**입니다.
> 주인님 요청: “호출 인식하면 신호음 이상함 / 소리는 지금보다 2배 키우고 / 1번 띵 2번 딩동 3번 딩동뎅 4번 끄기 / 이렇게 나오게 잘 수정해줘”

- **① 새 PCM 벨 합성기 (`WakeChime.kt`)** — 삐 소리·낡은 2연타를 버리고 깨끗하고 따뜻한 벨 3종으로 교체. 설정 화면 순서·이름 그대로:
  - **`1번 띵`** (`ding`) — E6 1318.5Hz 밝은 단음 벨, **220ms**
  - **`2번 딩동`** (`dingdong` · 기본) — G5 784Hz → E5 659.25Hz 따뜻한 2음, **340ms**
  - **`3번 딩동뎅`** (`dingdongdeng`) — C5 523.25Hz → E5 659.25Hz → G5 784Hz 경쾌한 3음, **460ms**
  - **`4번 끄기`** (`off`) — 소리 없음, **0ms**
  - 파형: 16-bit 모노 PCM 44100Hz · 사인 + 2배음(0.18) + 3배음(0.04) · 4ms 어택 · 지수 벨 감쇠 τ=120ms · 18ms 코사인 꼬리 페이드(마지막 샘플 정확히 0) → **클릭·팝 없음**.
  - **2배 볼륨**: `FULL_VOLUME_PEAK = 0.92 FS` 위에 **tanh 소프트 리미터** — 볼륨 20~100(기본 **100**) → 구동 이득 20=0.45 … 80=1.08 … 100=1.16. **기존에 저장된 볼륨 80 도 구동 1.08 로 바로 큰 소리**. 실측(같은 볼륨 80): 최대 진폭 31,397(95.8% FS · v3.6.5 23,592=72% FS) · RMS 띵 13,684 / 딩동 12,837 / 딩동뎅 12,681 (v3.6.5 딩동 6,960 · 띵띵 5,327 대비 **1.82~2.57배**). 볼륨 100: 최대 진폭 32,499(99.2% FS · ±32767 하드 클리핑 0샘플) · RMS 13,453~14,468.
  - **예전 저장값 이전**: `"beep"` → `"ding"`(1번 띵), `"tingting"` → `"dingdong"`(2번 딩동). `Settings.wakeChime()` 이 읽을 때 새 키로 1회 이전해 저장합니다.
- **② 재생기 (`WakeChimePlayer.kt`)** — 모든 선택지가 같은 PCM 합성기 `AudioTrack`(USAGE_MEDIA · CONTENT_TYPE_SONIFICATION · MODE_STATIC · 44100Hz 모노)으로 재생. `USAGE_MEDIA` 는 TTS 와 같은 미디어 스트림이라 지니 목소리와 같은 스피커 볼륨으로 울립니다. `ToneGenerator(TONE_PROP_BEEP)` 는 **AudioTrack 초기화·재생이 실패했을 때만** 쓰는 최후의 대체(120ms)로만 남겼습니다. 설정의 **미리 듣기**도 같은 재생기를 써서 미리 듣기 = 호출 때 소리.
- **③ 설정 화면 (`Settings.kt` · `SettingsActivity.kt` · `activity_settings.xml`)** — 라디오 버튼 `1번 띵` · `2번 딩동` · `3번 딩동뎅` · `4번 끄기` 순서, 기본 볼륨 100, 볼륨 슬라이더 20~100, 미리 듣기. `4번 끄기`에서 미리 듣기를 누르면 안내 토스트.
- **④ 마이크 열기 지연 (`OnlineSttPolicy.kt`)** — 응답음이 마이크에 섞이지 않게 정확한 길이로 계산: 구글 STT = 응답음 길이 + 120ms (**띵 340 · 딩동 460 · 딩동뎅 580 · 끄기 120ms**), Whisper = 응답음 길이 + 220ms (**띵 440 · 딩동 560 · 딩동뎅 680 · 끄기 220ms**).
- **⑤ 버전 3.6.6-chime-2x / versionCode 59** — `app/build.gradle.kts` · `VoiceDiagnostic.APP_VERSION`. 고정 서명 키(`3cb82c26…8ae0e8`) 그대로라 덮어쓰기 설치됩니다.

검증: `checks/ChimeTest.kt` 전면 갱신(387 checks — 옵션 순서·문구·이전·길이·샘플 수·파형 품질·tanh 리미터·음 구조·마이크 지연·2배 볼륨) · `OnlineSttTest`(99) · `WhisperSttTest`(235) · `Wake114Test`(1,602,827) · `EndCommandTest`(298) · `SimpleGptTest`(123) · `VoiceDiagnosticTest`(269) · `WakeWordGuardTest`(478) · `QuietWakePolicyTest`(125,078) ALL PASS.

## v3.6.5-clean-prompt 변경 (2026-12-31 · `versionCode 58`) — 앱 지시문 완전 제거 (질문 원문만 전송)

> v3.6.4-whisper-fix(`96ffe9d`) 전체가 그대로 들어 있습니다. Whisper(Groq `whisper-large-v3-turbo`) · `hasEnoughSpeech` 응답음 꼬리/무음 차단 · Whisper 여유 +220ms · `no_speech` 무음 판정 · 구글 STT → 오프라인 1.14 대체 · 1.14 호출어 KWS·`StandbyGate` 절전 · 바지인(0.120/2.0) · `CommandEnd` 무음 2초 · 쉼표 보존 · `WakeWordGuard` · `EndCommandMatcher` · 통합 `서버 주소` · `GPT 사용` 스위치 · 호출 응답음 4종·볼륨·미리 듣기는 **무변경**입니다.

실사고(2026-12-31 v3.6.4 라이브 로그 `11:08:26` · `11:10:29` · `11:11:04` · `11:11:22`):
- **`AnswerGuide.java` 가 사용자 질문 문자열 끝에 `"\n핵심 답부터 친근한 해요체로 1~2문장만 짧게 답해 주세요. 필요한 수치와 단위는 정확히 쓰고, 표·링크·이모지와 군더더기는 빼세요."` 를 그대로 붙여 보냈습니다.**
- 그래서 `[보정 질문]` · `[진단 STT]` · `[검색 요청]` 이 모두 `왜 알림음 안 들려 핵심 답부터 친근한 해요체로 1~2문장만 짧게 답해 주세요...` 처럼 오염됐고, `치앙마이 싼티탐 맛집` 검색 요청에도 같은 문구가 끼어들었습니다.
- 서버 8096(HOTFIX8.2/8.3) 은 1~2문장 음성 말투 규칙을 `system` 지시로 이미 갖고 있으므로, 앱은 질문에 어떤 지시문도 붙이면 안 됩니다.

- **① `AnswerGuide.request(raw)` = `question(raw)` 그대로 반환** — `STYLE` 과 `총 예상 비용과 기준…` 1줄 규칙, 구조화 `stay()` 6박7일 지시문까지 **모든 덧붙이는 지시문 제거**. 남는 것은 `반값 → 방값` 오타 보정(`question`)뿐이고 매칭될 때만 바뀝니다.
- **② `AnswerGuide.mediaRequest(s)` = `s` 그대로 반환** — 사진·문서 질문에도 지시문을 붙이지 않습니다.
- **③ `answer(raw, reply)` 표시·음성 정리와 `KoreanSpeech` 쉼표 보존은 그대로** — 구조화 계산(`stay()`) 응답이 실제로 `숙박 하한 N원…` 형식으로 오면 예전처럼 요약합니다.
- **④ 버전 3.6.5-clean-prompt / versionCode 58** — `app/build.gradle.kts` · `VoiceDiagnostic.APP_VERSION`. 고정 서명 키(`3cb82c26…8ae0e8`) 그대로라 덮어쓰기 설치됩니다.

## v3.6.4-whisper-fix 변경 (2026-12-31 · `versionCode 57`) — 첫 호출 "아" 헛인식 제거 · 무음 환각 차단

> v3.6.3-whisper(`afe6015`) 전체가 그대로 들어 있습니다. Whisper(Groq `whisper-large-v3-turbo`), 문맥 힌트, 구글 STT → 오프라인 1.14 대체, 1.14 호출어 KWS·`StandbyGate` 절전, 바지인(0.120/2.0), `CommandEnd` 무음 2초, `AnswerGuide` 1~2문장, 쉼표 보존, `WakeWordGuard`, `EndCommandMatcher`, 통합 `서버 주소`, `GPT 사용` 스위치, 호출 응답음 4종·볼륨·미리 듣기는 **무변경**입니다.

실사고(2026-12-31 v3.6.3 라이브 로그 `10:38:40 ~ 10:40:16`):
- Groq Whisper 자체는 훌륭했습니다 — `318~486ms`, `"사무실 보조등 켜져 있으면 꺼줘."` · `"사무실 보조등 꺼."` · `"방금 끈 거 켜줘."` · `"종료."` 100% 정확.
- 그런데 **호출 응답음(띵띵) 직후에만 3번 연속**(`10:38:43` · `10:38:59` · `10:39:17`) `Whisper 녹음 종료 · 무음 2초 · 2100ms · 신호 0ms · 발화 1/21프레임` → **`0.3초 (10 KB)`** 조각을 그대로 Whisper 로 올려 `"아"` 로 받아썼고, `"너무 짧은 인식('아') — 다시 들을게요"` TTS 로 매 첫 차례를 날렸습니다.
- `10:41:23`에는 **아무 말도 안 했는데** `"오븐 비공자"` 라는 무음 환각이 올라와 엉뚱한 답변이 나갔습니다.

- **① 업로드 전 '진짜 말소리' 검사 (`WhisperSttClient.hasEnoughSpeech`)** — 녹음이 끝나면 `voicedFrames · activeMs · 다듬은 WAV 크기` 로 먼저 판단합니다.
  - 통과: `발화 프레임 ≥ 3`(300ms) **그리고** `신호 ≥ 300ms` — 실제 발화(`"종료"` 5/28프레임 · 500ms · 31 KB, `"사무실 보조등 꺼."` 16/42프레임 · 1600ms · 77 KB)는 항상 통과.
  - 짧은 말 보호: 그보다 짧아도 다듬은 오디오가 **500ms 이상**이면 통과 — `"꺼"` · `"켜"` · `"응"` 같은 한 음절(1프레임 + 앞뒤 250ms 여백 = 600ms ≈ 19 KB)은 그대로 인식됩니다.
  - 탈락: 응답음 꼬리 `1/21프레임 · 신호 0ms · 0.3초(10 KB)`(오디오 311ms) · 맨 앞 2프레임 꼬리(200+250=450ms) · 발화 프레임 0 — **Whisper 로 올리지 않고** `[인식] Whisper 전송 생략 · 짧은 소리(...) → 올리지 않고 다시 듣기` 로그만 남기고 조용히 `handleSilence`(가짜 "아" 말풍선 0 · Groq 호출 0 · "너무 짧은 인식" TTS 0).
- **② Whisper 경로 여유 +220ms (`OnlineSttPolicy.whisperMicOpenDelayMs` · `VoiceService.micOpenDelayFor`)** — 호출 응답음(띵띵 210ms → 210+220=430ms) · 답변 TTS 완료 뒤 · 호출어 단독 재청취 · 바지인 재청취 · 1글자 조각 안내 TTS 뒤 모두 Whisper 경로에서는 **+220ms** 뒤에 마이크를 엽니다(구글 STT 경로는 v3.6.2 그대로 +120ms). 응답음·TTS 꼬리가 애초에 녹음에 잡히지 않게 합니다. 시작 로그: `Whisper 음성인식 준비 — 응답음=띵띵 (경쾌한 2음) · 볼륨=80 · 재생=true · 시작음 210ms + 여유 220ms 뒤 마이크를 엽니다`.
- **③ 무음·환각 응답은 조용히 다시 듣기 (`SttResult.noSpeech` · `parseSttResponse` · `VoiceService.runWhisperCapture`)** — 서버 `/voice/stt` 가 `{"ok": true, "text": "", "no_speech": true, ...}` 또는 빈 `text` 를 돌려주면 오류도 발화도 아니므로 `[인식] Whisper 무음 판정 (no_speech · groq · XXXms) → 다시 듣기` 를 남기고 `handleSilence` 로 다시 듣습니다. **절대 `askJini` 로 보내지 않습니다.** `handleHeard` 도 빈 텍스트를 거부합니다.
- **④ 버전 3.6.4-whisper-fix / versionCode 57** — `app/build.gradle.kts` · `VoiceDiagnostic.APP_VERSION`. 고정 서명 키(`3cb82c26…8ae0e8`) 그대로라 덮어쓰기 설치됩니다.

## v3.6.3-whisper 변경 (2026-12-31 · `versionCode 56`) — 고정밀 음성인식(무료 Whisper) 기본 · 실패 시 구글 STT → 오프라인 1.14 대체

> v3.6.2-online-stt(`63d397a`) 전체가 그대로 들어 있습니다. 1.14 호출어 KWS(`ko-kws-zipformer-tiny` 8.9MB · `StandbyGate` 절전), 바지인(0.120/2.0), `CommandEnd` 무음 2초 종료, `WakeWordGuard`(호출어 단독 · 1글자 조각), `EndCommandMatcher`, 통합 `서버 주소`, `GPT 사용` 스위치 하나, 호출 응답음 4종·볼륨·미리 듣기, `AnswerGuide` 1~2문장, 쉼표 보존은 **무변경**입니다.
> 주인님 승인: “오인식과 명확한 답변이면 조금 늦어도 됨” → 본문·명령 인식을 **무료 서버 Whisper(Groq `whisper-large-v3-turbo`, 8095 `POST /voice/stt`)** 로 받습니다.

- **① 고정밀 음성인식(Whisper) 기본 (`WhisperSttClient.kt` 신규 · `Settings.whisperStt` · `VoiceService.kt` · `SherpaKwsWakeEngine.kt`)**
  - 호출어(“지니야”)는 **1.14 오프라인 KWS 그대로** — 깨어난 뒤에만 Whisper 를 씁니다.
  - 시작음·응답음(또는 안내 TTS)이 끝나고 **+120ms 여유**(v3.6.2 와 같은 누출 방지) 뒤 16kHz 모노 PCM16 원음으로 녹음합니다. 1.14 셔파 오프라인 디코드는 건너뛰고, 이미 고쳐 둔 `CommandEnd` 무음 판정(조용한 방 발화 문턱 · 말 끝 2.0초)으로 멈춥니다.
  - 앞뒤 무음은 **250ms 여백**을 남기고 다듬어(`WhisperSttClient.trimSilencePcm16`) 첫·마지막 음절을 자르지 않습니다. 표준 44바이트 RIFF/WAVE(16kHz 모노 PCM16 · 최대 20초)로 만들어 `POST {서버 주소}/voice/stt?hint=...` 에 `Authorization: Bearer {토큰}` · `Content-Type: audio/wav` 로 보냅니다.
  - 직전 대화(마지막 지니 답변 + 사용자 질문)에서 **≤160자 힌트**(`buildHint`)를 만들어 보내 “산티탐 무카타” · “다낭” 같은 후속 발화의 고유명사를 바로잡습니다.
  - 로그: `[인식] Whisper 전송 · 2.4초 (75 KB)` · `[인식] Whisper 결과 (groq · 812ms): "산티탐 무카타"`.
  - **실패 시 대체**: HTTP 404(구서버) · 429 · 401 · 시간 초과(12초) · 연결 실패 · 빈 응답 · `ok=false` 이면 `[인식] Whisper 실패(사유) → 구글 STT로 대체` 를 남기고 **Android `SpeechRecognizer`(구글 ko-KR)** 로 바로 다시 듣습니다(이번 대화의 남은 차례도 구글). 그마저 네트워크 오류면 기존처럼 오프라인 1.14 로 이어 갑니다(v3.6.2 `tryOfflineFallback` 그대로).
  - 인식 결과는 기존 `EndCommandMatcher` → `WakeWordGuard.isWakeOnly` → `WakeWordGuard.isIncompleteFragment` → `askJini` 파이프라인을 그대로 탑니다.
- **② 설정 — `음성 인식` 카드 (`Settings.kt` · `SettingsActivity.kt` · `activity_settings.xml`)**
  - 스위치 **`고정밀 음성인식 (Whisper, 권장)`**(`swWhisperStt`, 기본 켜짐) · 한 줄 `고유명사·외래어 인식 최고 (무료 · 0.5~1초 더 걸림)`.
  - 기존 **`온라인 음성인식 (권장)`**(`swOnlineStt`)은 Whisper 를 끌 때와 Whisper 실패 시 대체 경로로 그대로 남습니다.
- **③ 버전 3.6.3-whisper / versionCode 56** — `app/build.gradle.kts` · `VoiceDiagnostic.APP_VERSION`.

## v3.6.2-online-stt 변경 (2026-12-31 · `versionCode 55`) — 온라인 음성인식(구글) 기본 · 바지인 민감도 · 20초 멈춤 수정 · 보정 질문 1줄

> v3.6.1-capture-fix(`90cc8e8`) 전체가 그대로 들어 있습니다. 1.14 호출어 KWS(`ko-kws-zipformer-tiny` 8.9MB · `StandbyGate` 절전), `QuietCommand`(v3.6.1 게인·리미터), `CommandEnd`, `WakeWordGuard`(호출어 단독 · 1글자 조각), `EndCommandMatcher`, 통합 `서버 주소`, `GPT 사용` 스위치 하나, 호출 응답음 4종·볼륨·미리 듣기, 상세 진단은 **무변경**입니다.
> 실사고(2026-12-31 `v3.6.1` 라이브 로그): 오디오/게인 수정은 완벽했지만(피크 16,549~32,767 · 게인 1.0~2.4배 · 배경 50.5→32.9) **126MB 오프라인 STT 가 고유명사·명령어를 망쳤습니다** — “산티탐 무카타”→“산티 탐”·“못 갔더만 집”·“모카 타”, “사무실 주등 꺼”→“사무실 주등권”. 답변 중 바지인은 `threshold 0.200 · boost 1.4`(평소보다 2.5배 둔감)로 “지니야”를 한 번도 못 잡았고, `09:39:32 · 09:39:59 · 09:40:37` 세 번 모두 20초 상한까지 멈췄습니다(발화 17~27/201프레임).

- **① 온라인 음성인식 기본 (`OnlineSttPolicy.kt` 신규 · `Settings.onlineStt` · `VoiceService.kt` · `SherpaKwsWakeEngine.kt`)**
  - 호출어(“지니야”)는 **1.14 KWS 그대로** 잡고, 깨어난 뒤 본문·명령·연속 대화는 **Android `SpeechRecognizer`(구글 온라인 한국어 STT)** 로 받습니다.
  - 설정 맨 위 **“음성 인식”** 카드 → 스위치 **`온라인 음성인식 (권장)`**(기본 켜짐) · 한 줄 설명 `고유명사·명령어 인식이 더 정확해요 (인터넷 필요)`. 끄면 v3.6.1 그대로 1.14 오프라인 모델(약 126MB) `QuietCommand`·`CommandEnd` 캡처.
  - **시작음·TTS 누출 방지**: 호출 응답음(설정한 딩동/띵띵/단음, 끄기면 없음)이 끝난 뒤 **+120ms 여유**(`OnlineSttPolicy.micOpenDelayMs` = 응답음 길이 + 120ms: 딩동 380 · 띵띵 330 · 단음 200 · 끄기 120ms) 뒤에 `SpeechRecognizer.startListening()` 으로 마이크를 엽니다. 답변 TTS 뒤 다음 문장도 TTS 완료 +120ms 뒤에 엽니다 → TTS·시작음이 STT 결과에 섞이지 않습니다. `QuietCommandAudio` PCM 주입은 쓰지 않습니다.
  - 1.14 캡처 루프를 타지 않으므로 `08:55~08:58` 오프라인 0자/1자 루프와 `20초 상한` 멈춤이 온라인 경로에서 사라집니다. 온라인 무응답 감시는 15초(아무 콜백이 없을 때만). 부분 결과는 자막 오버레이에 표시합니다.
  - **오프라인 대체**: 온라인 인식이 `ERROR_NETWORK_TIMEOUT(1)`·`ERROR_NETWORK(2)`·`ERROR_SERVER(4)` 로 실패하면, 오프라인 모델이 있고 KWS 호출어 엔진이면 `SherpaKwsWakeEngine.startOfflineCapture` 로 **호출어 없이 1.14 캡처를 바로 시작**해 이번 대화를 오프라인으로 이어 갑니다. 모델이 없으면 `인터넷 연결이 없어 음성 인식을 못 했어요.` 안내 후 호출어 대기로 돌아갑니다.
- **② 답변 중 중단(바지인) 민감도 (`BargeInPolicy.kt` · `BargeInListener.kt`)**
  - 문턱값 **0.200 → 0.120**(`THRESHOLD_MARGIN 0.12→0.04`, `MIN_THRESHOLD 0.20→0.12`), 가산점 **1.4 → 2.0**(`BOOST_REDUCTION 1.0→0.4`). 평소 호출 0.080·2.4 보다 여전히 엄격(문턱 높음·가산점 낮음)해 스피커 자기 트리거를 계속 막습니다. 기준 0.125·2.0 설정은 → 0.165·1.6.
  - 350ms 에코 무시 · dB 추가 기준(+3.0dB) · 최소 피크 1200 · 2500ms 쿨다운은 그대로. 로그 `답변 중 중단 대기 시작 — … threshold 0.120 (평소 0.080) · boost 2.0 (평소 2.4) · 에코 무시 350ms`, 후보 보류(니어미스) `답변 중 중단 후보 보류 "지니야" — 이유`, 감지 `답변 중 중단 호출어 감지! …`.
- **③ 20초 멈춤 수정 — 오프라인 1.14 경로 (`CommandEnd.kt` · `SherpaKwsWakeEngine.kt`)**
  - 원인: 조용한 방(배경 32.9)에서 옛 소리 문턱 `1.48×32.9=48.7` 이 숨·방 바닥 잡음(48~99)까지 ‘소리’로 세어 `quiet` 가 2초를 못 채우고 20초 상한까지 기다렸습니다(발화 17/201프레임).
  - 고침: 조용한 방(<150)에서는 **자체 측정 바닥 × 2.2(최소 100)** — `QuietCommand` 의 발화 판정과 같은 문턱 — 으로 세고, 바닥은 `QuietCommand.floorRms` 를 받습니다. 시끄러운 방(≥150)은 1.14 그대로 `1.48×배경`. → 말이 끝나면 2.0초 뒤 `무음 2초` 로 바로 종료. 로그 `수집 종료 … · 무음 2초 … · 신호 1680ms · 발화 18/47프레임`.
  - `v3.6.1` `QuietCommand` 게인·리미터·꼬리 배경은 건드리지 않았습니다.
- **④ 보정 질문 1줄 규칙 (`AnswerGuide.java`)**
  - 실사고 `09:36:34`: `AnswerGuide.request` 가 3문장 지시문(`사람에게 말하듯 첫 두 문장에… 물어본 항목만 한 문장씩… 검산하세요…`)을 `[보정 질문]` 에 붙여 `8096 HOTFIX7.9` 의 1~2문장 톤을 덮어쓰고 8문장 강의를 만들었습니다.
  - 일반 예산 질문에는 이제 한 줄만: `총 예상 비용과 기준(인원·기간·포함 항목)만 핵심 1~2문장으로 짧게 답하고, 표·링크·이모지는 빼세요.` · `STYLE` 도 `핵심 답부터 친근한 해요체로 1~2문장만 짧게 답해 주세요. 필요한 수치와 단위는 정확히 쓰고, 표·링크·이모지와 군더더기는 빼세요.` 로 간결하게. `반값→방값`(`question`)과 구조화 `stay()` 계산(6박 7일 → 숙박/식비 하한·상한)은 조건이 맞을 때만 그대로 동작합니다.
  - 쉼표 확인: 말로 읽는 `KoreanSpeech.natural/brief` 는 호흡 쉼표(`, `)를 그대로 두고, 숫자 쉼표(`1,500`)만 “천오백”으로 읽히도록 제거하는 기존 동작 그대로입니다(새로 바꾼 것 없음).
- `versionCode = 55`, `versionName = "3.6.2-online-stt"` — 같은 고정 서명 키(`jini-release.jks` · 인증서 SHA-256 `3cb82c26…8ae0e8`)로 덮어쓰기 설치.
- 수치 검증: `checks/OnlineSttTest.kt` 신규(토글 기본값·라우팅 · 마이크 열기 지연 · 오류 코드·오프라인 대체 · 바지인 0.120/2.0 · AnswerGuide 1~2문장·쉼표) · `checks/Wake114Test.kt` 9부 신규(`CommandEnd` 20초 멈춤 실사고 재현) · `checks/EndCommandTest.kt` 바지인 기대값 갱신 + 나머지 전부 ALL PASS.

---

## v3.6.1-capture-fix 변경 (2026-12-31 · `versionCode 54`) — 본문 캡처 정밀 수정 (낡은 배경 고정 · 조용한 방 19.2배 과증폭 · 잘린 1글자 "아" 방어)

> v3.6.0-wake-guard(`5679d32`) 전체가 그대로 들어 있습니다. 호출어 단독 방어(`WakeWordGuard`), 답변 중 “지니야” 바지인, 종료어 판정, 통합 `서버 주소`, `GPT 사용` 스위치 하나, 호출 응답음 선택·볼륨·미리 듣기, 1.14 호출부·배터리 절약(`StandbyGate`)·호출 감도 2단은 **무변경**입니다.
> 실사고(2026-12-31 08:55~08:58 라이브 로그): 4.6초 말씀하셨는데 오프라인 STT가 `0자` · `"아"`(1자) · `"다낭에"`(3자)로 무너졌고, 그 `"아"`를 8096 AI로 보내 “가리키는 재대상이 없습니다” 헛소리 답변이 나왔습니다.

- **① 낡은 배경 고정 (`SherpaKwsWakeEngine.kt` · `QuietWakePolicy.captureAmbientPercentile`)**
  - 1.14는 호출마다 5초 배경 창을 비우고 다시 쟀지만, 앱의 연속 대화(`runCaptureConversation`)는 08:55:42 호출 순간의 `배경 253.1`을 **대화 9턴(2분 반) 동안 그대로 재사용**했습니다. 실제 방 바닥은 재시작 뒤 `배경 30`.
  - `253.1`이면 `quietFactor=0` → 정규화 32768(원음 그대로)·게인 1.0, `CommandEnd` 소리 문턱은 `1.48×253=375`(배경 30이면 45)로 8배 높아져 작은 말이 무음으로 처리됐습니다.
  - 고침: ㉠ 호출 직전 배경은 5초 창의 **25% 분위와 10% 분위 중 낮은 쪽**(10% 분위는 호출어·앱 시작음·이전 TTS가 창에 섞여도 바닥을 찾음). 호출 판정(`decide`)은 기존 25% 분위 그대로. ㉡ 연속 대화는 문장마다 직전 캡처 **꼬리 무음(마지막 1.2초)의 20% 분위**(`QuietCommand.tailAmbient`)로 배경을 낮춰 갱신하고 `[인식] 배경 갱신 · 꼬리 무음 기준 253.1 → 30.2 (다음 문장)` 로그를 남깁니다.
- **② 조용한 방 과증폭 `최대 19.2배` 제거 (`QuietCommand.kt` — `retry`/`localRetry` 3단계 재인식 구조는 그대로)**
  - 고치기 전 `apply`: 배경<150이면 ① `divisor = max(6800, framePeak)`(최대 4.8배 정규화) ② `targetGain = 0.09×divisor/frameRms`(최대 ×4, 문턱은 `max(12, 1.8×30)=54` — 숨소리·음절 꼬리까지 대상) ③ `safeGain().coerceAtLeast(1.0)`이 0.95 피크 상한을 무력화. → 숨소리 RMS 60~140이 **실효 14~19배**로 증폭되고, 큰 말 프레임은 `divisor=framePeak`로 **매 프레임 피크 1.00 정규화**(출력 RMS 0.55 · −5dBFS), 100ms마다 게인이 19배↔2배로 출렁였습니다.
  - 고친 `apply`: ㉠ 배경 바닥은 호출 ambient를 힌트로만 쓰고 **최근 프레임 RMS 20% 분위**로 직접 측정(1초 안에 실제 바닥으로 수렴). ㉡ 발화 프레임(`rms ≥ max(100, 바닥×2.2)`)만 레벨 추정에 쓰고 **캡처 전체에 하나의 완만한 게인**(목표 0.10 RMS · **1.0~4.0배** · 상승 0.15/하강 0.35 평활 · `바닥×게인 ≤ 0.012`(−38dBFS)). ㉢ 프레임별 피크 정규화 제거, 피크가 0.95를 넘을 때만 그 프레임 게인을 낮추는 **투명 리미터**(1.0 미만 허용). ㉣ `최대 N배`(`maxScale`)는 이제 원음 대비 실제 최대 게인(≤ 4.0배).
  - **원음 진단 로그** 추가: `[인식] 원음 진단 · 피크 17247 · 최대 RMS 8243.8 · 게인 1.0~1.9배 · 출력 최대 0.75 · 리미터 0프레임 · 발화 27/45프레임 · 바닥 30.1→30.4` — 0자/1자의 원인이 음량·포화·과증폭 중 무엇인지 로그만으로 판별합니다.
- **③ 잘린 1글자·군말 조각 방어 (`WakeWordGuard.isIncompleteFragment` · `VoiceService.handleFragment`)**
  - `handleHeard`에서 종료어(`EndCommandMatcher`) → 호출어 단독(`WakeWordGuard.isWakeOnly`) **다음에** 판정합니다.
  - 공백·문장부호를 떼고 자모만(`ㄱ`·`ㅇ`·`ㅏ`·`ㅇㅇ`)이거나, 1글자 군말·감탄사(`아`·`어`·`으`·`이`·`오`·`우`·`에`·`야`·`음`·`흠`·`하`·`흐`·`크`·`그`·`저`·`뭐`)면 조각으로 봅니다. 그 밖의 1글자(`달`·`물` 등)는 1.14 캡처에서 소리가 **0.6초 이상** 있었을 때만 조각으로 봅니다.
  - **실제 대답 1글자 `네`·`응`·`예`·`노`·`켜`·`꺼`와 2글자 이상 문장(`다낭`·`아파`·`아냐`·`아침 날씨`)은 절대 가로채지 않습니다.**
  - 가로채면 **8095/8096 AI 호출 0회**(문맥 변화 0 · 헛소리 답변 0) → `[대화] 너무 짧은 인식("아") — 다시 들을게요` 로그 → `"잘 못 들었어요, 다시 말씀해 주세요."` 안내 → 바로 다시 듣기. 연달아 **`MAX_FRAGMENT_RETRIES = 2`** 번까지 다시 듣고 그다음엔 `[대화] 너무 짧은 인식("원문")이 계속돼 대화를 끝낼게요` 후 호출어 대기로 돌아갑니다(무한 반복 없음).
- `versionCode = 54`, `versionName = "3.6.1-capture-fix"` — 같은 고정 서명 키(`jini-release.jks` · 인증서 SHA-256 `3cb82c26…8ae0e8`)로 덮어쓰기 설치.
- 수치 검증: `checks/Wake114Test.kt` 8부 신규 — 08:55~08:58 실사고 재현(고정 배경 253.1 · 실사고 크기 프레임 RMS 8243/피크 17247 · 최대 게인 ≤ 4.0배(19.2배 아님) · 숨소리 무증폭 · 작은 말 보정 · ±32768 스파이크 리미터 · 꼬리 배경 갱신 · 10% 분위 배경) + 기존 1~7부, `checks/WakeWordGuardTest.kt` 6부 신규(조각 16종 · 자모 · 실제 대답 6종 보존 · 2글자 이상 보존 · strongSignal 경계) + 나머지 시험 전부 ALL PASS.

---

## v3.6.0-wake-guard 변경 (2026-12-31 · `versionCode 53`) — 본문 듣기 중 짧은 호출어 단독(“지니야?” · 오인식 “기미야?”)은 AI로 보내지 않고 다시 듣기

> v3.5.9-bargein-end(`bee84b8`) 전체가 그대로 들어 있습니다. 답변 중 “지니야” 바지인, 강화된 종료어 판정, 통합 `서버 주소`, `GPT 사용` 스위치 하나, 호출 응답음 선택·볼륨·미리 듣기, 1.14 호출부·배터리 절약(StandbyGate)·호출 감도 2단, 상세 진단·멀티모달·8095 연동은 **무변경**이며,
> 본문 듣기(연속 대화 · 무음 재시도) 중 **“지니야?”·“지니아?”·오인식 “기미야?”** 같은 짧은 호출어 한마디가 들리면 8095/8096 AI로 보내지 않고 호출 응답음을 울린 뒤 **질문을 다시 듣습니다**.

- **본문 중 호출어 단독 방어 (`WakeWordGuard.kt` 신규 · `VoiceService.kt`)**
  - 실사고(2026-12-31 08:11:40 · v3.5.9): 무음 재시도 뒤 “지니야?”라고 부른 말을 오프라인 한국어 STT가 **“기미야?”** 로 전사 → 8096 AI가 피부 ‘기미(멜라닌)’ 질문으로 착각 → 다낭 여행 문맥이 끊기고(`참조 가능 0쌍`) 4문장 설명이 나왔습니다.
  - 앞뒤 공백·문장부호(`. , ! ? ~ 따옴표 …`)를 떼고 공백을 무시한 **문장 전체**가 짧은 호출어 한마디(길이 ≤ 4자)일 때만 가로챕니다.
    - 정확·분명한 호출어: `지니` · `지니야` · `지니아` · `진이야` · `지니님` · `지니요`
    - “지니야” STT 오인식 12종: `기미야` · `김이야` · `지미야` · `지니여` · `진니야` · `진이아` · `지냐` · `치니야` · `시니야` · `디니야` · `지니예` · `지리야`
    - 설정의 호출어(`Settings.wakeWords` — 기본 `뚱이 대답` · `지니야 나와` · `둥이 대답` · `지니 나와`)와 **문장 전체가 통째로 같을 때도** 호출어 단독으로 봅니다.
  - **거짓 양성 방어 — 절대 가로채지 않습니다**: “기미 없애는 법” · “기미가 뭐야?” · “기미 원인 알려 줘” · “기미” · “김이야 뭐야” · “지니야 오늘 날씨 어때” · “지니야 불 켜” · “이게 기미야?” · “갑자기 김이? 다낭 얘기해달라니까?” 처럼 다른 말이 붙거나 문장 속에 있는 질문·기기 제어는 그대로 AI로 전달합니다.
  - 가로채면 **8095/8096 AI 호출 0회**(문맥 삭제 · API 사용 0) → `[대화] 본문 중 호출어 인식("원문") → 질문 다시 듣기` 로그 → 설정에서 고른 **호출 응답음** → **바로 질문 다시 듣기**(1.14 캡처는 `QuietCommand` 다음 문장 캡처, SpeechRecognizer 경로는 듣기 시작).
  - 호출어만 연달아 들리면 **2번까지** 다시 듣고, 그다음엔 대화를 끝내고 호출어 대기로 돌아갑니다(`MAX_WAKE_RETRIES = 2`, 무음 재시도와 같은 횟수) — 무한 반복 없음.
- `versionCode = 53`, `versionName = "3.6.0-wake-guard"` — 같은 고정 서명 키(`jini-release.jks` · 인증서 SHA-256 `3cb82c26…8ae0e8`)로 덮어쓰기 설치.
- 수치 검증: `checks/WakeWordGuardTest.kt` 신규 **319 checks** (정확한 호출어 6종 · STT 오인식 12종 · 거짓 방어 — 피부과 기미 질문·날씨·기기 제어·긴 문장 · 설정 호출어 · 경계값) + `checks/EndCommandTest.kt`(297) + `checks/SimpleGptTest.kt`(123) + `checks/ChimeTest.kt`(141) + `checks/Wake114Test.kt`(1,689,548) + `checks/VoiceDiagnosticTest.kt`(269) + `checks/QuietWakePolicyTest.kt`(125,078) ALL PASS.

---

## v3.5.9-bargein-end 변경 (2026-12-31 · `versionCode 52`) — 답변 낭독 중 “지니야”로 말 끊기(바지인) + 종료어 판정 보강

> v3.5.8-unified-url(`b671a20`) 전체가 그대로 들어 있습니다. 통합 `서버 주소`, `GPT 사용` 스위치 하나, 호출 응답음 선택·볼륨·미리 듣기, 1.14 호출부·배터리 절약(StandbyGate)·호출 감도 2단, 상세 진단·멀티모달·8095 연동은 **무변경**이며,
> 답변을 읽는 도중 **“지니야”** 하면 답변을 즉시 멈추고 다시 듣고, “그만.”·“이제 그만”·STT 오인식 같은 종료어도 엉뚱한 답 없이 바로 대화를 끝냅니다.

- **답변 중 “지니야”로 말 끊기 — 바지인 (`BargeInListener.kt` 신규 · `BargeInPolicy.kt` 신규 · `VoiceService.kt` · `KwsModelManager.kt` · `KwsModelConfig.kt` · `Settings.kt`)**
  - 답변 낭독(`SPEAKING`) 중 전용 호출어 모델(`ko-kws-zipformer-tiny` 약 8.9MB)이 있을 때, **“지니야”**(+설정의 호출어)를 별도 `KeywordSpotter` 로 감시합니다. 모델이 없으면 조용히 생략하고 낭독은 그대로 진행합니다.
  - 감지하면 → TTS **즉시 정지** → `[호출어] 답변 중 중단("지니야") → 다시 듣기` 로그 → 설정에서 고른 **호출 응답음** → **바로 다시 듣기**(1.14 캡처 대화는 다음 문장 캡처, SpeechRecognizer 경로는 듣기 시작). 응답음은 한 번만 울립니다(`cueChimePlayedByBargeIn`).
  - 폰 스피커 소리(TTS)로 스스로를 끊지 않도록 보수적으로: 낭독 시작 **350ms 에코 무시** · 문턱값 **+0.12**(최소 0.200 · 최대 0.450) · 가산점 **−1.0**(최소 1.0) · 배경 대비 **+3.0dB 더 높은 기준**(조용한 방 완화가 적용돼도 평소 기준 아래로 내려가지 않음) · 피크 **1200 이상** · 쿨다운 **2.5초** (`BargeInPolicy`).
  - 바지인 전용 호출어 파일 **`keywords-bargein.txt`** — 평소 호출어 대기 엔진의 `keywords.txt` 는 건드리지 않습니다.
  - **마이크 충돌 0** — 다음 듣기(CommandCapture · SpeechRecognizer)를 열기 전에 감시를 완전히 끄고 `AudioRecord` 를 놓습니다. 서비스 종료·일시정지·대화 종료 때도 반드시 해제합니다.
  - 마이크를 열지 못하거나 읽기 오류가 나도 앱을 죽이지 않고 낭독을 그대로 계속합니다. 기본 **켜짐**(설정 화면에는 스위치를 두지 않음 · `barge_in_enabled` 기본 true).
- **종료어 판정 보강 (`EndCommandMatcher.kt` 신규 · `VoiceService.kt` · `Settings.kt`)**
  - 앞뒤 공백·문장부호(`. , ! ? ~ 따옴표 …`)를 떼고 띄어쓰기를 무시한 **문장 전체**로 판정합니다 — “그만.” · “종료!” · “대화  끝” · “그만~” 모두 종료.
  - 자연스러운 한마디 변형 60여 개 인식: “이제 그만” · “그만해” · “그만하자” · “그만해줘” · “그만할게” · “종료해” · “종료해줘” · “끄자” · “꺼줘” · “대화 그만” · “대화 종료” · “잘 자” · “됐어 그만” · “수고했어 끝” 등.
  - 한국어 STT 오인식 변형(`금안` · `크만` · `그먼` · `그마` · `종노` · `종뇨` · `종류해` · `끔` · `끄` 등 33개)은 공백·문장부호를 뺀 **6자 이하의 짧은 한마디**일 때만 인정합니다. (`종류` 단독은 넣지 않음)
  - **질문·기기 제어는 절대 종료하지 않습니다**: “종료 시간 언제야?” · “영업 종료 몇 시야?” · “그만 먹을까?” · “끝나고 뭐 할까?” · “음식 종류 알려 줘” · “불 꺼” · “불 꺼줘” · “히터 꺼줘” · “조명 꺼” · “스위치 꺼 줘” · “TV 꺼” 등.
  - 설정에서 종료어 정규식을 **기본값이 아닌 다른 식으로 바꿨으면 그 정규식만** 따릅니다(잘못된 정규식이면 기본 판정으로 대체).
  - 종료 로그: `[대화] 종료 명령 인식("원문") → 대기 모드로 돌아가요`.
- `versionCode = 52`, `versionName = "3.5.9-bargein-end"` — 같은 고정 서명 키(`jini-release.jks` · 인증서 SHA-256 `3cb82c26…8ae0e8`)로 덮어쓰기 설치.
- 수치 검증: `checks/EndCommandTest.kt` 신규 **297 checks** (종료어 변형 66 · 오인식 33 · 거짓 방어 42 · 사용자 정규식 · 바지인 정책) + `checks/SimpleGptTest.kt`(123) + `checks/ChimeTest.kt`(141) + `checks/Wake114Test.kt`(1,689,548) + `checks/VoiceDiagnosticTest.kt`(269) + `checks/QuietWakePolicyTest.kt`(125,078) ALL PASS.

---

## v3.5.8-unified-url 변경 (2026-12-31 · `versionCode 51`) — 설정의 `8095 주소` + `자동 주소 전환` 중복을 `서버 주소` 하나로 통합 (스위치 없이 항상 자동)

> v3.5.7-simple-gpt(`f96194d`) 전체가 그대로 들어 있습니다. `GPT 사용` 스위치 하나, 호출 응답음 선택·볼륨·미리 듣기, 1.14 호출부·배터리 절약·호출 감도 2단, 상세 진단·멀티모달·8095 연동은 **무변경**이며,
> 설정 화면에서 두 곳으로 겹쳐 있던 주소 항목을 **`서버 주소` 카드 하나**로 합쳤습니다.

- **`서버 주소` 하나로 통합 (`activity_settings.xml · SettingsActivity.kt`)**
  - 설정 → **`서버 연결`** 카드: **`8095 토큰`** 입력칸만 남습니다.
  - 설정 → **`서버 주소`** 카드: 한 줄 안내(`집 와이파이에선 내부, 밖에선 외부 주소로 자동 연결돼요.`) + **`내부 주소`** 입력칸(기본 `http://192.168.75.130:8095`) + **`외부 주소`** 입력칸(기본 `https://myhome8095.duckdns.org`) + **`현재 사용: ...`** 상태 줄.
  - 중복이던 **`8095 주소`** 입력칸(`etBaseUrl`)과 **`자동 주소 전환`** 카드 묶음(호출·절전 카드 안)은 화면에서 **제거**했습니다.
- **자동 주소 전환 스위치 제거 — 항상 켜짐 (`Settings.kt · AutoUrlPolicy.kt · AutoUrl.kt`)**
  - `자동 주소 전환` 스위치(`swAutoUrl`)를 없앴습니다. `Settings.autoUrlEnabled()` 는 저장값과 관계없이 **항상 true** 를 돌려주어, 집 Wi-Fi면 내부 주소, 밖이거나 내부 연결이 안 되면 외부 주소를 자동으로 씁니다.
  - 확인은 기존처럼 앱 시작·서비스 시작·네트워크 변경 때만 1초 제한으로 1회(계속 폴링 없음), 실패하면 외부 주소로 바로 넘어갑니다.
- **`baseUrl` ↔ `externalUrl` 동기화 · 업그레이드 보존 (`Settings.kt · AutoUrlPolicy.kt`)**
  - 설정을 저장할 때(`saveUnifiedUrlSettings` / `syncUnifiedUrl`) 내부 주소(빈 값 → `http://192.168.75.130:8095`) · 외부 주소(빈 값 → `https://myhome8095.duckdns.org`)를 저장하고, 예전 `8095 주소`(`base_url`)를 **외부 주소로 자동 동기화**합니다. 그래서 예전 호출부가 `config.baseUrl` 을 읽어도 최신 외부 주소가 그대로 보입니다.
  - 업그레이드 때 `external_url` 이 비어 있고 예전 `base_url` 을 사용자가 기본값이 아닌 값으로 직접 바꿔 둔 경우에는 **그 값을 외부 주소로 이어받아** 덮어쓰지 않습니다(`AutoUrlPolicy.resolveExternalUrl`). 기본 설치·기본값이면 그대로 `https://myhome8095.duckdns.org` · `http://192.168.75.130:8095` 입니다.
  - `Settings.baseUrl` 속성/프리퍼런스와 기존 공개 함수(`internalUrl`·`externalUrl`·`autoUrlEnabled` 등)는 그대로 유지해 다른 모듈·서비스는 바뀌지 않습니다.
- `versionCode = 51`, `versionName = "3.5.8-unified-url"` — 같은 고정 서명 키(`jini-release.jks`)로 덮어쓰기 설치.
- 수치 검증: `checks/SimpleGptTest.kt`(v3.5.8 통합 주소 항목 추가) + `checks/ChimeTest.kt` + `checks/Wake114Test.kt` + `checks/VoiceDiagnosticTest.kt` + `checks/QuietWakePolicyTest.kt` ALL PASS.

---

## v3.5.7-simple-gpt 변경 (2026-12-31 · `versionCode 50`) — GPT 사용 ON/OFF 한 개 스위치 + 자동 주소 기본값 고정·기본 켜짐 + 설정 설명문 정리

> v3.5.6-chime(`2ba3344`) 전체가 그대로 들어 있습니다. 호출 응답음 선택·볼륨·미리 듣기, 1.14 호출부·배터리 절약·호출 감도 2단, 상세 진단·멀티모달·8095 연동은 **무변경**이며,
> 설정 화면의 GPT 항목을 **`GPT 사용` 스위치 하나로 단순화**하고, 자동 주소 전환의 내부·외부 주소 기본값을 고정하고 기본을 켜짐으로 바꿨으며, 설정 화면의 긴 설명문을 짧게 정리했습니다.

- **GPT 사용 스위치 하나 (`activity_settings.xml · SettingsActivity.kt · GptConfigPolicy.kt`)**
  - 설정 → GPT 카드: **`GPT 사용`** 스위치 1개 + 한 줄 설명(`꺼짐: 무료 AI만 사용 · 켜짐: 부족하거나 실패할 때 GPT 함께 사용`) + 짧은 상태(`GPT: 켜짐` / `GPT: 꺼짐`).
  - 켜면 바로 `POST /voice/ai/config` PATCH: `gpt_collab_enabled=true` · `fallback_to_gpt=true` · `gpt_supplement_suggest=false` · `gpt_limits_bypass=false`.
  - 끄면 바로 PATCH: `gpt_collab_enabled=false` · `fallback_to_gpt=false` · `gpt_supplement_suggest=false` · `gpt_limits_bypass=false`.
  - 기존의 협업/대체/보완/제한 해제 스위치, 하루·시간당·입력 상한 입력칸, 추천 세팅·전부 끄기·저장 버튼, 여러 단계 유료 확인 창을 **화면에서 제거**했습니다.
  - 화면을 열면 `GET /voice/ai/config` 로 서버 상태를 읽어 `gpt_collab_enabled_effective`(없으면 `gpt_collab_enabled`) 또는 `fallback_to_gpt` 가 true 면 `GPT 사용` ON으로 표시합니다. 저장 뒤에는 다시 GET 해서 실제 적용값과 비교하고, 환경변수 우선 등으로 다르면 짧은 경고를 보여 줍니다.
  - `gpt_limits_bypass` 는 어떤 경우에도 true 를 보내지 않으며, HOTFIX7.3·7.4 와 동일하게 4키 PATCH로 동작합니다. (아주 구버전 서버에 그 필드가 없을 때만 그 키를 빼서 unknown_field 를 피합니다.)
  - 서버 API·응답 필드·VoiceDiagnostic 파싱은 변경 없음. `GptConfigPolicy.kt` 의 기존 안전 함수(프리셋·비교 등)도 그대로 둡니다.

- **자동 주소 전환 기본값 고정 + 기본 켜짐 (`Settings.kt · AutoUrlPolicy.kt · AutoUrl.kt · activity_settings.xml`)**
  - 내부 주소 기본값 **`http://192.168.75.130:8095`** (`AutoUrlPolicy.DEFAULT_INTERNAL_URL` / `Settings.DEFAULT_LAN_URL`), 외부 주소 기본값 **`https://myhome8095.duckdns.org`** (`AutoUrlPolicy.DEFAULT_EXTERNAL_URL` / `Settings.DEFAULT_WAN_URL`).
  - 저장된 값이 없거나 비어 있으면 위 기본값으로 자동으로 채워지고(설정 화면에도 미리 채워짐), 사용자가 직접 바꾼 값은 그대로 유지됩니다.
  - **자동 주소 전환 기본값이 꺼짐 → 켜짐**으로 바뀌었습니다. 폰 구분 없이 집 Wi-Fi면 내부 주소, 연결이 안 되거나 밖이면 외부 주소를 자동으로 씁니다. 사용자가 설정에서 끄면 그 꺼짐 설정은 그대로 유지됩니다.
  - 확인은 기존처럼 앱 시작·서비스 시작·네트워크 변경 때만 1초 제한으로 1회, 실패하면 외부 주소로 바로 넘어갑니다(계속 확인 안 함).

- **설정 화면 설명문 정리 (`activity_settings.xml · SettingsActivity.kt`)**
  - 여러 문장·버전 표시·내부 클래스 이름이 들어간 긴 설명을 설정마다 짧은 한 줄로 바꿨습니다. 기능·버튼·입력칸 ID·진단 로그는 그대로입니다.

- `versionCode = 50`, `versionName = "3.5.7-simple-gpt"` — 같은 고정 서명 키(`jini-release.jks`)로 덮어쓰기 설치.
- 수치 검증: `checks/SimpleGptTest.kt`(신규) + `checks/ChimeTest.kt` + `checks/Wake114Test.kt` + `checks/VoiceDiagnosticTest.kt` + `checks/QuietWakePolicyTest.kt` ALL PASS.

---

## v3.5.6-chime 변경 (2026-12-30 · `versionCode 49`) — 호출 응답음 선택(딩동/띵띵/기존 단음/끄기) + 볼륨 + 미리 듣기

> v3.5.5-wake114-eco(`df92706`) 전체가 그대로 들어 있습니다. 1.14 호출부·배터리 절약·호출 감도 2단·자동 주소 전환·GPT 안전 가드·상세 진단·멀티모달·8095 연동은 **무변경**이며,
> 호출어에 반응했을 때 나던 하드코딩 단음(`ToneGenerator(STREAM_MUSIC, 45)` · `TONE_PROP_BEEP` 75ms)만 설정에서 고른 응답음으로 바꿨습니다.

- **호출 응답음 4가지 (`WakeChime.kt` 신규 · `WakeChimePlayer.kt` 신규 · `Settings.kt · SettingsActivity.kt · activity_settings.xml · VoiceService.kt`)**
  - `dingdong`(기본) **"딩동 (부드러운 2음)"** — G5 784Hz → E5 659Hz, 사인+2·3배음 + 짧은 페이드 인/아웃(클릭·팝 없음) PCM 260ms, 44100Hz 모노 `AudioTrack`(USAGE_MEDIA · CONTENT_TYPE_SONIFICATION · MODE_STATIC)
  - `tingting` **"띵띵 (경쾌한 2음)"** — A5 880Hz 두 번(2연타), 짧고 또렷한 PCM 210ms
  - `beep` **"기존 단음 (삐)"** — 기존과 같은 `ToneGenerator.TONE_PROP_BEEP` 80ms
  - `off` **"끄기"** — 시작음 없음
- **볼륨 슬라이더 `20 ~ 100` (기본 `80`)** — 파형 최대 진폭이 볼륨에 정비례(`FULL_VOLUME_PEAK = 32767 × 0.90` → 100에서도 클리핑 없음). 예전 45보다 확실히 큰 소리.
- **"호출 응답음 미리 듣기" 버튼** — 설정 → 대화와 목소리에서 '지니야' 없이 바로 들어 봅니다.
- **안전 재생** — 재생은 작업 스레드에서 비동기로 하고(메인 스레드 차단 없음), 소리 길이 + 180ms 뒤 메인 Handler가 `AudioTrack`/`ToneGenerator`를 반드시 release합니다. 새 소리를 요청하면 이전 소리는 먼저 멈추고 해제하며, 오디오 출력이 없어도 예외 없이 조용히 넘어갑니다.
- **로그** — 기존 줄이 `준비 완료 · 시작음 요청=true · 응답음=딩동 (부드러운 2음) · 볼륨=80 · 준비시간=190ms · PCM=false` 로 응답음 이름·볼륨을 함께 남깁니다.
- `versionCode = 49`, `versionName = "3.5.6-chime"` — 같은 고정 서명 키(`jini-release.jks`)로 덮어쓰기 설치.
- 수치 검증: `checks/ChimeTest.kt`(신규) + `checks/Wake114Test.kt` + `checks/VoiceDiagnosticTest.kt` + `checks/QuietWakePolicyTest.kt` ALL PASS.

---

## v3.5.5-wake114-eco 변경 (2026-12-30 · `versionCode 48`) — 1.14 호출부 이식 + 배터리 절약 + 자동 주소 전환

> v3.5.4-safety-guard(`5c339ea`) 전체가 그대로 들어 있습니다. GPT 안전 가드 · 상속 확인창 · 상세 진단 로그 · 멀티모달 · 8095 연동 ·
> 조용한 방 호출(`QuietWakePolicy.kt` · `DocumentName.java`)은 **무변경**이며, Jini-WakeCheck-1.14 의 호출·절전 기능을 이식했습니다.

- **배터리 절약 모드 (`StandbyGate.kt` 신규 · 1.14 `StandbyGate` 이식 · 설정: 배터리 절약 모드)**
  - 설정값: 자동(배터리 사용 시 · 기본) / 항상 켜기 / 끄기. 전원 연결 여부는 `ACTION_BATTERY_CHANGED` + `ACTION_POWER_CONNECTED`/`DISCONNECTED` 로 추적(API 33+ `RECEIVER_NOT_EXPORTED`).
  - 절전이 켜지면 `numThreads=1`, 1.6초 넘게 조용하면 추론 중단(20ms 묶음마다 배경 floor×1.45, 최소 6 초과 소리가 없으면), 잠든 동안 0.2초(3200샘플) 묶음 읽기, 0.5초(8000 float) 프리롤 링을 새 스트림에 그대로 되감아 재개.
  - 충전 중(자동)이거나 끄기 상태면 기존 3.5.4 와 같이 2스레드로 동작합니다.
- **호출 감도 2단 (`KwsModelConfig.kt · KwsModelManager.kt · SherpaKwsWakeEngine.kt`)**
  - 작은 목소리(기본): 1.14 `soft.txt` 와 같은 `keywordsScore=2.4` · `keywordsThreshold=0.080`(`keywords.txt` 줄도 `:2.4 #0.080`).
  - 기존: 3.5.4 그대로 `keywordsScore=2.0` · 민감도 슬라이더 기준 threshold(기본 0.75 → 0.125).
  - 사용자 호출어("지니야" 등)는 기존처럼 `bpe.model` 로 그때그때 `keywords.txt` 를 만들어 씁니다.
- **1.14 호출부 캡처 (`LeadIn.kt · CommandEnd.kt · ShortResult.kt · QuietCommand.kt · WakeCaptureHost.kt` 신규)**
  - 호출 감지 뒤 엔진을 멈추지 않고 마이크를 그대로 둔 채 **"네, 말씀하세요."** 안내를 들려 주고, 안내 동안 최근 **160ms(`LeadIn`)** 를 보관해 명령 첫머리에 이어 붙입니다.
  - 실시간 `QuietCommand` → `CommandEnd`(20초 상한 · 문장 종료+1.2초 · 무음 2초 · 신호 후 무음 · 9초 결과 없음) → 결과가 짧으면 `ShortResult.check` → 원음 재인식(2차) → 구간별 음량 보정(3차) → `ShortResult.choose` 로 고릅니다.
  - 한국어 모델(약 132MB · `SherpaModelManager`)이 있을 때만 이 경로를 쓰고, 없거나 모델을 열지 못하면 **기존 SpeechRecognizer 경로 그대로** 동작합니다. 연속 대화의 후속 문장은 안내 없이 160ms 프리롤로 바로 받습니다.
  - 중지·취소·오류 때 `AudioRecord` · `OnlineStream` · `KeywordSpotter` · `OnlineRecognizer` 를 모두 finally/release 에서 해제하고, 엔진이 결과를 넘기고 결정을 기다리는 구간은 `captureLock`/`stop()` 으로 즉시 깨웁니다(누수·중복 열기 방지).
- **자동 주소 전환 (선택 · 기본 꺼짐) (`AutoUrl.kt · AutoUrlPolicy.kt` 신규)**
  - 설정: 자동 주소 전환 스위치(기본 꺼짐) · 내부 주소(예 `http://192.168.0.10:8095`) · 외부 주소(예 `https://myhome8095.duckdns.org`).
  - 켜면 **앱 시작 · 서비스 시작 · 네트워크 변경(`ConnectivityManager.NetworkCallback` onAvailable/onLost)** 때만 내부 `/health` 를 **1초 제한**으로 한 번 확인해(계속 폴링 안 함) 성공하면 내부, 실패하면 외부 주소를 씁니다. 선택한 주소는 캐시합니다.
  - 끄면(기본) 지금 쓰는 단일 '8095 주소' 그대로 — 보조폰은 아무 설정도 바꾸지 않아도 3.5.4 와 동일하게 동작합니다.
- `versionCode = 48`, `versionName = "3.5.5-wake114-eco"` — 같은 고정 서명 키(`jini-release.jks`)로 덮어쓰기 설치.
- 수치 검증: `checks/Wake114Test.kt`(신규) + `checks/VoiceDiagnosticTest.kt` + `checks/QuietWakePolicyTest.kt` ALL PASS.

---

## v3.5.4-safety-guard 변경 (2026-12-30 · `versionCode 47`) — GPT 상속 확인창 + 재조회 실패 보호 ([P1] 최소 수정)

> v3.5.3-safe-fix(`00ecf41`) 전체가 그대로 들어 있습니다. 조용한 방 호출(`QuietWakePolicy.kt` · `SherpaKwsWakeEngine.kt` · `DocumentName.java`)과
> v3.5.3 안전장치(P0-1 · P0-2 · P1-4)는 **무변경**이며, GPT 독립 크로스체크에서 지적된 **P1 안전 항목 1건**만 최소 수정했습니다.

- **[P1] 상속 상태에서 `fallback_to_gpt=false → true` 만 바꿔도 유료 최종 확인창 표시 (`GptConfigPolicy.kt · SettingsActivity.kt`)**
  - 기존에는 `gpt_collab_enabled_inherited == true` 상태에서 화면의 자동 협업이 꺼져 보이면 `isPaidSave` 가 확인창을 생략했는데, 서버 상속 정책 때문에 `fallback_to_gpt=true` 저장 시 `gpt_collab_enabled_effective` 도 `true` 가 될 수 있었습니다.
  - `GptConfigPolicy.effectiveAfterPatch(server, patch)` 추가 — patch 에 `gpt_collab_enabled` 가 명시되면 그 값, 아니고 서버가 상속(`gpt_collab_enabled_inherited == true` 또는 `gpt_collab_source == "inherited_fallback"`)이면 예상 `fallback_to_gpt` 값을 상속, 그 외는 서버 최종값 유지.
  - `isPaidSave(server, ui, patch, bypassSupported)` 강화 — 예상 자동 협업 최종값 ON **또는** 예상 `fallback_to_gpt` ON (또는 `gpt_limits_bypass` ON) 이면 유료 최종 확인 필수.
  - `finalConfirmSummary()` — 상속 상태에서는 `자동 협업: 상속으로 ON 예정 (fallback 연동)` / `상속으로 OFF 예정 (fallback 연동)` 으로 이유를 표시하고, 대체 기능 ON 시 주의 문구를 추가.
  - 명시 `gpt_collab_enabled=false` 가 있는 상태에서 `fallback_to_gpt=true` 로 바꾸면 명시값이 우선하므로 예상 자동 협업은 OFF(다만 fallback=true 자체 주의 안내). 서버 상속 정책은 변경하지 않았습니다.
- **[P1] 저장 후 `GET /voice/ai/config` 재조회 실패 시 `gptLoaded` 보호 (`SettingsActivity.kt`)**
  - 저장은 성공했으나 저장 후 재조회 GET 이 실패하면 `"저장 후 서버 재조회에 실패했습니다. 다시 '서버에서 불러오기'를 눌러 최신 상태를 확인해 주세요."` 경고를 표시하고 `gptLoaded=false` 로 내려, 다시 `서버에서 불러오기` 전에는 추가 저장을 차단합니다. (재조회 성공 시에는 v3.5.3 처럼 요청값 vs 유효값 비교 후 검증)
- `versionCode = 47`, `versionName = "3.5.4-safety-guard"` — v3.5.3 위 덮어쓰기(같은 고정 서명 키 `jini-release.jks`).
- 수치 검증: `checks/VoiceDiagnosticTest.kt` ALL PASS + `checks/QuietWakePolicyTest.kt`(125,078 checks) ALL PASS.

---

## v3.5.3-safe-fix 변경 (2026-12-30 · `versionCode 46`) — 과금 안전 최소 수정 (P0-1 · P0-2 앱 연동 · P1-4)

> v3.5.2-diag-gpt-ui(`14cf22e`) 전체가 그대로 들어 있습니다. 조용한 방 호출 개선(`QuietWakePolicy.kt` · `SherpaKwsWakeEngine.kt` · `DocumentName.java`)과
> 상세 진단 로그 · GPT 상속 UI 는 무변경이며, GPT 독립 크로스체크에서 확인된 **앱 측 결함 3건만 최소 수정**했습니다.

- **[P0-1] 과금 안전 (설정 → GPT 스위치 설정)**
  - `추천 안전 세팅` 은 이제 **`제한 해제(gpt_limits_bypass)` 를 항상 OFF** 로 채웁니다(서버에 해제 ON 이 남아 있어도 패치에 `false` 가 들어감).
  - 자동 협업이 **OFF → ON** 이 되는 경우(추천 안전 세팅 포함)에는 `suppressGptDialogs` 로 확인창을 생략하지 않고 **유료 자동 협업 확인**을 거칩니다. 취소하면 기존 값 유지.
  - **저장 직전 최종 확인**: 자동 협업 ON 또는 제한 해제 ON 상태로 저장하려 하면 `유료 GPT 설정 최종 확인` 창에 실제 전송될 값(자동 협업 / 대체 기능 / 보완 제안 / 제한 해제 / 시간당·일일·입력 상한 / 변경분)을 한 번 더 보여 주고, 취소하면 저장하지 않습니다.
  - **저장 후 비교**: 요청(`patch`) · 저장 응답 · 재조회 `GET /voice/ai/config` 유효값을 비교해, 환경변수 우선(`env_override_keys`) · 상속 유지 · 값 누락 등으로 실제 적용값이 요청과 다르면 `주의: 일부 값이 요청과 다름 (환경변수 우선 등)` 경고를 분명히 표시하고 `적용 확인됨` 성공 문구를 띄우지 않습니다.
  - **조회 실패 시 저장 차단**: 서버 GET 이 실패했거나 성공적으로 불러온 적이 없으면(`gptLoaded=false`) 저장 버튼으로 이전 화면값을 덮어쓰지 못하게 막고 `서버 설정을 먼저 불러와야 저장할 수 있어요` 를 안내합니다.
- **[P0-2 앱 연동] 부분 PATCH**
  - 서버 GET 값과 비교해 **실제로 바꾼 키만** `POST /voice/ai/config` 로 보냅니다(변경 없으면 저장하지 않고 `변경된 값이 없어 저장할 내용이 없어요` 안내).
  - `gpt_collab_enabled_inherited == true`(장애 전환 상속)이고 자동 협업 스위치를 건드리지 않았으면 `gpt_collab_enabled` 를 보내지 않아 서버의 `inherited_fallback` 상태를 보존합니다. 단, 추천 안전 세팅을 명시 확인한 경우에만 상속 중 ON 을 명시값으로 고정합니다.
  - 구버전 서버(`gpt_limits_bypass` 필드 없음)에는 기존처럼 `gpt_limits_bypass` 를 보내지 않습니다.
- **[P1-4] 진단 로그 — G1 차감 미확인 표시**
  - `diagnostic.call_counts.g1_charged` / 최상위 `g1_charged` 가 `null` · 누락 · 비정수이거나 `g1_charged_known == false` 또는 `g1_charged_status == "unknown"` 이면 `0건` 으로 단정하지 않고 **`G1 차감: 미확인`** 으로 표시합니다(정확한 정수일 때만 `이 질문 N건`).
    다른 카운트(질문 / 모델 호출 / 검색 호출 / 전체 시도)는 `미확인 (...)` 뒤에 계속 표시합니다.
- 순수 로직은 `GptConfigPolicy.kt`(신규 · Android 의존 0)로 분리해 JVM 단위시험으로 검증합니다.
- `versionCode = 46`, `versionName = "3.5.3-safe-fix"` — v3.5.2 위 덮어쓰기(같은 고정 서명 키 `jini-release.jks`).
- 수치 검증: `checks/VoiceDiagnosticTest.kt`(243 checks) + `checks/QuietWakePolicyTest.kt`(125,078 checks) ALL PASS.

---

## v3.5.2-diag-gpt-ui 변경 (2026-12-30 · `versionCode 45`) — 상세 진단 로그 + GPT 상속·제한 해제 UI

> v3.5.1-quiet-wake(`1306358`) 전체가 그대로 들어 있습니다. 조용한 방 호출 개선(`QuietWakePolicy.kt` · `SherpaKwsWakeEngine.kt`) · 민감도/BOOST/쿨다운 ·
> 화면 꺼짐·잠금 호출 · 백그라운드 대기 · 3.4.9 검색/문서(`DocumentName.java`) **무변경**입니다.

- **상세 진단 로그 (설정 → 마이크와 자막 → `상세 진단 로그 표시` · 기본 켜짐)**
  - 기존 로그 3줄(문맥 · 보정 질문 · 검색 요청)은 그대로 두고, 켜져 있으면 8095 응답 `diagnostic` 의 HOTFIX7+ 필드를 줄 단위로 남깁니다(`VoiceDiagnostic.kt` 신규, Android 의존 0).
    - `진단 STT` STT 원문(`stt_original`) · `진단 질문` 문맥 보정 질문(`corrected_question`)
    - `진단 검색` 종류(`search_kind`) · 언어(`search_language`) · 검색 시도 횟수(`search_queries`) · 재검색 여부/사유(`retry_search`) · `진단 검색어` 실제 검색어
    - `진단 AI` 참여 AI(`responders`/`providers`) · 독립 분석 모델 수(`model_count`) vs 검색 서비스 수(`search_service_count`) — 필드가 없으면 `ai_attempts` 로 계산
    - `진단 제외 AI` 참여 제외 모델/사유(`excluded_providers`) · `진단 AI 시도` AI별 성공/실패/응답시간(`ai_attempts`) · `진단 종합` 최종 종합 모델(`synthesis_provider`)
    - `진단 검증` 사실 검증(`fact_check.level`·`reason`) · `진단 부분 제외` 부분 제외/주의(`warnings`·`blocked`)
    - `진단 GPT` 사용 여부/사유/남은 한도/제한 해제(`gpt_detail`) · `진단 G1` 실제 차감량(`call_counts.g1_charged`·`user_questions`·`model_calls`·`search_calls`·`total_attempts`)
    - `진단 G1 오늘` 누적/잔여(`g1_usage`) · `진단 시간` 전체/병렬/8096 응답시간(`elapsed_ms`·`parallel_ms`·`upstream_elapsed_ms`) · `진단 버전` 앱 `3.5.2-diag-gpt-ui` · 8095 · 8096 · HOTFIX(`versions`/`hotfix`)
  - 개인정보·인증정보는 `VoicePrivacy.safe` 로 마스킹합니다. **구버전 서버**에서 상세 필드가 없으면 `상세 진단: 미지원 (구버전 서버 — HOTFIX7 이상 필요)` 한 줄만 남기고,
    개별 필드가 빠져도 `미지원`/`-` 로 표시해 크래시가 없습니다.
- **GPT 설정 화면 (설정 → GPT 스위치 설정)**
  - 스위치: **GPT 자동 협업**(`gpt_collab_enabled`) · **GPT 대체 기능**(`fallback_to_gpt`) · **GPT 보완 제안**(`gpt_supplement_suggest`) · **GPT 일일/시간당 제한 해제**(`gpt_limits_bypass`, 기본 OFF)
  - 표시: 서버 최종값(`gpt_collab_enabled_effective` 등) · 상속 여부·출처(`gpt_collab_enabled_inherited` · `gpt_collab_source` → `장애 전환 설정 상속 중` / `명시 설정` / `환경변수 우선 적용` / `기본값`)
    · 환경변수 우선 적용(`env_override_keys`) · OpenAI API 사용 가능 상태(GET `/voice/ai/status` 의 `openai_state`·`provider`·`model`·`configured`) · 시간당/일일 상한 · 입력 상한(200~4000)
  - **자동 협업 OFF → ON**: `자동 협업을 켜면 별도 승인 없이 설정 상한 안에서 유료 GPT가 호출될 수 있어요. 켤까요?` 확인 창, 취소하면 OFF 복귀.
  - **제한 해제 OFF → ON**: `일일·시간당 GPT 호출 제한을 해제할까요? 과금이 늘 수 있어요.` 확인 창, 취소하면 OFF 복귀. 해제 중이면 `제한 해제 중 (원래 상한: 시간당 X / 일일 Y)` 를 표시하고
    상한 숫자(`gpt_daily_limit`·`gpt_hourly_limit`)는 그대로 보존합니다. 구버전 서버에 `gpt_limits_bypass` 필드가 없으면 OFF·비활성·`미지원` 으로 표시합니다.
  - **저장 후 재조회**: POST 저장 성공 뒤 반드시 GET `/voice/ai/config` 를 다시 호출해 서버에 실제 적용된 최종값을 화면에 다시 반영합니다(재조회 실패 시 상태 줄에 표시).
    구버전 서버에는 `gpt_limits_bypass` 키를 보내지 않습니다(서버 `unknown_field` 거부 방지). 화면을 열면 서버 설정을 자동으로 한 번 읽어 상속·최종값을 바로 보여줍니다.
- `versionCode = 45`, `versionName = "3.5.2-diag-gpt-ui"` — v3.5.1 위 덮어쓰기(같은 고정 서명 키 `jini-release.jks`).
- 수치 검증: `checks/VoiceDiagnosticTest.kt`(신규 · JVM) + `checks/QuietWakePolicyTest.kt`(RMS 127~150 경계 케이스 보강 · JVM).

---

## v3.5.1-quiet-wake 변경 (2026-12-30 · `versionCode 44`) — 조용한 방(TV OFF) 작은 목소리 호출

- **배경**: v3.2.1~v3.5.0 은 배경 RMS < 50 일 때만 '조용한 방'으로 봤는데, 실제 거실 TV OFF 배경은 RMS 97~127 이라
  조용한 방 정책이 거의 켜지지 않았습니다. 또 `KeywordSpotter` 입력 정규화 기준이 `ambient×400`(배경 82 이상이면 32768 포화)이라
  조용한 방의 작은 목소리는 원본/32768 수준의 아주 작은 파형으로 모델에 들어갔습니다.
- **바꾼 것 (`QuietWakePolicy.kt` 신규 · `SherpaKwsWakeEngine.kt` 호출부만 교체)**
  - 배경 RMS 가 낮을수록 커지는 **완화 계수** `f` (≤130 → 1.0, 130~150 선형, ≥150 → 0.0)
  - 입력 정규화: 조용한 방은 `max(6800, framePeak)` (배경 기준선 제거) → 작은 목소리가 모델 입력 범위로 올라옴
    (배경 110·RMS 250 이면 정규화 RMS 0.0076 → 0.0900, +21.4dB)
  - 발화 프레임 한정 **소프트 게인**(최대 4배 · 상승 0.65/하강 0.35 평활 · `divisor×0.95/framePeak` 피크 클리핑 방지)
  - 최소 발화 RMS `100+2·amb` → `80+amb` (배경 110: 320 → 190), dB 게이트 `설정값−2.0dB` (최소 +2.0dB 바닥),
    피크 하한 `max(60, amb×2)` 최대 400 (배경 110: 400 → 220) — 모두 `f` 만큼만 적용
  - 배경 RMS ≥ 150(시끄러운 방/TV ON)·5초 배경 학습 전 구간은 v3.5.0 수식·판정과 **완전 동일** (48,000건 회귀 동일 확인)
  - 민감도 슬라이더(0.10~0.90 → threshold 0.45~0.075, 기본 0.75 → 0.125) · `KEYWORD_BOOST 2.0` · 설정 UI(GPT 스위치 포함) ·
    3.4.9 검색/문서(`DocumentName.java`) 모두 그대로입니다.
- 로그: 감지 시 조용한 방 완화가 적용되면 `… · 조용한 방 완화(+4.5dB · 최소 발화 190 · 피크≥220)` 를 덧붙입니다.
- `versionCode = 44`, `versionName = "3.5.1-quiet-wake"` — 3.5.0 위 덮어쓰기(같은 고정 서명 키).
- 수치 검증: `checks/QuietWakePolicyTest.kt`(JVM 실행, 124,945 검사 ALL PASS) · 실행 방법 `checks/run_quiet_wake_check.sh`.

---

## v3.1-kws 변경 (2026-12-28) — 전용 호출어 모드 + 실시간 자막 오버레이

- **호출 방식 선택 (설정 → 호출 방식)**
  - **전용 호출어 모드 (기본)**: `sherpa-onnx KeywordSpotter` + `kairess/ko-kws-zipformer-tiny` (int8 약 8.9MB, Apache 2.0)
    - 다운로드 파일 4개: `encoder.int8.onnx` (8,481,159 B) · `decoder.int8.onnx` (431,885 B) · `joiner.int8.onnx` (393,417 B) · `tokens.txt` (20,034 B) = 9,326,495 B
    - Hugging Face `kairess/ko-kws-zipformer-tiny` 에서 개별 파일로 순차 다운로드 → `filesDir/sherpa-kws` 에 저장
      (`AtomicBoolean` 중복 클릭 락 · 파일별 `.part` + Range 이어받기 · Content-Length/바이트 수 + **SHA-256** 검증 · `.ready` 마커 · `zip`/4개 파일 직접 선택도 지원)
    - **호출어 자동 변환**: 앱에 내장한 `assets/bpe.model` (27,393 B · SentencePiece unigram 2,000토큰 · 크기/SHA-256 검증)로
      설정의 호출어 목록을 BPE 토큰으로 바꿔 `keywords.txt` 를 자동 생성합니다.
      예) `뚱이 대답` → `▁ 뚱 이 ▁대 답 :2.0 #0.25 @뚱이대답` (민감도 슬라이더가 threshold 에 연동: 0.10→0.45 · 0.75(기본)→0.25 · 0.90→0.204)
    - v3.0/v2.6 음량 보호 유지: TV 연동 기준 발화(꺼짐 1800 / 켜짐 3000, 15초 폴링) · dB 게이트(기본 +6.5dB, 조용한 방 자동 통과) ·
      최소 피크 800 · 쿨다운(설정 기본 2.5초) · 소리 입력 0 자동 재연결(6→10→15초·최대 5회) · `[마이크]` 헬스 로그
    - 로그: `[KWS] 전용 호출어 모델 로드 완료 …` · `[KWS] 전용 호출어 대기 시작 …` · `[호출어] 감지! "뚱이대답" (전용 호출어 KeywordSpotter) · 발화=… · +…dB …`
  - **기존 자유 받아쓰기 모드**: v3.0 그대로 `OnlineRecognizer` + `streaming-zipformer-korean-2024-06-16` (약 132MB) · `WakeMatcher` 발음 유사 판정.
    모델 폴더 `filesDir/sherpa-korean` 과 경로·설정(`한국어 모델 다운로드`, `모델 파일 직접 선택`)은 그대로 유지됩니다.
- **실시간 자막·음량 오버레이 (`LiveMicOverlay` · `LiveTranscriptBus`)**
  - 설정 → 7번 항목의 **`실시간 자막 · 음량(RMS/dB) 오버레이 표시`** 체크박스(기본 켜짐) + **`오버레이 권한 허용`** 버튼.
  - 체크할 때 '다른 앱 위에 표시' 권한이 없으면 권한 설정 화면으로 안내합니다. 권한이 없거나 창 추가가 거부돼도 앱은 죽지 않고 오버레이만 생략됩니다.
  - 전용 호출어 모드에서는 호출 감지 배지(`호출 감지: …`)와 `듣는 중…` + RMS/dB 를, 자유 받아쓰기 모드에서는 실시간 전사 글자 + RMS/dB 를,
    대화 중에는 `SpeechRecognizer` 음량과 인식한 문장을 띄웁니다.
  - 원본 모듈의 `kotlinx-coroutines` StateFlow 대신 이 앱의 `AppState`/`LogBus` 와 같은 리스너 + 메인 Handler 방식으로 바꿔 의존성을 늘리지 않았습니다(API 이름 유지).
- **그대로 유지**: 앱 이름 `AI음성비서` · 8095 클라이언트 · WakeLock · 부팅 후 자동 시작(모드별 모델 준비 확인) · 마이크 자동 복구 · `[복사]` 로그 버튼 · 로그 스크롤 수정 · TV 연동.
- `versionCode = 19`, `versionName = "3.1-kws"`, 고정 서명 키 `jini-release.jks` 그대로 — v3.0/v3.1 위 1초 덮어쓰기.

---

## v3.0 변경 (2026-12-27) — `sherpa-onnx` 스트리밍 한국어 ASR 전용 엔진

- **엔진 교체**: `Vosk` 의존성(`com.alphacephei:vosk-android`, `net.java.dev.jna:jna`), `VoskWakeEngine.kt`, `VoskGrammar.kt`,
  Vosk 모델 다운로드·ZIP 선택 코드/화면을 **완전히 제거**했습니다.
  대신 **sherpa-onnx 2.0.4 Android AAR**(`app/libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar`, onnxruntime 정적 링크,
  `arm64-v8a` + `armeabi-v7a`)과 **`OnlineRecognizer` / `OnlineStream`** 으로 실시간 한국어 문장을 스트리밍 전사합니다.
- **모델**: `sherpa-onnx-streaming-zipformer-korean-2024-06-16` int8 세트 (약 132,455,211 B ≈ 126MB)
  - `encoder-epoch-99-avg-1.int8.onnx` (126,968,852 B)
  - `decoder-epoch-99-avg-1.int8.onnx` (2,844,692 B)
  - `joiner-epoch-99-avg-1.int8.onnx` (2,581,421 B)
  - `tokens.txt` (60,246 B)
  - APK에는 넣지 않고(용량) **Hugging Face 개별 파일 4개를 순차 다운로드**합니다 — tar.bz2 압축 해제 없음,
    파일별 진행률(%) · 실패 후 다시 누르면 **이미 받은 파일은 건너뛰고 받다 만 `.part` 파일은 Range 이어받기**.
    `AtomicBoolean` 락 · Content-Length/최종 크기 검증 · `tokens.txt` 형식 검증 포함.
  - **`모델 파일 직접 선택`** 버튼: 폰에 이미 받아 둔 파일 1~4개(한 번에 또는 한 개씩 여러 번) 또는 공식 배포본
    `sherpa-onnx-streaming-zipformer-korean-2024-06-16.tar.bz2` (bzip2+tar, Apache Commons Compress) / `.zip` 도 설치됩니다.
  - 설치가 끝나면 예전 **Vosk 모델 폴더(`filesDir/vosk-model`, 약 250MB)를 자동 정리**합니다.
- **호출어 판정 (`WakeMatcher` v3.0)**
  - 전사(partial/final)에서 공백·문장부호를 지우고 호출어가 **정확히 포함**되면 즉시.
  - 없으면 **발음 비교(한글 자모 분해 + 흔한 혼동 정리)** 로 비슷한 발음도 인정합니다:
    `동의대답` → `뚱이대답`(100%), `등 대답`(80%), `진이 나와` ≈ `지니나와`(80%) 같은 실측 전사 오차를 구제.
    된소리/거센소리→예사소리, `ㅐ/ㅔ`, `ㅚ/ㅙ/ㅞ`, `ㅟ/ㅢ`, `ㅜ/ㅡ→ㅗ`, `ㅑ→ㅏ`, 대표 받침음, **단어(공백) 창 단위** 비교.
  - 민감도 슬라이더 연동: `발음 유사도 기준 = 0.90 − (민감도 − 0.10) × (0.30 / 0.80)` → 기본 `0.75` = `0.656`, `0.90` = `0.60`.
  - 로그: **`[Sherpa] "들은 문장"`** (partial 은 문장이 바뀔 때만 · 최소 300ms 간격 · 설정의 `Sherpa 들은 문장 로그 표시` 토글 연동,
    무음 피크 < 1200 억제) + **`[호출어] 감지! "뚱이 대답" (전체: "…") — 중간인식|확정 · 정확 일치|발음 유사 N% · …`**.
- **그대로 유지 (v2.6)**:
  - **거실 삼성 TV 전원 연동** `GET /samsung/status` 15초 폴링 → TV 꺼짐 기준 발화 **1800** / 켜짐 **3000** / 실패 시 3000 폴백,
    `[TV연동]` 로그는 상태 변경 시 1줄.
  - 부분(partial) 즉시 감지: dB 게이트 ON 이면 `발화 RMS ≥ 현재 기준(1800↔3000)` + `배경 대비 +15.0dB 이상` + 쿨다운 2.5초.
    확정(final): 조용한 방(배경 RMS<300) 자동 통과, 아니면 `TV 대비 설정 dB(기본 +6.5dB)` 이상, 최소 피크 800,
    **5단어 초과 장문** 속 매칭은 `발화 ≥ 현재 기준 && +15.0dB` 인 강한 호출만 장문 예외 통과.
  - 부팅 후 마이크 10초 대기, 마이크 0 입력 자동 복구(6→10→15초·최대 5회), `[마이크]` 볼륨 헬스, `WakeLock`,
    dB 게이트 슬라이더(2.0~15.0dB·0.5 단위·기본 +6.5dB), `[복사]` 버튼, 로그 500줄, 중첩 스크롤 수정.
  - 앱 이름 `AI음성비서`, `versionCode = 18`, `versionName = "3.0"`, 고정 서명 키 `jini-release.jks`
    (SHA-256 `3C:B8:2C:26:…:8C:8A:E0:E8`) — v2.6 위 1초 덮어쓰기.
- **v2.6 이전 기록**: Vosk 기반 v2.6(`7d7ae4e`, 태그 `v2.6`)과 APK는 `_archive_downloads/AI음성비서-v2.6.apk` 에 그대로 보관.

---

## ZIP 안에 들어 있는 것

```
jini-voice/
├── README.md                  ← 지금 보는 문서
├── .github/workflows/build-apk.yml   ← GitHub Actions APK 자동 빌드
└── app/
    ├── libs/sherpa-onnx-static-link-onnxruntime-2.0.4.aar   ← sherpa-onnx Android AAR (Apache 2.0 · OnlineRecognizer + KeywordSpotter 포함)
    ├── build.gradle.kts (versionCode 19 / versionName "3.1-kws")
    └── src/main/assets/bpe.model   ← 호출어 BPE 토크나이저용 SentencePiece 모델 (27,393 B · kairess/ko-kws-zipformer-tiny)
    └── src/main/… (Kotlin 소스, 화면, 내장 종료음 lamp_end.mp3)
```

---

## 1단계 · APK 받기 (GitHub Actions)

1. 저장소 `cdjplay/jini-voice` → **Actions → APK 자동 빌드 → 최신 성공 실행 → Artifacts → `jini-voice-assistant-debug-apk`**
2. 받은 ZIP을 풀면 `app-debug.apk` — 이 APK는 빌드 서버에서 고정 키로 서명되면 그대로, 아니면 배포 전에
   `jini-release.jks`(alias `jini-release`)로 다시 서명합니다(`apksigner sign` → v2.6과 같은 인증서).

## 2단계 · 보조폰에 설치하고 설정 (약 5분, 1회)

### 2-1. 설치
1. `AI음성비서-v3.1-kws.apk` 를 보조폰으로 보냅니다. (카카오톡 **나와의 채팅**, Google 드라이브, USB 등)
2. 폰에서 파일을 눌러 설치 → **"출처를 알 수 없는 앱 설치"** 허용 → 설치 (Play 프로텍트가 뜨면 **검사 없이 설치**)
3. 앱 **`AI음성비서`** 를 엽니다 → **마이크** 권한 **허용**, **알림** 권한 **허용**
4. 기존 v3.0 / v2.6이 설치돼 있으면 **설정·로그·이미 받은 모델은 그대로 유지**되고 앱만 덮어써집니다.

### 2-2. 설정 화면에서 딱 한 번 입력
메인 화면의 **`설정`** 버튼을 누르고 아래를 채웁니다. (화면을 닫으면 자동 저장)

| 항목 | 넣을 값 |
|---|---|
| **8095 주소** | 기본값 `https://myhome8095.duckdns.org` 그대로 (다르면 수정) |
| **8095 토큰** | 기존에 쓰던 8095 토큰 붙여넣기 (가려서 저장됨) |
| **호출어 목록** | 기본값 `뚱이 대답, 지니야 나와, 둥이 대답, 지니 나와` — 쉼표로 원하는 호출어 추가/변경 |
| **민감도** | 기본 `0.75` — 낮추면 똑같이 발음해야, 높이면 비슷한 발음도 인정 (자유 받아쓰기: 발음 유사도 기준 0.10→0.90 … 0.75→0.656 … 0.90→0.60 · 전용 호출어: 문턱값 threshold 0.10→0.45 … 0.75→0.25 … 0.90→0.204) |
| **호출 방식** | **전용 호출어 모드**(기본 · KeywordSpotter · 약 8.9MB) / **기존 자유 받아쓰기 모드**(OnlineRecognizer · 약 132MB) |
| **실시간 자막 · 음량 오버레이** | 기본 켜짐 — `오버레이 권한 허용` 버튼으로 '다른 앱 위에 표시'를 허용해야 실제로 표시됩니다 |
| **쿨다운** | 기본 `2.5초` (한 번 잡은 뒤 중복 감지 방지) |
| **배경(TV) 대비 dB 게이트** | 켜기(기본) · 기준 슬라이더 `+2.0dB` ~ `+15.0dB` (0.5 단위, **기본 +6.5dB**). 조용한 방(배경 RMS 300 미만) 자동 통과 |
| **연속 대화 종료어** | 기본 `^(끝\|그만\|종료\|대화 끝\|대화 종료\|)$` 그대로 |
| **TTS 속도** | 기본 `1.0배` — 남성/여성 목소리는 **`남성/여성 보이스 선택`** 버튼(Android TTS 설정)에서 바꿈 |
| **종료음 재생** | 켜기(기본) — **`종료음 미리듣기`** 로 뾰로롱 50% 소리 확인 |
| **화면 꺼져도 계속 듣기** | 켜기(기본, WakeLock) |
| **재부팅·업데이트 후 자동 시작** | 켜기(기본) |
| **마이크 입력 방식** | 기본 일반 마이크(MIC) · 반응이 없으면 음성 인식용(VOICE_RECOGNITION) 시도 |
| **Sherpa 들은 문장 로그 표시** | 켜기(기본) — `[Sherpa] "들은 문장"` 진단 로그 |

### 2-3. 모델 다운로드 — 딱 1번!
1. 설정 화면 **3번 항목** → **`전용 호출어 모델 다운로드 (약 8.9MB · Wi-Fi 권장)`** → **받기** (전용 호출어 모드 · 기본)
   - Hugging Face `kairess/ko-kws-zipformer-tiny` 에서 파일 4개를 순차 다운로드하고, 크기 + SHA-256 해시를 검증한 뒤
     설정의 호출어로 `keywords.txt` 를 자동 생성합니다. 실패 후 다시 누르면 이어서 받습니다.
2. 자유 받아쓰기 모드로 바꿀 때만 설정 화면 **4번 항목** → **`한국어 모델 다운로드 (약 126MB · Wi-Fi 권장)`** → **받기**
   - Hugging Face `k2-fsa/sherpa-onnx-streaming-zipformer-korean-2024-06-16` 에서 파일 4개를 순차 다운로드합니다.
   - 화면에 `다운로드 2/4 · decoder-… 63% — 전체 45% (60MB / 126MB)` 처럼 표시됩니다.
   - 연결이 끊기면 다시 누르면 **이미 받은 파일은 건너뛰고** 받다 만 파일은 **이어서** 받습니다.
   - 다운로드가 안 되면 PC에서 위 Hugging Face 페이지의 4개 파일(또는 GitHub Release
     `sherpa-onnx-streaming-zipformer-korean-2024-06-16.tar.bz2`)을 받아 폰으로 복사한 뒤
     **`모델 파일 직접 선택`** 으로 고르면 됩니다(여러 개 한 번에 / 한 개씩 여러 번 모두 가능).
3. **`배터리 제한 해제`** 버튼 → 뜨는 창에서 **허용**
4. (오버레이를 쓸 때) 설정 화면 7번 항목 → **`오버레이 권한 허용 (설정 열기)`** → **다른 앱 위에 표시** 켜기
5. **`저장하고 닫기`** → 메인 화면에서 큰 **`시작`** 버튼
6. 알림바에 **`AI음성비서 · 듣는 중`** 이 상시 떠 있으면 준비 끝! (첫 시작 때 모델 로드에 몇 초 걸립니다 — `[KWS] 전용 호출어 모델 로드 완료 …` 또는 `[Sherpa] 모델 로드 완료 …`)

### 2-4. 첫 테스트
1. **`지금 바로 말하기`** 버튼 → "네" 소리 → **"복도등 꺼"** 라고 말하기 → 답이 들리면 성공!
2. 이어서 바로 **"거실등 켜"** 처럼 계속 말해도 됩니다(연속 대화).
3. **"끝"** 이라고 하거나 3번 연속 조용히 있으면 종료음이 나고 호출어 대기로 돌아갑니다.
4. 이제 **"뚱이 대답"** 이라고 불러 보세요 → 전용 호출어 모드라면 로그에 `[KWS] 전용 호출어 대기 시작 …` → `[호출어] 감지! "뚱이대답" (전용 호출어 KeywordSpotter) …` → "네" → 질문 → 답변 → "끝".
   (자유 받아쓰기 모드라면 `[Sherpa] "뚱이 대답"` → `[호출어] 감지! …`)
5. 오버레이 권한이 있으면 화면 위쪽에 호출 감지 배지 · `듣는 중…` · `RMS … | +… dB` 가 보입니다.
---

## 사용법 요약

```
[호출어 대기]  "뚱이 대답" (또는 "지니야 나와" 등 설정한 호출어)
      ↓
[대화]  "네" → 말하세요 → 8095가 답함 → 읽어줌 → 다시 듣기 …
      ↓
"끝" / "그만" / "종료" / (무음 3번째) → 종료음 → [호출어 대기]
```

- 알림바 버튼: **`일시 중지`**(다시 누르면 `다시 듣기`) · **`중지`**
- 메인 화면 **최근 대화 · 시스템 로그**: `[Sherpa]` 들은 문장, `[호출어]` 감지/보류, `[TV연동]`, `[마이크]`, `[인식]`, `[지니]` 응답.
  최대 **500줄**, 위로 올려 지난 로그를 볼 수 있고 **`복사`** 버튼으로 전체 로그를 클립보드에 복사합니다.
- 8095의 연속 대화 문맥은 앱이 만든 `session_id`로 이어집니다.

---

## 문제 해결

| 증상 | 해결 |
|---|---|
| 상태가 "모델 없음" (전용 호출어) | 설정 → **`전용 호출어 모델 다운로드`** (또는 `전용 호출어 모델 파일 직접 선택` · 약 8.9MB) |
| 상태가 "모델 없음" (자유 받아쓰기) | 설정 → **`한국어 모델 다운로드`** (또는 `모델 파일 직접 선택` · 약 132MB) |
| 오버레이가 안 보임 | 설정 → **오버레이 권한 허용** → '다른 앱 위에 표시' 켜기 · `실시간 자막 · 음량(RMS/dB) 오버레이 표시` 체크 확인 |
| 전용 호출어 모드에서 호출어가 건너뜀 | 로그 `[KWS] 모델 어휘로 바꿀 수 없어 건너뛴 호출어: …` — 한글 위주 호출어로 바꾸세요 (숫자·특수문자·외래어는 어휘에 없을 수 있음) |
| 다운로드 실패 | 다시 **`한국어 모델 다운로드`** — 받은 파일은 건너뛰고 이어서 받습니다. 계속 안 되면 PC에서 받아 **`모델 파일 직접 선택`** |
| 401 오류 | 설정 → **8095 토큰** 다시 붙여넣기 |
| "연결하지 못했어요" | 보조폰 Wi-Fi 확인, 8095 주소가 `https://…` 인지 확인 |
| 호출어를 잘 못 잡음 | 로그 `[Sherpa]` 줄에서 실제로 어떻게 전사됐는지 확인 → 설정 **민감도**를 0.8~0.9로 올리거나, 전사된 발음을 호출어 목록에 추가 (예: `뚱이 대답, 동의대답, 둥이 대답`) |
| 호출어가 자꾸 오작동 | **민감도**를 낮추고 **쿨다운**을 3~4초로, **TV 대비 데시벨 기준**을 올림(8~10dB) |
| 호출어를 불러도 반응이 없음 | 로그에 전사는 뜨는데 `중간인식 보류 — 발화 부족 (발화=… < 3000)` 이면 TV가 켜져 있어 기준이 3000입니다 — 조금 더 크게 부르거나 TV를 끄면 1800으로 자동 완화. 8095 토큰이 없으면 `/samsung/status` 조회가 실패해 항상 3000으로 동작합니다 |
| "네" 이후 말을 못 알아들음 | 조용한 곳에서 또박또박, 8095 Wi-Fi 상태 확인. 로그 창의 `[인식]` 줄 확인 |
| 앱이 몇 시간 뒤 멈춘 듯 | 서비스는 30초마다 점검해 호출어 엔진을 자동 재시작합니다. 그래도 이상하면 알림의 **중지 → 시작** |
| 재부팅 후 안 켜짐 | 앱을 한 번 열어 **시작** 눌러 주세요. (안드로이드 14 이상은 첫 실행 후에만 자동 시작 허용) |
| 알림이 사라짐 | 설정 → 앱 → AI음성비서 → **배터리 → 제한 없음**, 알림 허용 확인 |
| TTS 목소리 변경 | 설정 → **남성/여성 보이스 선택** → 삼성 TTS → 음성 선택 |
| `[Sherpa]` 로그가 너무 많음 | 설정 → **Sherpa 들은 문장 로그 표시** 끄기 (감지·보류 로그는 유지) |
| TV 소리가 커도 정말 커야 부르면 반응 | **TV 대비 데시벨 기준** 슬라이더를 내립니다(최소 +2.0dB) |
| 폰 저장 공간 | 전용 호출어 모델 약 8.9MB (`filesDir/sherpa-kws`) + 자유 받아쓰기 모델 약 126MB (`filesDir/sherpa-korean`) · 예전 Vosk 모델(약 250MB)은 자유 받아쓰기 모델 설치 완료 시 자동 정리 |

---

## 참고

- **TV 꺼짐 알림**: 기존 MacroDroid **`TV꺼짐알림`** 웹훅 매크로는 이 앱과 별개로 그대로 동작합니다.
- **비밀값**: 8095 토큰은 폰 앱 내부 저장소에만 저장됩니다. 소스·ZIP·GitHub에는 어떤 비밀값도 들어 있지 않습니다.
- **APK에 모델을 넣지 않았습니다**: APK를 가볍게 유지하려고 모델은 앱 첫 설정 때 1회 내려받습니다.
  (APK에는 sherpa-onnx 네이티브 라이브러리 `arm64-v8a` + `armeabi-v7a` 만 들어갑니다 — `x86` 계열 제외)
- **사용 라이브러리**(모두 무료 오픈소스):
  - sherpa-onnx 2.0.4 Android AAR — `sherpa-onnx-static-link-onnxruntime-2.0.4.aar` (Apache 2.0, onnxruntime 정적 링크 · `OnlineRecognizer` + `KeywordSpotter`)
  - 한국어 모델 `sherpa-onnx-streaming-zipformer-korean-2024-06-16` (int8, Apache 2.0, Hugging Face `k2-fsa`)
  - 전용 호출어 모델 `kairess/ko-kws-zipformer-tiny` (int8, Apache 2.0, Hugging Face `kairess`) + 내장 `bpe.model` (같은 저장소, Apache 2.0)
  - Apache Commons Compress 1.26.2 — tar.bz2 선택 설치용 (Apache 2.0)
  - AndroidX / Material Components (Apache 2.0)
- **스레드/권한 흐름**: `VoiceService`(포그라운드, `foregroundServiceType="microphone"`) · `BootReceiver`(부팅·업데이트 후 자동 시작) ·
  `WakeLock`(화면 꺼짐 대비) · 30초 헬스체크 + 오류 시 지수 백오프(2초→최대 120초) 자동 재시작.
- **sherpa-onnx 설정**: `OnlineRecognizer` · `FeatureConfig(16000Hz, 80-dim mel, dither 0)` · `modelType "zipformer"` ·
  `greedy_search` · `maxActivePaths 4` · `numThreads 2` · endpoint 규칙 (rule1 2.4s 비무음, rule2 1.2s 무음, rule3 20s 장문) ·
  `16kHz 모노 PCM16` 0.1초 프레임 스트리밍.

© 2026 · AI음성비서 v3.1-kws (sherpa-onnx KeywordSpotter + streaming-zipformer-korean)
