package com.jini.voice

import android.content.Context
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.SystemClock
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.util.Locale
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** v1.7: Vosk result[] 단어 하나 — 단어 원문과 확률(0.0~1.0) */
data class GrammarWord(val word: String, val conf: Double)

/** v1.7: 인정 구문(호출어 토큰 시퀀스)이 result[] 단어 배열 안에서 연속으로 등장한 구간 */
data class PhraseMatch(
    val phrase: String,           // 설정 호출어 구문 (예: "지니 대답")
    val tokenIndex: Int,          // 단어 배열에서 시작 위치
    val tokenCount: Int,          // 구문 토큰 수
    val avgConfPct: Double?,      // 구간 단어 확률 평균 (0~100)
    val minConfPct: Double?,      // 구간 단어 확률 최솟값 (0~100)
    val wholeTextMatch: Boolean   // 앞뒤에 다른 단어가 하나도 없는 전체 일치
)

/**
 * v1.6: Vosk 확정 결과(JSON) 해석 결과.
 * - maxAlternatives(0) + setWords(true) 이면 result[].conf (0.0~1.0 진짜 단어 확률)가 온다 → avgWordConfPct 가 주 판정 점수
 * - alternatives[0].confidence 는 0~1 확률이 아니라 비정규화 누적값(146, 206…)이라 폴백으로만 쓰고 원값을 로그에 남긴다
 * - v1.7: result[].word 목록(words)도 함께 담아 연속 부분 구문 매칭에 쓴다
 */
data class GrammarResult(
    val text: String,
    val wordConfs: List<Double>,
    val altConfidence: Double,
    val wordCount: Int,
    val words: List<GrammarWord> = emptyList()
) {
    val hasWordConf: Boolean get() = wordConfs.isNotEmpty()
    val avgWordConfPct: Double? get() = if (wordConfs.isEmpty()) null else wordConfs.sum() / wordConfs.size * 100.0
    val minWordConfPct: Double? get() = if (wordConfs.isEmpty()) null else wordConfs.minOrNull()!! * 100.0
    val fallbackScore: Double? get() =
        if (wordConfs.isEmpty() && !altConfidence.isNaN()) altConfidence / Math.max(1, wordCount) else null
    val score: Double get() = avgWordConfPct ?: fallbackScore ?: Double.NaN
}

/**
 * Vosk 오프라인 한국어 인식으로 호출어를 기다리는 엔진.
 * - AudioRecord(16kHz·모노·PCM16) → Recognizer.acceptWaveForm
 * - partial / text 결과를 콜백(onText)으로 올려보낸다 (Vosk 스레드에서 호출됨)
 * - 모델은 서비스가 끝날 때까지 한 번만 메모리에 올린다 (release() 호출 시 해제)
 * - v1.1 진단: Vosk 가 들은 말을 [Vosk] 로그로 남기고(설정으로 끌 수 있음),
 *   마이크 입력 피크를 첫 2초 뒤 1회 + 이후 15초마다 점검해 상태가 바뀔 때만 [마이크] 로그로 남긴다.
 * - v1.2 호출어 전용 모드(Grammar, 기본 ON):
 *   검색 범위를 호출어 구문 + 공백 변형 + "[unk]" 로 제한한다. 모델 사전에 없는 호출어는
 *   VoskGrammar 가 걸러서(또는 비슷한 사전 단어로 대체) Grammar 를 만들고, 만들 수 없거나
 *   생성이 실패하면 [호출어] "Grammar 모드 실패 → 일반 모드로 전환: ..." 로그를 남기고 일반 모드로 폴백한다.
 *   이 모델은 [unk] 거부가 동작하지 않아(사전에 [unk] 없음) 다른 말도 호출어 단어로 바뀌므로,
 *   Grammar 모드에서는 확정(final) 결과만, 호출어 구문과 맞고 + 신뢰 점수가 기준 이상일 때만 감지한다.
 * - v1.6 TV 오탐 근본 차단:
 *   · VoskGrammar 가 TV 흡수용 decoy 단어 45~55개를 검색 그래프에 함께 넣고, 확정 결과는 인정 구문과
 *     완전히 같을 때만 통과시킨다(decoy 가 섞인 TV 문장 거부).
 *   · Recognizer 는 setMaxAlternatives(0) + setWords(true) — MBR 결과의 words[].conf(0.0~1.0)를 받아
 *     평균을 0~100 점수로 쓴다. (alternatives[0].confidence 는 0~1 확률이 아닌 비정규화 누적값 146·206…)
 * - v1.7 앞뒤 잡음 허용 + TV 대비 dB 게이트:
 *   · v1.6 의 "전체 문장 완전 일치" 대신 result[] 단어 시퀀스에서 인정 구문 토큰이 연속으로 등장하는
 *     구간(예: "아니 지니 대답 그래" 속 "지니 대답")을 찾아, 그 구간의 평균 확률 ≥ 기준(minScore) +
 *     최소 단어 확률 ≥ 45% 이면 통과시킨다.
 *   · 최근 5초 프레임 RMS 의 25th percentile 을 배경(TV) 추정치로 두고, 발화 구간 최대 RMS 와의
 *     상대 데시벨 deltaDb = 20·log10(발화 / max(배경, 100)) 이 기준(설정값 이상)이어야 통과한다
 *     (배경 RMS < 300 인 조용한 방은 자동 통과). 로그에는 항상 "+X.XdB (배경=AAA / 발화=BBB)"를 붙인다.
 *   · utterPeak < 1200 인 무음·저음량 구간에서는 [Vosk] [전용] 진단 로그를 찍지 않는다.
 * - v1.8 조절 가능한 dB 기준:
 *   · v1.7 하드코딩(+4.0dB)을 없애고 설정값(Settings.dbGateDeltaDb, 설정 화면 슬라이더 2.0~15.0dB · 0.5 단위,
 *     기본 +6.5dB)을 쓴다. 시작 로그와 무시 로그에 실제 설정값(+6.5dB)을 표기한다.
 * - v1.9 실측 로그 기반 TV 오탐 2줄 차단:
 *   · 장문 속 부분일치 차단(MAX_PARTIAL_WORDS = 5): 전체 문장(result[]) 단어 수가 5개를 넘으면
 *     (예: TV 14단어 문장 속 "뚱이 대답") 부분일치를 즉시 거부한다. 완전 일치(단어 수 == 호출어 구문,
 *     예: 2단어 "뚱이 대답")는 그대로 통과한다.
 *   · 최소 발화 음량 가드(MIN_UTTERANCE_RMS): dB 게이트 ON 일 때는 조용한 방(배경<300 자동통과)
 *     이라도 발화 RMS 가 이 값 미만이면 즉시 거부한다. (v2.3: 2500 → 0 으로 꺼서 v1.8처럼 작은 목소리도 통과)
 * - v2.0 장문 속 강한 진짜 호출 예외 통과:
 *   · TV 가 앞에서 떠들던 직후에는 진짜 호출어도 앞쪽 TV 단어가 붙어 19~25단어 장문이 된다
 *     (실측 15:37:13 25단어 · 발화 6,862 · +25.8dB / 15:39:05 19단어 · 발화 9,416 · +29.4dB).
 *   · 장문 속 부분일치라도 dB 게이트 ON 이고 utterRms >= LONG_PARTIAL_OVERRIDE_MIN_RMS(3000, v2.6) +
 *     deltaDb >= LONG_PARTIAL_OVERRIDE_MIN_DELTA_DB(+15.0dB) 이면 '장문 강한 호출 예외 통과'로 허용한다.
 *     (로그: [호출어] [전용] 장문 예외 통과 "{phrase}" — 단어 {N}개 · 발화={utt} · +{delta}dB (배경={bg}))
 *   · 그 외(발화 < 3000 또는 +15dB 미만 또는 dB 게이트 OFF)는 기존대로 장문 속 부분일치 거부
 *     (TV 오탐 15:25:51 14단어 · 발화 1,419 는 100% 차단 유지).
 * - v2.1 중간 인식(partial)에서 강한 진짜 호출 즉시 깨우기:
 *   · 실측 15:53:05 partial "뚱이 대답" → 1초 뒤 확정 "오늘 그래서" 로 TV 소리에 덮여 사라짐.
 *     (15:55:08 8단어 "… 뚱이 대답" · 15:55:43 3단어 "오고 뚱이 대답" 도 확정 전에 TV 가 덮음)
 *   · partial 결과 JSON 의 partial 텍스트에서도 findContiguousPhrase 와 같은 규칙(연속 구문)으로 호출어를 찾는다.
 *     partial 에는 단어별 conf 가 없으므로 확률 점수 대신 안전 조건을 모두 만족할 때만 즉시 깨운다:
 *       dB 게이트 ON · utterRms >= PARTIAL_INSTANT_MIN_RMS(3000, v2.6) · deltaDb >= PARTIAL_INSTANT_MIN_DELTA_DB(+15.0dB)
 *       · 쿨다운(설정 기본 2.5초) 준수 — 단어 수 제한 없음(8단어 partial 도 구출, 약한 TV 1,419 는 차단).
 *   · 통과 로그: [호출어] [전용] 중간인식 즉시 통과 "{phrase}" (전체: "{partial}") — 발화={utt} · +{delta}dB (배경={bg})
 *   · 보류 로그(발화 >= 1000 일 때 한 발화 구간 1줄): [호출어] [전용] 중간인식 보류 "{phrase}" — 발화 부족 (발화={utt} < 3000, +{delta}dB)
 *   · 같은 문장의 확정(final) 결과가 뒤따라 와도 쿨다운(기본 2.5초) 안에는 확정 경로에서도 중복으로 깨우지 않는다.
 * - v2.2 중간인식 즉시 · 장문 예외 발화 RMS 기준 4000 → 2800 정밀 하향:
 *   · 실측 16:17:19 진짜 호출 partial "뚱이 대답" 발화 3,407(+30.6dB) · 16:10:46 중간인식 발화 3,523(+23.8dB) 이
 *     4,000 기준에서 보류됨 (TV 오탐 15:25:51 발화 1,419 와 진짜 호출 사이 — 1,419 << 2,800 << 3,407).
 *   · PARTIAL_INSTANT_MIN_RMS · LONG_PARTIAL_OVERRIDE_MIN_RMS 를 2800 으로 낮췄다.
 *     deltaDb >= +15.0dB · 쿨다운 2.5초 · MIN_UTTERANCE_RMS 2500 · MAX_PARTIAL_WORDS 5 는 그대로.
 * - v2.3 v1.8 개방성 + v2.2 즉시 중간인식 결합:
 *   · MIN_UTTERANCE_RMS = 0 — 확정 경로에서 최소 발화 2500 바닥을 없애 v1.8처럼 조용한 방의 작은 목소리도 통과.
 *   · PARTIAL_INSTANT_MIN_RMS · LONG_PARTIAL_OVERRIDE_MIN_RMS = 1800 — 1,800 이상의 작은/보통 목소리도
 *     partial 즉시 깨우기 + 장문 예외 통과 (TV 오탐 1,419 는 그대로 차단).
 *   · deltaDb >= +15.0dB · 쿨다운 2.5초 · MAX_PARTIAL_WORDS 5 · 앱 이름 AI음성비서 · dB 슬라이더 · [복사] · 500줄 · 스크롤 수정 유지.
 * - v2.6 실측 로그 기반 TV 오탐 2건 차단 (상수 2개만 1800 → 3000):
 *   · v2.5 실측: "내일 대답" 0건(완벽 해결) · 그래도 TV 오탐 2건 — 18:09:22 발화 2,665 "그래 뚱이 대답" ·
 *     18:10:16 발화 2,573 "하고 여기 뚱이 대답" 이 1,800 기준에서 통과됨.
 *   · 주인님 진짜 호출: 18:08:10 발화 7,630 · 18:08:57 발화 4,972 · 16:17:19 발화 3,407 · 16:10:46 발화 3,523.
 *   · (2,665 TV) << 3,000 (기준) << 3,407 (주인님) — PARTIAL_INSTANT_MIN_RMS · LONG_PARTIAL_OVERRIDE_MIN_RMS = 3000.
 *   · 그대로 유지: MIN_UTTERANCE_RMS = 0 · deltaDb >= +15.0dB · 쿨다운 2.5초 · MAX_PARTIAL_WORDS 5 · VoskGrammar "내일" 제거 48개.
 * - v2.6 거실 삼성 TV 전원 연동 자동 전환 (15초 폴링):
 *   · GET {baseUrl}/samsung/status (Bearer 토큰 · connect 2초 · read 3초) 로 TV 전원을 조회한다.
 *   · ok == true · power == "on" → tvOn = true → 기준 발화 3000 (TV 오탐 차단)
 *   · ok == true · power == "off" | "standby" (대소문자 무시) → tvOn = false → 기준 발화 1800 (작은 호출 즉시 통과)
 *   · 최초 기본값 · 조회 실패 시 안전 기본값 3000 (유효한 직전 상태가 있으면 유지, 3회 연속 실패 시 3000 폴백)
 *   · 상태가 바뀔 때만 로그 1줄: [TV연동] 거실 TV 켜짐 → 기준 발화 3000 (TV 오탐 차단)
 *                                 [TV연동] 거실 TV 꺼짐 → 기준 발화 1800 (작은 호출 즉시 통과)
 *   · 조회 오류는 오류 구간 최초 1회 또는 상태 전환 시에만 1줄 (15초마다 도배 금지 — 스팸 0)
 *   · 보류·통과 로그는 현재 동적 기준값(currentMinRms)을 그대로 찍는다 (예: 발화=2665 < 3000)
 */
class VoskWakeEngine(
    private val context: Context,
    private val onText: (text: String, isFinal: Boolean, score: Int) -> Unit,
    private val onError: (message: String) -> Unit
) {
    companion object {
        const val SAMPLE_RATE = 16000
        private const val FRAME_SAMPLES = 1600 // 0.1초
        private const val HEARD_LOG_MIN_INTERVAL_MS = 600L // partial 로그 최소 간격
        private const val MIC_HEALTH_FIRST_DELAY_MS = 2000L // 녹음 시작 후 첫 점검
        private const val MIC_HEALTH_INTERVAL_MS = 15000L // 이후 점검 간격

        // ── v1.5: 소리 입력 0 자동 재연결 ──
        // 피크가 0 인 상태가 연속으로 지속되면 AudioRecord 를 stop/release 후 다시 연다.
        // 재연결까지 기다리는 무음 지속 시간(백오프): 6초 → 10초 → 15초(이후 동일), 무음 구간당 최대 5회.
        private const val ZERO_MIC_WAIT_FIRST_MS = 6000L   // 첫 감지: 연속 6초(첫 건강 점검 2초 + 추가 4초)
        private const val ZERO_MIC_WAIT_SECOND_MS = 10000L // 두 번째: 10초
        private const val ZERO_MIC_WAIT_MAX_MS = 15000L    // 세 번째부터: 15초
        private const val ZERO_MIC_MAX_ATTEMPTS = 5        // 한 번의 무음 구간당 최대 재연결 횟수
        private const val MIC_REOPEN_PAUSE_MS = 300L       // release 후 다시 열기 전 잠깐 쉬는 시간

        /**
         * v1.6: 민감도 → 기준 점수 연동. Vosk MBR 단어별 확률(words[].conf, 0.0~1.0)의 평균을
         * 0~100 으로 환산한 점수(avgWordConfPct)와 비교한다.
         * 기준 = 70 + ((0.55 - 민감도) * 50) → 0.45→75, 0.55→70, 0.75→60 (v1.5 기본값 0.75)
         * (민감도를 올리면 기준이 낮아져 잘 잡고, 내리면 기준이 높아져 TV 잡음을 철저히 막는다)
         */
        fun grammarMinScore(sensitivity: Float): Int =
            (70f + ((0.55f - sensitivity.coerceIn(0.1f, 0.9f)) * 50f)).roundToInt().coerceIn(40, 95)

        /** v1.4: 발화 구간 최대 피크(음량) 최소 기준 — 이보다 작으면 무음/초저소음으로 거부 */
        const val GRAMMAR_MIN_PEAK = 800

        // ── v1.7: TV 대비 상대 음량(dB) 게이트 + 연속 부분 구문 매칭 ──
        // v1.8: 기준 dB 는 더 이상 하드코딩하지 않는다 — 설정값(Settings.dbGateDeltaDb, 기본 +6.5dB · 2.0~15.0dB) 사용
        /** 배경 RMS 가 이보다 작으면 TV 없는 조용한 방으로 보고 dB 게이트 자동 통과 */
        const val DB_GATE_QUIET_AMBIENT_RMS = 300.0
        /** 구간 단어 최소 확률 가드(%) — 평균이 기준 이상이어도 한 단어가 이보다 낮으면 거부 */
        const val MIN_WORD_CONF_PCT = 45.0
        /** 최근 5초 배경 추적 창 (0.1초 프레임 50개) */
        const val AMBIENT_WINDOW_FRAMES = 50
        /** utterPeak 이 이보다 작으면 [Vosk] [전용] 진단 로그를 찍지 않는다 (무음 헛소리 억제) */
        const val QUIET_LOG_SUPPRESS_PEAK = 1200

        // ── v1.9: 실측 로그 기반 TV 오탐 차단 ──
        /** v1.9: 부분일치를 인정하는 최대 전체 단어 수 — 이보다 긴 문장(예: TV 14단어 속 "뚱이 대답")은 즉시 거부 */
        const val MAX_PARTIAL_WORDS = 5
        /** v2.3: v1.8처럼 최소 발화 바닥 제거 (2500 → 0) — 조용한 방(배경<300 자동통과)의 작은 목소리도 통과 */
        const val MIN_UTTERANCE_RMS = 0

        // ── v2.0: 장문 속 강한 진짜 호출 예외 통과 ──
        /** v2.6: 장문 속 부분일치라도 이 발화 RMS 이상이면 강한 진짜 호출로 보고 예외 허용 (TV 켜짐/기본값 3000, 꺼짐이면 1800 동적 전환) */
        const val LONG_PARTIAL_OVERRIDE_MIN_RMS = 3000
        /** v2.0: 장문 예외에 필요한 배경 대비 최소 상대 음량 dB (실측 진짜 호출 +25.8~+38.9dB vs TV +21.0dB) */
        const val LONG_PARTIAL_OVERRIDE_MIN_DELTA_DB = 15.0

        // ── v2.1: 중간 인식(partial) 강한 진짜 호출 즉시 깨우기 ──
        /** v2.6: partial 즉시 통과에 필요한 최소 발화 RMS (TV 켜짐/기본값 3000, 꺼짐이면 1800 동적 전환) */
        const val PARTIAL_INSTANT_MIN_RMS = 3000
        /** v2.1: partial 즉시 통과에 필요한 배경 대비 최소 상대 음량 dB */
        const val PARTIAL_INSTANT_MIN_DELTA_DB = 15.0
        /** v2.1: '중간인식 보류' 로그를 남기는 최소 발화 RMS — 이보다 작으면 조용히 스킵 (로그 폭주 방지) */
        const val PARTIAL_SKIP_LOG_MIN_RMS = 1000.0

        // ── v2.6: 거실 삼성 TV 전원 연동 자동 전환 ──
        /** v2.6: 거실 TV 켜짐/기본값(조회 실패 포함) → 기준 발화 3000 (TV 오탐 차단) */
        const val TV_ON_MIN_RMS = 3000
        /** v2.6: 거실 TV 꺼짐(off/standby) → 기준 발화 1800 (작은 호출 즉시 통과) */
        const val TV_OFF_MIN_RMS = 1800
        /** v2.6: TV 전원 상태 폴링 주기 (15초) */
        const val TV_STATUS_POLL_INTERVAL_MS = 15000L
        /** v2.6: 연속 실패가 이 횟수에 도달하면 안전 기본값 3000으로 폴백 */
        const val TV_STATUS_MAX_FAILURES = 3

        private const val WS_REGEX = "\\s+"

        /** v1.6: Vosk 확정 결과 JSON 에서 텍스트와 단어별 확률(result[].conf), alternatives confidence 를 읽는다.
         *  v1.7: result[].word 목록(words, GrammarWord)도 함께 읽는다. */
        fun parseGrammarResult(resultJson: String): GrammarResult {
            val obj = try {
                JSONObject(resultJson)
            } catch (t: Throwable) {
                return GrammarResult("", emptyList(), Double.NaN, 0)
            }
            var text = obj.optString("text", "")
            var altConf = Double.NaN
            val alts = obj.optJSONArray("alternatives")
            if (alts != null && alts.length() > 0) {
                val a = alts.optJSONObject(0)
                if (a != null) {
                    if (text.isBlank()) text = a.optString("text", "")
                    if (a.has("confidence")) altConf = a.optDouble("confidence", Double.NaN)
                }
            }
            val confs = ArrayList<Double>()
            val words = ArrayList<GrammarWord>()
            val res = obj.optJSONArray("result")
            if (res != null) {
                for (i in 0 until res.length()) {
                    val w = res.optJSONObject(i) ?: continue
                    val word = w.optString("word", "")
                    val c = if (w.has("conf")) w.optDouble("conf", Double.NaN) else Double.NaN
                    if (!c.isNaN()) confs.add(c)
                    // v1.7: 연속 부분 구문 매칭용 단어 목록 ([unk]·문장부호만 있는 토큰은 뺀다)
                    val cleanedWord = VoskGrammar.cleanCandidate(word)
                    if (cleanedWord.isNotEmpty() && WakeMatcher.normalize(cleanedWord).isNotEmpty()) {
                        words.add(GrammarWord(cleanedWord, c))
                    }
                }
            }
            val wc = if (res != null && res.length() > 0) res.length() else text.trim().split(Regex(WS_REGEX)).count { it.isNotEmpty() }
            return GrammarResult(text, confs, altConf, wc, words)
        }

        /** v2.1: Vosk partial 결과 JSON 에서 partial 텍스트("partial")를 읽는다. */
        fun parsePartialText(partialJson: String): String {
            return try {
                JSONObject(partialJson).optString("partial", "")
            } catch (t: Throwable) {
                ""
            }
        }

        private fun fmt(v: Double, digits: Int): String =
            if (v.isNaN()) "?" else String.format(Locale.US, "%." + digits + "f", v)

        /** v1.6: 로그용 점수 상세 — 평균·최솟값(0~100%)과 단어별 raw conf(0.0~1.0)를 함께 표기 */
        fun scoreDetail(r: GrammarResult): String {
            val avg = r.avgWordConfPct
            val min = r.minWordConfPct
            val fb = r.fallbackScore
            val sb = StringBuilder()
            if (avg != null && min != null) {
                sb.append("단어 확률 평균 ").append(fmt(avg, 0)).append("% · 최소 ").append(fmt(min, 0)).append("%")
                sb.append(" · 단어 ").append(r.wordConfs.size).append("개")
                sb.append(" · raw conf ").append(r.wordConfs.joinToString(", ") { fmt(it, 2) })
                if (!r.altConfidence.isNaN()) sb.append(" · alternatives confidence ").append(fmt(r.altConfidence, 1))
            } else if (fb != null) {
                sb.append("단어 확률 없음 → 폴백 점수 ").append(fmt(fb, 0))
                sb.append(" (alternatives confidence ").append(fmt(r.altConfidence, 1))
                sb.append(" / 단어 ").append(r.wordCount).append("개 · 비정규화 누적값)")
            } else {
                sb.append("점수 정보 없음")
            }
            return sb.toString()
        }

        // ───────────────────────── v1.7: 연속 부분 구문 매칭 + 상대 dB 게이트 ─────────────────────────

        /**
         * v1.7: result[] 단어 배열에서 인정 구문(호출어 토큰 시퀀스, 예: ["지니","대답"])이
         * 연속으로 등장하는 구간을 찾는다. 앞뒤에 다른 TV/decoy 단어가 붙어 있어도 구간만 맞으면 찾는다.
         * 반환값의 avgConfPct / minConfPct 는 그 구간 단어들만의 확률(0~100)이다.
         */
        fun findContiguousPhrase(plan: VoskGrammar.Plan, r: GrammarResult): PhraseMatch? {
            val words: List<GrammarWord> = if (r.words.isNotEmpty()) {
                r.words.filter { WakeMatcher.normalize(it.word).isNotEmpty() }
            } else {
                // result[] 단어가 없으면 text 토큰으로 대체 (확률은 순서가 맞으면 wordConfs 에서 가져온다)
                r.text.trim().split(Regex(WS_REGEX)).filter { it.isNotEmpty() }
                    .mapIndexed { i, w -> GrammarWord(w, r.wordConfs.getOrElse(i) { Double.NaN }) }
                    .filter { WakeMatcher.normalize(it.word).isNotEmpty() }
            }
            if (words.isEmpty()) return null
            val norms = words.map { WakeMatcher.normalize(it.word) }
            val candNorm = WakeMatcher.normalize(r.text)
            var best: PhraseMatch? = null
            for (entry in plan.acceptEntries) {
                val toks = entry.trim().split(Regex(WS_REGEX)).map { WakeMatcher.normalize(it) }.filter { it.isNotEmpty() }
                if (toks.size < 2 || norms.size < toks.size) continue
                for (start in 0..(norms.size - toks.size)) {
                    var same = true
                    for (j in toks.indices) {
                        if (norms[start + j] != toks[j]) {
                            same = false
                            break
                        }
                    }
                    if (!same) continue
                    val confs = (start until start + toks.size).map { words[it].conf }.filter { !it.isNaN() }
                    val avg = if (confs.isEmpty()) null else confs.sum() / confs.size * 100.0
                    val min = if (confs.isEmpty()) null else (confs.minOrNull() ?: 0.0) * 100.0
                    val whole = (start == 0 && toks.size == norms.size) || candNorm == WakeMatcher.normalize(entry)
                    val m = PhraseMatch(entry, start, toks.size, avg, min, whole)
                    if (betterPhraseMatch(m, best)) best = m
                }
            }
            return best
        }

        /** 같은 결과에서 여러 구간·구문이 맞으면 확률 평균 → 최솟값 → 토큰 수 → 앞선 위치 순으로 고른다 */
        private fun betterPhraseMatch(a: PhraseMatch, b: PhraseMatch?): Boolean {
            if (b == null) return true
            val ac = a.avgConfPct ?: -1.0
            val bc = b.avgConfPct ?: -1.0
            if (ac != bc) return ac > bc
            val am = a.minConfPct ?: -1.0
            val bm = b.minConfPct ?: -1.0
            if (am != bm) return am > bm
            if (a.tokenCount != b.tokenCount) return a.tokenCount > b.tokenCount
            return a.tokenIndex < b.tokenIndex
        }

        /** v1.7: 발화 구간 RMS 가 배경 RMS 보다 얼마나 큰지(dB) — 20·log10(발화 / max(배경, 100)) */
        fun relativeDb(utterRms: Double, ambientRms: Double): Double {
            val ambient = Math.max(ambientRms, 100.0)
            val utter = Math.max(utterRms, 1.0)
            return 20.0 * log10(utter / ambient)
        }

        /** v1.7: 로그용 dB 표기 — 항상 "+X.XdB (배경=AAA / 발화=BBB)" 형태 */
        fun dbDetail(deltaDb: Double, ambientRms: Double, utterRms: Double): String =
            String.format(Locale.US, "%+.1fdB (배경=%.0f / 발화=%.0f)", deltaDb, ambientRms, utterRms)

        /**
         * v1.9: 판정 대상 전체 문장의 단어 수 — findContiguousPhrase 와 같은 단어 목록 기준.
         * result[] 단어가 있으면 정규화 가능한 단어 수, 없으면 text 토큰 수.
         */
        fun totalWordCount(r: GrammarResult): Int {
            if (r.words.isNotEmpty()) return r.words.count { WakeMatcher.normalize(it.word).isNotEmpty() }
            return r.text.trim().split(Regex(WS_REGEX)).count { it.isNotEmpty() && WakeMatcher.normalize(it).isNotEmpty() }
        }

        /** v1.7: 최근 5초 프레임 RMS 배열에서 25th percentile(배경 소음 추정)을 구한다 */
        fun ambientPercentile(samples: DoubleArray, count: Int): Double {
            val n = count.coerceIn(0, samples.size)
            if (n <= 0) return 0.0
            val arr = samples.copyOfRange(0, n)
            arr.sort()
            val idx = (n / 4).coerceIn(0, n - 1)
            return arr[idx]
        }
    }

    private var model: Model? = null
    private var recognizer: Recognizer? = null
    private var thread: Thread? = null

    @Volatile
    private var running = false

    @Volatile
    private var session = 0

    @Volatile
    private var record: AudioRecord? = null

    /** 지금 돌고 있는 인식기가 Grammar(호출어 전용) 모드인지 — 감지된 텍스트를 VoiceService 가 어떻게 다룰지 결정 */
    @Volatile
    private var grammarActive = false

    /** v2.6: 현재 적용 중인 동적 기준 발화 RMS — 거실 TV 켜짐/기본 3000, 꺼짐 1800 (TV연동 폴러가 갱신) */
    @Volatile
    private var currentMinRms: Int = PARTIAL_INSTANT_MIN_RMS

    /** v2.6: TV 전원 상태 폴링 스레드 (데몬 · stop() 시 종료) */
    @Volatile
    private var tvPoller: Thread? = null

    /** v2.6: 마지막으로 로그에 남긴 TV 상태 (같은 상태는 engine 재시작 후에도 다시 로그하지 않는다) */
    @Volatile
    private var lastLoggedTvOn: Boolean? = null

    fun isGrammarActive(): Boolean = grammarActive

    @Synchronized
    private fun ensureModel(): Model {
        val existing = model
        if (existing != null) return existing
        if (!ModelManager.isReady(context)) throw IllegalStateException("한국어 모델이 아직 없어요")
        LibVosk.setLogLevel(LogLevel.WARNINGS)
        val loaded = Model(ModelManager.modelDir(context).absolutePath)
        model = loaded
        return loaded
    }

    /** 설정에 따른 AudioRecord 입력 소스 (기본 MIC, 설정에서 VOICE_RECOGNITION 으로 변경 가능) */
    private fun audioSource(): Int =
        if (Settings.micSource(context) == Settings.MIC_SOURCE_VOICE) {
            MediaRecorder.AudioSource.VOICE_RECOGNITION
        } else {
            MediaRecorder.AudioSource.MIC
        }

    private fun audioSourceLabel(): String = Settings.micSourceLabel(Settings.micSource(context))

    fun start() {
        stop()
        running = true
        grammarActive = false
        currentMinRms = PARTIAL_INSTANT_MIN_RMS // v2.6: 시작 시 안전 기본값 3000 (첫 조회는 폴러가 즉시)
        val mySession = ++session
        val worker = Thread {
            var reported = false
            try {
                val m = ensureModel()

                // ── v1.2: 호출어 전용 모드(Grammar) 인식기 준비 (실패 시 안전 폴백) ──
                // v1.4: 기준 점수를 민감도 슬라이더와 연동 (0.55→75, 0.40→84, 0.70→66)
                val config = Settings.get(context)
                val sensitivity = config.sensitivity
                val minScore = grammarMinScore(sensitivity)
                val dbGateEnabled = config.dbGateEnabled // v1.7: 배경(TV) 대비 dB 게이트
                val dbGateDeltaDb = config.dbGateDeltaDb // v1.8: 설정 슬라이더 기준 dB (기본 +6.5dB, 2.0~15.0dB)
                // v2.6: 거실 삼성 TV 전원 상태 폴링 시작 (듣는 동안 15초마다 · stop() 시 종료)
                startTvStatusPoller(config.baseUrl, config.token, mySession)
                var grammarRec: Recognizer? = null
                var planHolder: VoskGrammar.Plan? = null
                if (Settings.grammarOnly(context)) {
                    val plan = VoskGrammar.planFor(ModelManager.modelDir(context), Settings.wakeWords(context))
                    if (!plan.vocabAvailable) {
                        LogBus.add("호출어", "Grammar 모드 실패 → 일반 모드로 전환: " + (plan.reason ?: "모델 사전을 읽지 못했어요"))
                    } else if (plan.grammar.isEmpty()) {
                        LogBus.add("호출어", "Grammar 모드 실패 → 일반 모드로 전환: " + (plan.reason ?: "호출어가 모델 사전에 없어요"))
                    } else {
                        try {
                            val g = Recognizer(m, SAMPLE_RATE.toFloat(), plan.grammarJson)
                            // v1.6: maxAlternatives(0) 이면 MBR 결과에 단어별 확률(result[].conf, 0.0~1.0)이 온다.
                            // (maxAlternatives > 0 의 alternatives[0].confidence 는 0~1 확률이 아니라 비정규화 누적값 146·206…)
                            g.setMaxAlternatives(0)
                            g.setWords(true)
                            grammarRec = g
                            planHolder = plan
                            LogBus.add(
                                "호출어",
                                "호출어 전용 모드(Grammar) 시작 — " + plan.summary() +
                                    " · 기준 점수 " + minScore +
                                    " (민감도 " + String.format(Locale.US, "%.2f", sensitivity) + " 연동 · 단어별 확률 평균 0~100)" +
                                    " · 확정 결과 + 강한 중간인식(연속 부분일치)" +
                                    " · 최소 단어 확률 " + MIN_WORD_CONF_PCT.roundToInt() + "%" +
                                    " · dB 게이트 " + (if (dbGateEnabled) {
                                        "ON(+" + String.format(Locale.US, "%.1f", dbGateDeltaDb) + "dB, 배경<" +
                                            DB_GATE_QUIET_AMBIENT_RMS.roundToInt() + " 자동통과)"
                                    } else {
                                        "OFF"
                                    }) +
                                    " · 최소 발화 " + MIN_UTTERANCE_RMS + " · 부분일치 최대 " + MAX_PARTIAL_WORDS + "단어" +
                                    " · 장문 예외 발화≥TV연동(꺼짐" + TV_OFF_MIN_RMS + "/켜짐" + TV_ON_MIN_RMS +
                                    "·현재 " + currentMinRms + ")·+" +
                                    String.format(Locale.US, "%.1f", LONG_PARTIAL_OVERRIDE_MIN_DELTA_DB) + "dB" +
                                    " · 중간인식 즉시(발화≥TV연동(꺼짐" + TV_OFF_MIN_RMS + "/켜짐" + TV_ON_MIN_RMS +
                                    "·현재 " + currentMinRms + ")·+" +
                                    String.format(Locale.US, "%.1f", PARTIAL_INSTANT_MIN_DELTA_DB) + "dB)"
                            )
                            if (plan.acceptEntries.isEmpty()) {
                                LogBus.add(
                                    "호출어",
                                    "2단어 호출어 없음 — 설정에서 '뚱이 대답'·'둥이 대답'·'비서 대답'처럼 " +
                                        "4음절 이상 2단어 호출어를 넣어 주세요 (1단어 단독은 오탐 방지를 위해 깨우지 않아요)"
                                )
                            }
                        } catch (t: Throwable) {
                            LogBus.add("호출어", "Grammar 모드 실패 → 일반 모드로 전환: " + (t.message ?: t.javaClass.simpleName))
                            grammarRec = null
                            planHolder = null
                        }
                    }
                }
                val grammarPlan: VoskGrammar.Plan? = planHolder
                val usedGrammar = grammarRec != null && grammarPlan != null
                val rec: Recognizer = grammarRec ?: run {
                    LogBus.add("호출어", "일반 모드(오픈 어휘) 인식기 시작")
                    Recognizer(m, SAMPLE_RATE.toFloat())
                }
                grammarActive = usedGrammar
                recognizer = rec

                val source = audioSource()
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT
                )
                val bufBytes = Math.max(minBuf, FRAME_SAMPLES * 2 * 4)

                // v1.5: AudioRecord 열기를 함수로 빼서 자동 재연결에서도 같은 설정으로 다시 열 수 있게 함
                fun openMic(): AudioRecord? {
                    val a = AudioRecord(
                        source,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO,
                        AudioFormat.ENCODING_PCM_16BIT,
                        bufBytes
                    )
                    if (a.state != AudioRecord.STATE_INITIALIZED) {
                        try {
                            a.release()
                        } catch (t2: Throwable) {
                            // 무시
                        }
                        return null
                    }
                    return a
                }

                val firstAr = openMic()
                if (firstAr == null) {
                    reported = true
                    running = false
                    onError("마이크를 열 수 없어요 (다른 앱이 마이크를 쓰고 있거나 권한이 없어요)")
                    return@Thread
                }
                var ar: AudioRecord = firstAr
                record = ar
                LogBus.add("마이크", "입력 시작 — " + audioSourceLabel() + " 16kHz 모노")
                ar.startRecording()
                val frame = ShortArray(FRAME_SAMPLES)
                var lastPartial = ""

                // ── [들은 말] 로그 상태 (일반 모드) ──
                var lastLoggedText = ""
                var lastLoggedAt = 0L

                // ── [전용] 로그 상태 (Grammar 모드) ──
                var lastGrammarLogged = ""
                var lastGrammarLoggedAt = 0L
                var lastGrammarSeen = ""
                // v1.4: 1단어 단독 후보 무시 로그 도배 방지 (같은 문구 5초에 1번)
                var lastSingleIgnoreText = ""
                var lastSingleIgnoreAt = 0L
                // v1.4: 현재 발화 구간 최대 피크 (확정 결과 때 소리 크기 문턱 검사에 사용)
                var utterPeak = 0

                // ── v1.7: 최근 5초 배경(TV) RMS 추적 + 발화 구간 최대 RMS ──
                var utterRmsMax = 0.0
                val rmsWindow = DoubleArray(AMBIENT_WINDOW_FRAMES)
                var rmsWindowPos = 0
                var rmsWindowCount = 0

                // ── v2.1: 중간(partial) 강한 호출 즉시 감지 상태 ──
                val cooldownMs = (config.cooldownSec * 1000f).toLong() // 설정 기본 2.5초 (1.0~5.0초)
                var lastWakeEmitAt = 0L        // 마지막으로 호출어를 통과시켜 onText 를 올린 시각 (elapsedRealtime)
                var partialSkipLogged = false  // 한 발화 구간에서 '중간인식 보류' 로그는 1줄만

                fun pushFrameRms(r: Double) {
                    rmsWindow[rmsWindowPos] = r
                    rmsWindowPos = (rmsWindowPos + 1) % AMBIENT_WINDOW_FRAMES
                    if (rmsWindowCount < AMBIENT_WINDOW_FRAMES) rmsWindowCount++
                }

                // 최근 5초 프레임 RMS 의 25th percentile — TV·공기 소음의 '바닥' 추정치
                fun currentAmbientRms(): Double = ambientPercentile(rmsWindow, rmsWindowCount)

                // ── [마이크] 볼륨 헬스 상태 ──
                val startedAt = SystemClock.elapsedRealtime()
                var nextMicCheckAt = startedAt + MIC_HEALTH_FIRST_DELAY_MS
                var windowPeak = 0
                var lastMicState = -1 // -1 아직 모름, 0 무음, 1 정상

                // ── v1.5: 소리 입력 0 자동 재연결 상태 ──
                var zeroSinceAt = 0L        // 이번 무음 구간이 시작된 시각 (피크>0 이 들어오면 0 으로 리셋)
                var zeroRetryAttempts = 0   // 이번 무음 구간에서 시도한 재연결 횟수 (정상 소리 들어오면 0 으로 리셋)
                var zeroGaveUp = false      // 이번 무음 구간에서 5회를 다 써서 재연결을 멈춘 상태

                fun logHeard(text: String, isFinal: Boolean) {
                    if (!Settings.voskLog(context)) return
                    val now = SystemClock.elapsedRealtime()
                    if (isFinal) {
                        lastLoggedText = ""
                        lastLoggedAt = now
                        LogBus.add("Vosk", "\"" + text + "\" (확정)")
                        return
                    }
                    if (text == lastLoggedText) return
                    if (now - lastLoggedAt < HEARD_LOG_MIN_INTERVAL_MS) return
                    lastLoggedText = text
                    lastLoggedAt = now
                    LogBus.add("Vosk", "\"" + text + "\"")
                }

                // Grammar 모드 로그: [unk] 는 cleanCandidate 에서 사라지므로 도배되지 않고, 실제 후보만 남긴다
                // v1.6: decoy 가 섞인 TV 문장이 [Vosk] 진단 로그를 도배하지 않게 확정·부분 모두 최소 600ms 간격으로만 남긴다.
                // v1.7: utterPeak < 1200(무음·저음량)이면 [Vosk] [전용] 헛소리 로그를 찍지 않는다.
                fun logGrammar(raw: String, isFinal: Boolean, peak: Int, parsed: GrammarResult? = null) {
                    if (peak < QUIET_LOG_SUPPRESS_PEAK) return
                    if (!Settings.voskLog(context)) return
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastGrammarLoggedAt < HEARD_LOG_MIN_INTERVAL_MS) return
                    if (!isFinal && raw == lastGrammarLogged) return
                    lastGrammarLogged = raw
                    lastGrammarLoggedAt = now
                    if (isFinal) {
                        var line = "[전용] \"" + raw + "\" (확정)"
                        if (parsed != null) line += " · " + scoreDetail(parsed)
                        LogBus.add("Vosk", line)
                    } else {
                        LogBus.add("Vosk", "[전용] \"" + raw + "\"")
                    }
                }

                fun handleGrammarPartial(
                    rawPartial: String,
                    plan: VoskGrammar.Plan,
                    peak: Int,
                    utterRms: Double,
                    ambientRms: Double,
                    dbGateEnabled: Boolean
                ) {
                    val cand = VoskGrammar.cleanCandidate(rawPartial)
                    if (cand.isEmpty() || cand == lastGrammarSeen) return
                    lastGrammarSeen = cand
                    logGrammar(cand, false, peak)
                    if (!running || session != mySession) return

                    // v2.1: 중간 인식(partial)에서 강한 진짜 호출 즉시 감지.
                    //   실측 15:53:05 partial "뚱이 대답" → 1초 뒤 확정은 TV 에 덮여 사라짐.
                    //   15:55:08 8단어 "… 뚱이 대답" · 15:55:43 3단어 "오고 뚱이 대답" 도 확정 전에 덮임.
                    //   partial 에는 단어별 conf 가 없으므로 findContiguousPhrase 와 같은 규칙으로 구문을 찾고,
                    //   안전 조건(dB 게이트 ON · 발화 RMS ≥ 3000 · 배경 대비 +15.0dB 이상 · 쿨다운)을
                    //   모두 만족할 때만 즉시 깨운다 — 단어 수 제한은 두지 않는다(약한 TV 1,419 는 그대로 차단).
                    val partialResult = GrammarResult(cand, emptyList(), Double.NaN, 0)
                    val match = findContiguousPhrase(plan, partialResult) ?: return
                    val deltaDb = relativeDb(utterRms, ambientRms)
                    val now = SystemClock.elapsedRealtime()
                    val uttText = String.format(Locale.US, "%.0f", utterRms)
                    val deltaText = String.format(Locale.US, "%+.1f", deltaDb)
                    val bgText = String.format(Locale.US, "%.0f", ambientRms)

                    // 1) dB 게이트 ON 일 때만 중간인식 즉시 감지를 적용한다 (기본 ON)
                    if (!dbGateEnabled) return

                    // 2) 발화 음량 가드 — utterRms ≥ currentMinRms(현재 동적 기준값) 이고 배경 대비 deltaDb ≥ +15.0dB
                    val minRms = currentMinRms // v2.6: 거실 TV 상태에 따른 동적 기준 (켜짐 3000 / 꺼짐 1800)
                    val strongPartial = utterRms >= minRms.toDouble() &&
                        deltaDb >= PARTIAL_INSTANT_MIN_DELTA_DB
                    if (!strongPartial) {
                        // 로그 폭주 방지: 발화가 어느 정도 들릴 때(≥1000)만, 한 발화 구간에 1줄만
                        if (!partialSkipLogged && utterRms >= PARTIAL_SKIP_LOG_MIN_RMS) {
                            partialSkipLogged = true
                            val why = if (utterRms < minRms.toDouble()) {
                                "발화 부족 (발화=" + uttText + " < " + minRms + ", " + deltaText + "dB)"
                            } else {
                                "배경 대비 음량 부족 (" + deltaText + "dB < +" +
                                    String.format(Locale.US, "%.1f", PARTIAL_INSTANT_MIN_DELTA_DB) + "dB, 발화=" +
                                    uttText + " · 배경=" + bgText + ")"
                            }
                            LogBus.add("호출어", "[전용] 중간인식 보류 \"" + match.phrase + "\" — " + why)
                        }
                        return
                    }

                    // 3) 쿨다운 — 방금 깨운 호출 뒤 쿨다운(기본 2.5초) 안에는 다시 깨우지 않는다
                    //    (같은 문장의 final 이 뒤따라 와도 중복 실행 0회)
                    if (lastWakeEmitAt != 0L && now - lastWakeEmitAt < cooldownMs) {
                        val leftSec = (cooldownMs - (now - lastWakeEmitAt)) / 1000.0
                        LogBus.add(
                            "호출어",
                            "[전용] 중간인식 보류 \"" + match.phrase + "\" — 쿨다운 (남은 " +
                                String.format(Locale.US, "%.1f", leftSec) + "초)"
                        )
                        return
                    }

                    // 통과 — 즉시 깨운다 (partial 에는 확률 점수가 없으므로 score = -1)
                    lastWakeEmitAt = now
                    partialSkipLogged = true
                    LogBus.add(
                        "호출어",
                        "[전용] 중간인식 즉시 통과 \"" + match.phrase + "\" (전체: \"" + cand + "\") — 발화=" +
                            uttText + " · " + deltaText + "dB (배경=" + bgText + ") · 기준 발화 " + minRms
                    )
                    onText(match.phrase, true, -1)
                }

                fun handleGrammarFinal(
                    resultJson: String,
                    plan: VoskGrammar.Plan,
                    minScore: Int,
                    peak: Int,
                    utterRms: Double,
                    ambientRms: Double
                ) {
                    lastGrammarSeen = ""
                    val parsed = parseGrammarResult(resultJson)
                    val cand = VoskGrammar.cleanCandidate(parsed.text)
                    if (cand.isEmpty()) return
                    logGrammar(cand, true, peak, parsed)
                    if (!running || session != mySession) return

                    // v1.7: 배경(TV) 대비 상대 데시벨 — 항상 로그에 "+X.XdB (배경=AAA / 발화=BBB)"
                    val deltaDb = relativeDb(utterRms, ambientRms)
                    val dbText = dbDetail(deltaDb, ambientRms, utterRms)
                    val quietRoom = ambientRms < DB_GATE_QUIET_AMBIENT_RMS

                    // v1.7: result[] 단어 시퀀스에서 호출어 토큰이 연속으로 등장하는 구간 찾기
                    val match = findContiguousPhrase(plan, parsed)
                    if (match == null) {
                        // v1.6: decoy 단어만 나온 TV 문장, 호출어가 연속으로 없는 문장은 [호출어] 감지/무시 로그를
                        //      아예 찍지 않는다 (voskLog=true 면 [Vosk] 진단 로그로만 남는다).
                        //      1단어 호출어 단독(예: "지니")만 예전처럼 5초에 1번 이유를 알려 준다.
                        val candNorm = WakeMatcher.normalize(cand)
                        if (plan.excludedSingles.any { WakeMatcher.normalize(it) == candNorm }) {
                            val now = SystemClock.elapsedRealtime()
                            if (cand != lastSingleIgnoreText || now - lastSingleIgnoreAt >= 5000L) {
                                lastSingleIgnoreText = cand
                                lastSingleIgnoreAt = now
                                LogBus.add(
                                    "호출어",
                                    "[전용] 후보 무시 \"" + cand + "\" — 1단어 단독(2단어 구문만 인정) · " +
                                        scoreDetail(parsed) + " · " + dbText + " / 기준 " + minScore
                                )
                            }
                        }
                        return
                    }

                    // v2.1: 쿨다운 — 중간인식 즉시 깨우기(또는 직전 호출) 뒤 쿨다운 안에는 같은 문장의 확정 결과가 와도
                    //       중복으로 깨우지 않는다 (기본 2.5초 · 설정 슬라이더 1.0~5.0초)
                    val nowEmit = SystemClock.elapsedRealtime()
                    if (lastWakeEmitAt != 0L && nowEmit - lastWakeEmitAt < cooldownMs) {
                        val leftSec = (cooldownMs - (nowEmit - lastWakeEmitAt)) / 1000.0
                        LogBus.add(
                            "호출어",
                            "[전용] 쿨다운 무시 \"" + match.phrase + "\" (전체: \"" + cand + "\") — 방금 호출 후 " +
                                String.format(Locale.US, "%.1f", leftSec) + "초 남음"
                        )
                        return
                    }

                    // v1.9: TV 장문 오탐 차단 — 전체 문장(result[])이 최대 5단어를 넘으면 '장문 속 부분일치'로 즉시 거부.
                    //       완전 일치(단어 수 == 호출어 구문 단어 수, 예: "뚱이 대답" 2단어)는 그대로 통과한다.
                    // v2.0: 다만 dB 게이트 ON 이고 발화가 충분히 크며(≥3000, v2.6) 배경 대비 +15.0dB 이상이면
                    //       TV 단어가 앞에 붙은 진짜 호출로 보고 '장문 예외 통과'로 허용한다.
                    //       (실측 25단어 6,862 · +25.8dB / 19단어 9,416 · +29.4dB 통과 · TV 14단어 1,419 차단)
                    val totalWords = totalWordCount(parsed)
                    // v2.6: TV연동 동적 기준 — 거실 TV 켜짐 3000 / 꺼짐 1800
                    val minRms = currentMinRms
                    if (totalWords > MAX_PARTIAL_WORDS && totalWords > match.tokenCount) {
                        val strongLongCall = dbGateEnabled &&
                            utterRms >= minRms.toDouble() &&
                            deltaDb >= LONG_PARTIAL_OVERRIDE_MIN_DELTA_DB
                        if (strongLongCall) {
                            LogBus.add(
                                "호출어",
                                "[전용] 장문 예외 통과 \"" + match.phrase + "\" — 단어 " + totalWords +
                                    "개 · 발화=" + String.format(Locale.US, "%.0f", utterRms) +
                                    " · " + String.format(Locale.US, "%+.1f", deltaDb) + "dB (배경=" +
                                    String.format(Locale.US, "%.0f", ambientRms) + ") · 기준 발화 " + minRms
                            )
                        } else {
                            // v2.6: 거부 사유에 현재 동적 기준값(currentMinRms)을 그대로 찍는다 (예: 발화=2665 < 3000)
                            val longWhy = when {
                                !dbGateEnabled -> "dB 게이트 꺼짐"
                                utterRms < minRms.toDouble() ->
                                    "발화=" + String.format(Locale.US, "%.0f", utterRms) + " < " + minRms
                                else ->
                                    "배경 대비 음량 부족 (" + String.format(Locale.US, "%+.1f", deltaDb) + "dB < +" +
                                        String.format(Locale.US, "%.1f", LONG_PARTIAL_OVERRIDE_MIN_DELTA_DB) + "dB)"
                            }
                            LogBus.add(
                                "호출어",
                                "[전용] 후보 무시 \"" + match.phrase + "\" — 장문 속 부분일치 (단어 " + totalWords +
                                    "개 > 최대 " + MAX_PARTIAL_WORDS + "개 · " + longWhy + ") · " + scoreDetail(parsed) + " · " + dbText
                            )
                            return
                        }
                    }

                    // v1.7: 판정 점수는 연속 구간 단어들의 평균 확률(0~100), 최솟값(minWordConfPct)도 가드
                    val avgPct: Double? = match.avgConfPct ?: parsed.avgWordConfPct
                    val minPct: Double? = match.minConfPct ?: parsed.minWordConfPct
                    val hasWordConf = avgPct != null && minPct != null
                    val scoreValue: Double = when {
                        hasWordConf -> avgPct!!
                        !parsed.score.isNaN() -> parsed.score
                        else -> Double.NaN
                    }
                    val scoreInt = if (scoreValue.isNaN()) -1 else scoreValue.roundToInt()
                    val pctText: String = if (hasWordConf) {
                        "확률 " + fmt(avgPct!!, 0) + "%(최소 " + fmt(minPct!!, 0) + "%)"
                    } else if (!scoreValue.isNaN()) {
                        "폴백 점수 " + fmt(scoreValue, 0)
                    } else {
                        "확률 ?"
                    }
                    val label: String = if (match.wholeTextMatch) {
                        "\"" + match.phrase + "\""
                    } else {
                        "\"" + match.phrase + "\" (전체: \"" + cand + "\")"
                    }

                    // 1) 최소 음량 (v1.4)
                    if (peak < GRAMMAR_MIN_PEAK) {
                        LogBus.add(
                            "호출어",
                            "[전용] 후보 무시 " + label + " — 소리 너무 작음(피크=" + peak + ") · " + pctText + " · " + dbText
                        )
                        return
                    }

                    // 2) 확률 점수: 구간 평균 ≥ 기준(minScore) + 최소 단어 확률 ≥ 45% (v1.7)
                    val scoreOk: Boolean = when {
                        !scoreValue.isNaN() && hasWordConf -> avgPct!! >= minScore && minPct!! >= MIN_WORD_CONF_PCT
                        !scoreValue.isNaN() -> scoreValue >= minScore
                        else -> true
                    }
                    if (!scoreOk) {
                        val why: String = when {
                            hasWordConf && avgPct!! < minScore ->
                                pctText + " < 기준 " + minScore
                            hasWordConf ->
                                "최소 단어 확률 " + fmt(minPct!!, 0) + "% < 45% (평균 " + fmt(avgPct!!, 0) + "% ≥ 기준 " + minScore + ")"
                            else ->
                                "점수 " + scoreInt + " < 기준 " + minScore
                        }
                        LogBus.add("호출어", "[전용] 후보 무시 " + label + " — " + why + " · " + dbText)
                        return
                    }

                    // 3) v1.7: 배경(TV) 대비 상대 dB 게이트 — 조용한 방(배경 RMS<300)은 자동 통과
                    //    v1.8: 기준은 설정값 dbGateDeltaDb (기본 +6.5dB, 슬라이더 2.0~15.0dB)
                    if (dbGateEnabled && !quietRoom && deltaDb < dbGateDeltaDb) {
                        LogBus.add(
                            "호출어",
                            "[전용] 후보 무시 " + label + " — TV 대비 음량 부족 (" +
                                String.format(Locale.US, "%+.1f", deltaDb) + "dB < +" +
                                String.format(Locale.US, "%.1f", dbGateDeltaDb) + "dB) · " + pctText +
                                " ≥ 기준 " + minScore + " · " + dbText
                        )
                        return
                    }

                    // 4) v2.3: 최소 발화 음량 가드 — v1.8처럼 0(꺼짐)이라 조용한 방(배경<300 자동통과)의 작은 목소리도 통과
                    if (dbGateEnabled && utterRms < MIN_UTTERANCE_RMS.toDouble()) {
                        LogBus.add(
                            "호출어",
                            "[전용] 후보 무시 " + label + " — 발화 음량 부족 (발화=" +
                                String.format(Locale.US, "%.0f", utterRms) + " < 최소 " + MIN_UTTERANCE_RMS +
                                ", 배경=" + String.format(Locale.US, "%.0f", ambientRms) + ") · " + pctText +
                                " ≥ 기준 " + minScore
                        )
                        return
                    }

                    val gateNote = when {
                        !dbGateEnabled -> " · dB 게이트 꺼짐"
                        quietRoom -> " · 조용한 방 자동 통과"
                        else -> ""
                    }
                    val passKind = if (match.wholeTextMatch) "통과" else "부분일치 통과"
                    LogBus.add(
                        "호출어",
                        "[전용] " + passKind + " " + label + " — " + pctText + " ≥ 기준 " + minScore +
                            " · " + dbText + gateNote
                    )
                    lastWakeEmitAt = SystemClock.elapsedRealtime()
                    onText(match.phrase, true, scoreInt)
                }

                while (running && session == mySession) {
                    val n = ar.read(frame, 0, frame.size)
                    if (n < 0) {
                        reported = true
                        onError("마이크 읽기 오류 (" + n + ")")
                        break
                    }
                    if (n == 0) continue

                    // 이번 프레임의 피크(절댓값 최대)와 RMS 계산 (v1.7)
                    var framePeak = 0
                    var sumSq = 0.0
                    for (i in 0 until n) {
                        val v = frame[i].toInt()
                        val a = if (v < 0) -v else v
                        if (a > framePeak) framePeak = a
                        sumSq += v.toDouble() * v.toDouble()
                    }
                    if (framePeak > windowPeak) windowPeak = framePeak

                    if (framePeak > utterPeak) utterPeak = framePeak

                    // v1.7: 프레임 RMS → 최근 5초 배경 창(25th percentile)과 발화 구간 최대 RMS 추적
                    val frameRms = sqrt(sumSq / n.coerceAtLeast(1))
                    pushFrameRms(frameRms)
                    if (frameRms > utterRmsMax) utterRmsMax = frameRms

                    val accepted = rec.acceptWaveForm(frame, n)
                    if (accepted) {
                        lastPartial = ""
                        if (usedGrammar && grammarPlan != null) {
                            handleGrammarFinal(rec.getResult(), grammarPlan, minScore, utterPeak, utterRmsMax, currentAmbientRms())
                        } else {
                            val text = JSONObject(rec.getResult()).optString("text", "")
                            if (text.isNotBlank() && running && session == mySession) {
                                logHeard(text, true)
                                onText(text, true, -1)
                            }
                        }
                        utterPeak = 0 // v1.4: 다음 발화 구간은 새로 잰다
                        utterRmsMax = 0.0 // v1.7: 다음 발화 구간 RMS 도 새로 잰다
                        partialSkipLogged = false // v2.1: 새 발화 구간 — 중간인식 보류 로그 다시 허용
                    } else {
                        if (usedGrammar && grammarPlan != null) {
                            val partial = parsePartialText(rec.getPartialResult())
                            if (partial.isNotBlank() && running && session == mySession) {
                                handleGrammarPartial(
                                    partial, grammarPlan, utterPeak, utterRmsMax, currentAmbientRms(), dbGateEnabled
                                )
                            }
                        } else {
                            val partial = JSONObject(rec.getPartialResult()).optString("partial", "")
                            if (partial.isNotBlank() && running && session == mySession) {
                                // 로그는 600ms 간격·같은 문자열 중복 금지로 도배를 막는다
                                logHeard(partial, false)
                                if (partial != lastPartial) {
                                    lastPartial = partial
                                    onText(partial, false, -1)
                                }
                            }
                        }
                    }

                    // ── v1.5: 소리 입력 0 자동 재연결 ──
                    // 정상 피크(>0)가 한 번이라도 들어오면 카운터 리셋, 0 인 상태가 계속되면
                    // 6초 → 10초 → 15초 간격으로 AudioRecord 를 번거롭게 닫고 다시 연다 (최대 5회).
                    val now = SystemClock.elapsedRealtime()
                    if (framePeak > 0) {
                        zeroSinceAt = 0L
                        if (zeroRetryAttempts > 0) {
                            LogBus.add("마이크", "소리 입력 회복 (피크=" + framePeak + ") — 자동 재연결 카운터 초기화")
                            zeroRetryAttempts = 0
                        }
                        zeroGaveUp = false
                    } else {
                        if (zeroSinceAt == 0L) zeroSinceAt = now
                        if (!zeroGaveUp) {
                            val zeroFor = now - zeroSinceAt
                            val waitMs = when (zeroRetryAttempts) {
                                0 -> ZERO_MIC_WAIT_FIRST_MS
                                1 -> ZERO_MIC_WAIT_SECOND_MS
                                else -> ZERO_MIC_WAIT_MAX_MS
                            }
                            if (zeroFor >= waitMs) {
                                if (zeroRetryAttempts >= ZERO_MIC_MAX_ATTEMPTS) {
                                    zeroGaveUp = true
                                    LogBus.add(
                                        "마이크",
                                        "소리 입력 0 계속 — 자동 재연결 " + ZERO_MIC_MAX_ATTEMPTS +
                                            "회 뒤 잠시 멈춥니다 (소리가 들어오면 다시 재시도)"
                                    )
                                } else {
                                    zeroRetryAttempts++
                                    LogBus.add(
                                        "마이크",
                                        "소리 입력 0 지속 → 자동 재연결 시도 (" + zeroRetryAttempts + "/" + ZERO_MIC_MAX_ATTEMPTS + ")"
                                    )
                                    record = null
                                    try {
                                        ar.stop()
                                    } catch (t: Throwable) {
                                        // 무시
                                    }
                                    try {
                                        ar.release()
                                    } catch (t: Throwable) {
                                        // 무시
                                    }
                                    try {
                                        Thread.sleep(MIC_REOPEN_PAUSE_MS)
                                    } catch (e: InterruptedException) {
                                        Thread.currentThread().interrupt()
                                    }
                                    if (!running || session != mySession) break
                                    val fresh = openMic()
                                    if (fresh == null) {
                                        reported = true
                                        onError("마이크를 다시 열 수 없어요 (다른 앱이 마이크를 쓰고 있거나 권한이 없어요)")
                                        break
                                    }
                                    ar = fresh
                                    record = fresh
                                    fresh.startRecording()
                                    // 다시 열었으니 새 프레임부터 새로 잽니다
                                    utterPeak = 0
                                    utterRmsMax = 0.0
                                    windowPeak = 0
                                    lastMicState = -1
                                    zeroSinceAt = SystemClock.elapsedRealtime()
                                    nextMicCheckAt = zeroSinceAt + MIC_HEALTH_FIRST_DELAY_MS
                                    LogBus.add("마이크", "입력 다시 시작 — " + audioSourceLabel() + " 16kHz 모노 (자동 재연결 " + zeroRetryAttempts + "/" + ZERO_MIC_MAX_ATTEMPTS + ")")
                                    continue
                                }
                            }
                        }
                    }

                    // 마이크 입력 볼륨 헬스: 첫 2초 뒤 1회 + 이후 15초마다, 상태가 바뀔 때만 로그
                    if (now >= nextMicCheckAt) {
                        val state = if (windowPeak <= 0) 0 else 1
                        if (state != lastMicState) {
                            lastMicState = state
                            if (state == 0) {
                                LogBus.add("마이크", "소리 입력 0 (다른 앱 점유/무음 가능)")
                            } else {
                                LogBus.add("마이크", "정상 (피크=" + windowPeak + ")")
                            }
                        }
                        windowPeak = 0
                        nextMicCheckAt = now + MIC_HEALTH_INTERVAL_MS
                    }
                }
            } catch (err: Throwable) {
                if (running && session == mySession) {
                    reported = true
                    onError(err.message ?: err.javaClass.simpleName)
                }
            } finally {
                val ar = record
                record = null
                try {
                    ar?.stop()
                } catch (t: Throwable) {
                    // 무시
                }
                try {
                    ar?.release()
                } catch (t: Throwable) {
                    // 무시
                }
                try {
                    recognizer?.close()
                } catch (t: Throwable) {
                    // 무시
                }
                recognizer = null
                grammarActive = false
                if (running && session == mySession && !reported) {
                    onError("호출어 스레드가 예기치 않게 멈췄어요")
                }
            }
        }
        thread = worker
        worker.start()
    }

    /**
     * v2.6: 거실 삼성 TV 전원 상태 폴러 — VoskWakeEngine 이 듣는 동안 15초마다
     * GET {baseUrl}/samsung/status 를 조회해 동적 기준 발화(currentMinRms)를 바꾼다.
     *  - TV 켜짐(on)            → 3000 (TV 오탐 차단)
     *  - TV 꺼짐(off / standby) → 1800 (작은 호출 즉시 통과)
     *  - 최초 기본값 · 조회 실패 → 안전 기본값 3000 (유효한 직전 상태가 있으면 유지, 3회 연속 실패 시 3000 폴백)
     *  - 로그는 상태가 바뀔 때만 1줄, 조회 오류는 오류 구간 최초 1회 또는 상태 전환 시에만 1줄
     */
    private fun startTvStatusPoller(baseUrl: String, token: String, mySession: Int) {
        val t = Thread {
            var failStreak = 0
            var errorLogged = false
            while (running && session == mySession) {
                val res = JiniClient.fetchSamsungStatus(baseUrl, token)
                val tvOn: Boolean? = when {
                    res.ok && res.power == "on" -> true
                    res.ok && (res.power == "off" || res.power == "standby") -> false
                    else -> null
                }
                if (tvOn != null) {
                    failStreak = 0
                    errorLogged = false
                    val newMin = if (tvOn) TV_ON_MIN_RMS else TV_OFF_MIN_RMS
                    currentMinRms = newMin
                    if (lastLoggedTvOn != tvOn) {
                        lastLoggedTvOn = tvOn
                        if (tvOn) {
                            LogBus.add("TV연동", "거실 TV 켜짐 → 기준 발화 " + newMin + " (TV 오탐 차단)")
                        } else {
                            LogBus.add("TV연동", "거실 TV 꺼짐 → 기준 발화 " + newMin + " (작은 호출 즉시 통과)")
                        }
                    }
                } else {
                    failStreak++
                    val reason = if (res.ok) "power=" + res.power.ifBlank { "?" } else res.error.ifBlank { "조회 실패" }
                    if (!errorLogged) {
                        errorLogged = true
                        LogBus.add("TV연동", "상태 조회 실패 (" + reason.take(120) + ") → 기준 발화 " + currentMinRms + " 유지")
                    }
                    if (failStreak >= TV_STATUS_MAX_FAILURES) {
                        if (currentMinRms != TV_ON_MIN_RMS) {
                            currentMinRms = TV_ON_MIN_RMS
                            LogBus.add("TV연동", "상태 조회 " + TV_STATUS_MAX_FAILURES + "회 연속 실패 → 안전 기준 발화 " + TV_ON_MIN_RMS + " (TV 오탐 차단)")
                        }
                        lastLoggedTvOn = true
                    }
                }
                // 15초 간격 — 200ms 씩 끊어 잠가 stop() 시 즉시 종료
                val until = SystemClock.elapsedRealtime() + TV_STATUS_POLL_INTERVAL_MS
                while (running && session == mySession && SystemClock.elapsedRealtime() < until) {
                    try {
                        Thread.sleep(200L)
                    } catch (e: InterruptedException) {
                        Thread.currentThread().interrupt()
                        return@Thread
                    }
                }
            }
        }
        t.isDaemon = true
        t.name = "jini-tv-status"
        tvPoller = t
        t.start()
    }

    /** 마이크·인식기만 정리하고 모델은 메모리에 남긴다. */
    fun stop() {
        running = false
        session++
        val poller = tvPoller
        tvPoller = null
        if (poller != null && poller != Thread.currentThread()) {
            poller.interrupt()
            try {
                poller.join(300)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
        val ar = record
        if (ar != null) {
            try {
                ar.stop()
            } catch (t: Throwable) {
                // 무시
            }
        }
        val t = thread
        thread = null
        if (t != null && t != Thread.currentThread()) {
            try {
                t.join(800)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
            }
        }
    }

    /** 서비스 종료 시 모델까지 해제 */
    fun release() {
        stop()
        try {
            model?.close()
        } catch (t: Throwable) {
            // 무시
        }
        model = null
    }

    fun isActive(): Boolean = running && thread != null
}
