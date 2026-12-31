package com.jini.voice

import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * v3.6.8-context-vad + v3.6.9-final: Whisper 힌트 문맥 오염 방지 정책 (Android 의존 없음 · JVM 단위시험 가능).
 *
 * 실사고(2026-12-31 12:40:18 → 12:40:33):
 *   "치앙마이 싼티탐 맛집 알려줘" → 정상 검색(힌트에 치앙마이·싼티탐이 들어감)
 *   → "문과 따마 집으로 찾아줘"(STT 오인식) → "검색 결과가 없어요."
 * 실사고(2026-12-31 13:15:45, v3.6.9):
 *   "못 갔다 맛집 찾아줘" → "치앙마이 싼티탐 무카타 맛집 찾아 줘" → Tavily+G1 검색은 성공했지만
 *   사실 검증에서 요약이 전부 차단되어 "검색 자료는 받았지만 요약하지 못했어요." (quality=evidence_fallback) →
 *   기존 정상 힌트(99자)가 이 실패 문구로 51자로 교체됨.
 *
 * 이 정책은 [WhisperHintState] 에서 "마지막 정상 대화/검색 힌트"를 일반 직전 발화와 분리해 보관한다.
 *  - 통신 오류(replyOk=false) · 검색 실패 응답 · 잘린 인식/군말("아" · "음 음") · 세션 리셋 응답은
 *    정상 힌트를 덮어쓰지 않고 그대로 유지(KEPT)한다.
 *  - v3.6.9: 문구 비교만 하지 않고 서버 구조화 상태([ReplyStatus] — quality · evidence_fallback ·
 *    no_new_place · no_evidence · error · route · place_hint)를 우선 활용한다. 없어도 기존 API 100% 호환.
 *  - evidence_fallback 이라도 검증된 최소 업체 답변처럼 정상 내용을 제공한 경우는 교체(REPLACED),
 *    "검색 자료는 받았지만 요약하지 못했어요." 같은 실패 문구면 유지(KEPT) — 문구와 상태를 함께 본다.
 *  - 요약이 실패해도 서버가 place_hint(확정 검색 조건: 도시·세부지역·음식·질의)를 보내면 실패 문구 없이
 *    그 조건만 힌트로 교체한다(사용자가 확정한 새 검색 조건 보존).
 *  - 정상 응답이면 새 힌트로 교체(REPLACED) — 새 주제·명시적 국내/해외 지역 전환도 이 경로다.
 *  - 대화 종료(finishConversation) · 새 대화(beginConversation) · 정지/일시 중지/세션 리셋이면 초기화(RESET)한다.
 *  - 서버가 선택 필드(stt_hint · hint · context_hint · place_hint 객체)로 확정 문맥을 보내오면 실패 응답이 아닐 때 그 값을 쓴다.
 *  - 힌트에는 링크·메일·전화번호·토큰·인증키·비밀번호 같은 민감 정보를 남기지 않고 160자로 자른다.
 *  - 힌트는 Whisper `?hint=` 보조 자료로만 쓰이며 사용자 발화 자체를 바꾸지 않는다.
 *
 * v3.6.10-anti-echo (실사고 2026-12-31 13:53:06 ~ 13:54:39):
 *   AI 답변 100자 문장("눈을 감고 편안한 자세를 유지하며 방금 안내한 근육 이완법을 바로 시작해 보세요.")이
 *   그대로 `?hint=` 로 들어가자, 200ms 저대비 잡음(대비 18.6~20.0dB)에 Whisper 가 그 문장을 100% 복창했다.
 *  - [WhisperHintState.onReply] 는 이제 **문장형 힌트를 만들지 않는다**.
 *      · 서버 place_hint(확정 검색 조건) → 그대로, ≤40자([PLACE_HINT_MAX_CHARS]).
 *      · 일반 대화 → 사용자 발화의 지역·주제어·내용어만 ≤32자([KEYWORD_HINT_MAX_CHARS] · [buildKeywordHint]).
 *        AI 답변 문장은 절대 넣지 않는다(지니 답변에서는 지역·주제 낱말만).
 *      · 뽑을 것이 없으면 "" (힌트 없이 전송).
 *      · 서버 stt_hint 등 문자열은 짧은 키워드(≤32자 · 문장부호/서술형 어미 없음)일 때만 쓴다.
 *  - [isHintEcho]: Whisper 결과가 보낸 힌트의 메아리(부분 문자열/높은 정규화 일치율)이고 동시에
 *    대비 < 26dB(또는 신호 ≤300ms)면 환각으로 보고 드롭한다 — 높은 대비(≥26dB) 정상 발화는 절대 드롭하지 않는다.
 *
 * v3.6.11: 힌트 중복·불필요 키워드 정리 (위 v3.6.10 정책 그대로 보존).
 *  - [dedupeKeywords]: 같은 낱말·부분 포함 반복 제거(순서 유지). 사용자 키워드·서버 키워드·place_hint 모두에 적용.
 *  - [pickPlaceHintFromJson]: query 와 필드(도시·지역·음식·목적) 중복 결합 방지.
 *  - [onReply]: place_hint 와 서버 키워드를 합치지 않는다 · 실패 문구/실패 낱말은 힌트로 쓰지 않는다.
 *
 * v3.6.12 (P1-5 교차검증): 고유명사 과잉 삭제 수정.
 *  - [dedupeKeywords] · [buildKeywordHint]: 부분 포함(k.contains(n) / n.contains(k)) 제거를 없애고
 *    **정확히 동일한 낱말의 반복**만 제거한다 — '부산 부산역 호텔' · '강남 강남구청역' · '전주 전주비빔밥' 처럼
 *    서로 다른 고유명사·복합명사·지역명·음식명·상호명은 그대로 보존한다.
 *  - [isNoiseHintWord]: 실패 낱말을 '검색'·'오류' 같은 어절 부분 포함으로 판정하지 않는다 —
 *    낱말 전체가 실패 낱말(NOISE_HINT_WORDS)이거나, 실패 응답 문구(isFailureReply — 문장 구조 표시)이거나,
 *    '실패했어' 처럼 실패 어간 + 서술형 끝맺음 모양일 때만 실패 낱말로 본다 ('오류동' · '검색대' 는 보존).
 *  - 실패 응답 차단은 [ReplyStatus] 구조화 상태(isStructuredFailure) + 응답 문장 구조(isFailureReply) 기준 그대로.
 */

enum class HintAction { NONE, KEPT, REPLACED, RESET }

/** onReply/reset 결과 — 어떤 이유로 힌트가 유지·교체·초기화됐는지 (진단 로그용 · 힌트 원문은 로그에 남기지 않는다) */
data class HintDecision(
    val action: HintAction,
    val reason: String,
    val hint: String,
    val length: Int
)

/**
 * v3.6.9-final: /voice 응답이 내려준 구조화 상태 (있을 때만 사용 · 필드가 없으면 모두 기본값 = 기존 API 100% 호환).
 *  - quality: 서버의 응답 품질 표시 ("natural_summary" · "evidence_fallback" · "no_new_place" · "no_evidence" · "clarify" …)
 *  - evidenceFallback: 검색 근거 기반 폴백(요약 실패 또는 검증된 최소 답변 모두 포함 — 실패 여부는 답변 내용과 함께 판단)
 *  - noNewPlace / noEvidence: 새 곳 없음 · 근거 없음 응답
 *  - error: 서버 오류/확인 필요 코드 (clarify_place85 · search_failed · approval_required …)
 *  - route: 서버 처리 경로 (g1_8096 · smart_router …)
 *  - placeHint: 서버가 정상 확정한 검색 문맥(place_hint 객체 → 도시·세부지역·음식·질의)
 */
data class ReplyStatus(
    val quality: String = "",
    val evidenceFallback: Boolean = false,
    val noNewPlace: Boolean = false,
    val noEvidence: Boolean = false,
    val error: String = "",
    val route: String = "",
    val placeHint: String = "",
    val structured: Boolean = false
)

/** Whisper 로 보낼 정상 문맥 힌트 상태 — VoiceService 가 메인 스레드에서만 갱신한다 */
class WhisperHintState {
    /** 현재 Whisper `?hint=` 로 보낼 정상 힌트 (≤160자) */
    var hint: String = ""
        private set
    var lastAction: HintAction = HintAction.NONE
        private set
    var lastReason: String = "초기화"
        private set

    /** 대화 종료 · 새 대화 · 정지 · 일시 중지 · 세션 리셋 — 이전 검색 힌트를 다음 대화로 넘기지 않는다 */
    fun reset(reason: String = "대화 종료"): HintDecision {
        hint = ""
        lastAction = HintAction.RESET
        lastReason = reason
        return HintDecision(HintAction.RESET, reason, "", 0)
    }

    /**
     * 지니 답변이 도착했을 때 한 번 호출한다 (메인 스레드).
     *  - [userText] 사용자 발화(인식 원문) · [assistantText] 지니가 읽은 답변
     *  - [replyOk] false = 통신 오류(8095 실패) — 절대 덮어쓰지 않는다
     *  - [replyText] 서버 원문 답변 (실패·리셋 응답 판별용 · 없으면 assistantText)
     *  - [serverHint] 서버가 보낸 선택 필드(stt_hint 등) — 없으면 "" · 있을 때만 정상 응답에서 사용
     *  - [status] v3.6.9: 서버 구조화 상태(quality · evidence_fallback · no_new_place · no_evidence · error · route · place_hint)
     */
    fun onReply(
        userText: String?,
        assistantText: String?,
        replyOk: Boolean = true,
        replyText: String? = assistantText,
        serverHint: String? = null,
        status: ReplyStatus? = null
    ): HintDecision {
        val st = status ?: ReplyStatus()
        val server = WhisperHintPolicy.sanitizeHint(serverHint)
        // v3.6.10-anti-echo: place_hint(확정 검색 조건)는 그대로 ≤40자만
        val place = WhisperHintPolicy.placeHintOf(st.placeHint)
        val spoken = WhisperHintPolicy.sanitizeHint(assistantText)
        val rawReply = replyText ?: assistantText ?: ""
        // 1) 서버 세션 리셋 응답("질문을 처음부터 다시 말씀해 주세요.") → 힌트 초기화
        if (WhisperHintPolicy.isSessionResetReply(rawReply) || WhisperHintPolicy.isSessionResetReply(spoken)) return reset("세션 리셋 응답")
        // 2) 통신 오류 → 정상 힌트 유지
        if (!replyOk) return hold("통신 오류")
        // 3) 실패 응답 판정 — 문구 + 구조화 상태를 함께 본다 (v3.6.9)
        //    · 문구: "검색 자료는 받았지만 요약하지 못했어요." · 검색 결과가 없어요 · 새로 확인된 다른 곳은 없어요 · 다시 말씀해 주세요 …
        //    · 상태: no_new_place · no_evidence · error · quality(clarify/error/sources_only …)
        //    · evidence_fallback 은 그 자체로 실패가 아니다 — 정상 최소 업체 답변이면 6)에서 교체, 실패 문구면 여기서 유지.
        val textFail = WhisperHintPolicy.isFailureReply(rawReply) || WhisperHintPolicy.isFailureReply(spoken)
        val statusFail = WhisperHintPolicy.isStructuredFailure(st)
        if (textFail || statusFail) {
            // v3.6.9: 요약 실패라도 서버가 확정 검색 조건(place_hint)을 주면 실패 문구 없이 그 조건만 교체(유지)
            if (place.isNotEmpty()) return replace(place, "서버 place_hint 조건 유지")
            if (textFail) return hold("검색 실패 응답")
            return hold("구조화 실패 응답(" + WhisperHintPolicy.failureStateLabel(st) + ")")
        }
        // 4) v3.6.10-anti-echo: 서버 place_hint(확정 검색 조건) → 그대로 ≤40자
        if (place.isNotEmpty()) return replace(place, "서버 place_hint")
        // 5) 서버 선택 필드(stt_hint 등)는 '짧은 키워드'일 때만 사용 — 문장형·긴 문장은 버린다(원문 복창 환각 차단)
        //    v3.6.11: 같은 낱말 반복 제거 후 ≤32자. place_hint 와 합치지 않는다(위 4에서 place_hint 로 이미 교체).
        if (server.isNotEmpty() && WhisperHintPolicy.isKeywordLikeHint(server)) {
            val deduped = WhisperHintPolicy.dedupeKeywords(server)
            if (deduped.isNotEmpty() && !WhisperHintPolicy.isFailureReply(deduped)) {
                return replace(deduped.take(WhisperHintPolicy.KEYWORD_HINT_MAX_CHARS).trim(), "서버 힌트")
            }
        }
        // 6) 잘린 인식·군말 등 의미 불명확 발화 → 정상 힌트 유지
        val u = WhisperHintPolicy.sanitizeHint(userText)
        if (!WhisperHintPolicy.isMeaningfulUtterance(u)) return hold("잘린/의미 불명확 발화")
        // v3.6.11: 실패·오인식 표현은 정상 힌트로 저장하지 않는다
        if (WhisperHintPolicy.isFailureReply(u)) return hold("실패·오인식 발화")
        // 7) 정상 대화 → 사용자 발화의 짧은 키워드만(≤32자 · 기본 "")으로 교체.
        //    v3.6.10-anti-echo: AI 답변 문장은 절대 힌트에 넣지 않는다 (지니 답변에서는 지역·주제 낱말만).
        //    뽑을 것이 없으면 빈 힌트로 교체해 이전 힌트도 지운다.
        val built = WhisperHintPolicy.buildKeywordHint(u, spoken)
        val reason = when {
            WhisperHintPolicy.isExplicitTopicSwitch(u) -> "새 주제·지역 전환"
            st.evidenceFallback -> "검증된 최소 답변"
            else -> "정상 대화"
        }
        return replace(built, reason)
    }

    private fun hold(reason: String): HintDecision {
        lastAction = HintAction.KEPT
        lastReason = reason
        return HintDecision(HintAction.KEPT, reason, hint, hint.length)
    }

    private fun replace(newHint: String, reason: String): HintDecision {
        hint = newHint.take(WhisperSttClient.HINT_MAX_CHARS).trim()
        lastAction = HintAction.REPLACED
        lastReason = reason
        return HintDecision(HintAction.REPLACED, reason, hint, hint.length)
    }

}

/** Whisper 힌트 정책의 순수 함수 모음 (Android 의존 없음 · JVM 단위시험 가능) */
object WhisperHintPolicy {
    /** 서버 리셋 응답을 알아보는 표시 (공백·문장부호 제거 후) */
    private val SESSION_RESET_MARKERS = arrayOf(
        "질문을처음부터다시", "대화를처음부터다시", "처음부터다시말씀해주세요"
    )

    /** 검색 실패·통신 오류·확인 불가 안내를 알아보는 표시 (공백·문장부호 제거 후) — v3.6.9 추가 문구 포함 */
    private val FAILURE_MARKERS = arrayOf(
        "검색결과가없", "검색결과없", "검색결과를찾지못", "결과를찾지못", "결과가없",
        "찾지못했", "찾을수없", "검색실패", "검색에실패",
        // v3.6.9 — 검색은 됐지만 요약 실패(실사고 13:15:45) · 근거 없음 · 새 곳 없음
        "검색자료는받았지만", "요약하지못했", "요약에실패", "자동요약에실패",
        "검색자료는찾았지만", "검색자료에서요청하신조건을확인하지못", "요청하신조건을확인하지못",
        "본문을확인하지못", "가게이름과조건을함께확인하지못",
        "새로확인된다른곳은없", "새로확인된곳은없", "다른곳은없었어요",
        // 정보 확인 불가 · 답변 불가
        "정보를찾을수없", "확인할수없", "확정할수없",
        "답변을만들지못", "답변을생성하지못", "답할수없", "대답할수없", "연결하지못", "대답을받지못", "응답이없",
        // 연결 실패·시간 초과·일시적 서버 오류
        "연결에실패", "응답시간이초과", "초과됐", "시간초과", "시간이초과",
        "일시적", "서버오류", "서버에오류", "오류가발생", "잠시후에다시", "잠시뒤에다시", "잠시뒤다시",
        // 다시 말씀 · 인식 실패·무음 · 의미 불명확
        "다시말씀해주세요", "다시말씀해", "질문을처음부터다시", "처음부터다시말씀해",
        "한번만더말씀", "다시한번말씀", "잘못들었", "잘못알아들", "잘못알아듣",
        "알아듣지못", "이해하지못", "인식하지못", "인식되지않", "인식에실패", "인식실패",
        "무음", "들리지않", "잘듣지못", "인터넷연결"
    )

    /**
     * 약한 실패 표시 — 이 문구로 "시작하는" 짧은 안내문일 때만 실패로 본다.
     * "‘A’, ‘B’의 가격 정보는 확인하지 못했어요." 처럼 후보 이름 뒤에 붙는 정상 부분 답변을 보호하기 위함.
     */
    private val WEAK_FAILURE_PREFIXES = arrayOf(
        "정보를확인하지못", "정보는확인하지못", "정보가확인되지않", "정보를찾지못",
        "확인하지못했어요", "확인하지못해요", "확인할수없어요"
    )
    private const val WEAK_FAILURE_MAX_CHARS = 40

    /** 구조화 상태의 quality 값 중 실패로 보는 것 (evidence_fallback 은 답변 내용과 함께 판단하므로 제외) */
    private val FAILURE_QUALITIES = setOf(
        "no_new_place", "no_evidence", "clarify", "error", "failed", "timeout", "unavailable", "sources_only", "no_match"
    )

    /** 1글자라도 실제 발화로 보는 대답(긍정·부정·제어) — WakeWordGuard.MEANINGFUL_SINGLE 과 같은 집합 */
    private val MEANINGFUL_SINGLE: Set<Char> = setOf('네', '응', '예', '노', '켜', '꺼')

    /** 1글자·반복 군말로만 된 발화 — 의미 불명확으로 본다 */
    private val FILLER_CHARS: Set<Char> = setOf(
        '아', '어', '으', '이', '오', '우', '에', '야', '음', '흠', '하', '흐', '크', '그', '저', '뭐'
    )

    /** 힌트에서 지우는 민감 낱말(공백 무시 비교) — 이 낱말부터 뒤는 버린다 */
    private val SENSITIVE_WORDS = arrayOf(
        "bearer", "token", "토큰", "api키", "apikey", "api_key", "password", "passwd",
        "비밀번호", "인증키", "secret", "시크릿", "주민번호", "주민등록", "계좌번호", "카드번호"
    )

    /** 명시적 새 주제·지역 전환 표시 — 국내외 지역명과 주제 낱말 (이유 표시용) */
    private val TOPIC_WORDS = arrayOf(
        "서울", "부산", "인천", "대구", "대전", "광주", "울산", "세종", "경주", "강릉", "김포",
        "송도", "제주", "수원", "춘천", "전주", "여수", "포항", "양양", "속초", "강남", "홍대",
        "명동", "해운대", "판교", "분당", "일산", "대곶", "연수구",
        "치앙마이", "방콕", "푸켓", "파타야", "다낭", "하노이", "호치민", "나트랑", "발리",
        "싱가포르", "오사카", "도쿄", "교토", "후쿠오카", "삿포로", "오키나와", "프라하",
        "비엔나", "부다페스트", "파리", "런던", "로마", "뉴욕", "바르셀로나", "하와이", "세부",
        "보라카이", "홍콩", "타이베이", "상하이", "두바이", "이스탄불", "베를린", "암스테르담",
        "날씨", "환율", "일정", "예약", "주식", "비트코인", "뉴스", "번역", "레시피"
    )

    /** place_hint 객체에서 힌트로 삼을 필드 순서 */
    private val PLACE_HINT_FIELDS = arrayOf("country", "city", "district", "cuisine", "purpose")

    /** v3.6.11: 힌트 키워드로 쓰지 않는 실패·오인식 표현 (정규화 비교용 · 낱말 전체가 이 말일 때만) */
    private val NOISE_HINT_WORDS = setOf(
        "없어", "없음", "없다", "없어요", "실패", "오류", "에러", "무음", "검색결과", "결과가",
        "못찾았어", "찾지못했어", "다시말해", "다시말씀", "들리지않아", "확인할수없어", "모르겠어",
        "검색", "결과"
    )

    /**
     * v3.6.12: 실패 서술 낱말의 어간 — 낱말이 이 어간으로 '시작하고' 서술형 어미로 '끝날' 때만 실패 낱말로 본다.
     * 예: "실패했어"(실패+어) · "오류입니다"(오류+다) 는 실패 낱말, "오류동"(오류+동) · "검색대" 는 지명/상호로 보존.
     */
    private val FAILURE_WORD_STEMS = arrayOf(
        "실패", "오류", "에러", "못찾", "못알아들", "못알아듣", "찾지못", "확인할수없", "모르겠", "없어", "없었", "없음"
    )
    /** 실패 서술 낱말의 끝맺음 */
    private val FAILURE_WORD_ENDINGS = arrayOf("요", "다", "어", "아", "까", "죠", "니다", "니까", "습니다", "음", "함", "네", "지")

    // ───────────────────── v3.6.10-anti-echo: 짧은 키워드 힌트 · 힌트 메아리 판정 ─────────────────────

    /** v3.6.10-anti-echo: 서버 place_hint 최대 글자 수 (확정 검색 조건은 그대로) */
    const val PLACE_HINT_MAX_CHARS = 40
    /** v3.6.10-anti-echo: 일반 대화 키워드 힌트 최대 글자 수 (문장형 힌트 금지) */
    const val KEYWORD_HINT_MAX_CHARS = 32
    /** v3.6.10-anti-echo: 키워드 힌트 최대 낱말 수 */
    const val KEYWORD_HINT_MAX_TOKENS = 5
    /** v3.6.10-anti-echo: 힌트 메아리 판정 — 대비가 이 값(dB) 이상인 정상 발화는 절대 드롭하지 않는다 */
    const val ECHO_CONTRAST_DB = 26.0
    /** v3.6.10-anti-echo: 힌트 메아리 판정 — 짧은 신호 기준(ms) */
    const val ECHO_SHORT_ACTIVE_MS = 300
    /** v3.6.10-anti-echo: 힌트 메아리 판정 — 정규화 일치율 문턱 */
    const val ECHO_MATCH_RATIO = 0.6

    /** 키워드로 쓰지 않는 흔한 지시어·요청 어구 */
    private val HINT_STOPWORDS = setOf(
        "여기", "거기", "저기", "그거", "이거", "저거", "그것", "이것", "저것",
        "다른", "이런", "그런", "저런", "무슨", "어떤", "어느", "어때", "뭐야", "뭔데",
        "그래", "그럼", "그런데", "근데", "그리고", "그래서", "혹시", "진짜", "정말", "너무", "조금",
        "다시", "한번", "아니", "맞아", "좋아", "네", "응", "예", "번호", "이름", "정도",
        "어디", "언제", "누구", "뭐", "무엇", "어떻게", "왜", "이야", "이에요", "예요",
        "알려줘", "찾아줘", "해줘", "보여줘", "추천해줘", "해봐", "있나", "있어", "없어", "할까", "할래"
    )

    /** 낱말 끝에 붙는 조사 — 뗀 나머지가 2글자 이상일 때만 뗀다 (예: 맛집을 → 맛집, 화장실이 → 화장실) */
    private val PARTICLE_SUFFIXES = arrayOf(
        "에서", "으로", "에게", "까지", "부터", "처럼", "보다", "이나", "라도",
        "은", "는", "이", "가", "을", "를", "에", "의", "로", "와", "과", "도", "만"
    )

    /** 서술형 어미로 끝나는 낱말은 키워드가 아니다 (예: 알려줘 · 갔다 · 감고) */
    private val VERB_ENDINGS = arrayOf("요", "다", "까", "죠", "니까", "니다", "줘", "봐", "며", "고", "면", "자", "네", "해", "지")

    /** 문장형 힌트 표시 — 마침표·물음표·느낌표 같은 문장부호 */
    private val SENTENCE_PUNCT: Set<Char> = setOf('.', '?', '!', '~', '。', '？', '！', '…')

    private val PUNCT: Set<Char> = setOf(
        '.', ',', '!', '?', '~', '`', '\'', '"', '“', '”', '‘', '’', '…', '·',
        '。', '、', '？', '！', '，', '．', '：', ':', ';', '(', ')', '[', ']', '{', '}',
        '-', '_', '/', '\\', '|', '@', '#', '$', '%', '^', '&', '*', '+', '=', '<', '>'
    )

    /** 비교용 — 공백·문장부호를 지우고 소문자로 */
    fun compactOf(text: String?): String {
        val raw = text ?: return ""
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if (ch.isWhitespace() || ch in PUNCT) continue
            sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }

    fun isSessionResetReply(text: String?): Boolean {
        val c = compactOf(text)
        if (c.isEmpty()) return false
        for (m in SESSION_RESET_MARKERS) if (c.contains(m)) return true
        return false
    }

    fun isFailureReply(text: String?): Boolean {
        val c = compactOf(text)
        if (c.isEmpty()) return false
        for (m in FAILURE_MARKERS) if (c.contains(m)) return true
        if (c.length <= WEAK_FAILURE_MAX_CHARS) {
            for (p in WEAK_FAILURE_PREFIXES) if (c.startsWith(p)) return true
        }
        return false
    }

    /** v3.6.9: 구조화 상태가 실패(새 곳 없음 · 근거 없음 · 오류/확인 필요 · 실패 quality)를 가리키는가 */
    fun isStructuredFailure(st: ReplyStatus?): Boolean {
        if (st == null) return false
        if (st.noNewPlace || st.noEvidence) return true
        if (st.error.isNotBlank()) return true
        val q = st.quality.trim().lowercase(Locale.US)
        return q.isNotEmpty() && FAILURE_QUALITIES.contains(q)
    }

    /** 구조화 실패 이유를 로그용 짧은 라벨로 (힌트 원문·민감정보 없음) */
    fun failureStateLabel(st: ReplyStatus?): String {
        if (st == null) return "상태 없음"
        st.error.trim().takeIf { it.isNotEmpty() }?.let { return it.take(40) }
        if (st.noNewPlace) return "no_new_place"
        if (st.noEvidence) return "no_evidence"
        val q = st.quality.trim().lowercase(Locale.US)
        return q.ifEmpty { "unknown" }.take(40)
    }

    /**
     * 힌트로 삼을 만한 발화인가 — 2글자 이상(군말 반복 제외) 또는 실제 대답 1글자(네·응·예·노·켜·꺼).
     * 1글자 조각("아") · 자모("ㅇ") · 군말("음 음")은 거짓.
     */
    fun isMeaningfulUtterance(text: String?): Boolean {
        val c = compactOf(text)
        if (c.isEmpty()) return false
        if (c.length >= 2) {
            var fillerOnly = true
            for (ch in c) if (ch !in FILLER_CHARS) {
                fillerOnly = false
                break
            }
            return !fillerOnly
        }
        return c[0] in MEANINGFUL_SINGLE
    }

    /** 새 주제·명시적 국내/해외 지역 전환이 들어 있는가 (진단 이유 표시용) */
    fun isExplicitTopicSwitch(text: String?): Boolean {
        val c = compactOf(text)
        if (c.isEmpty()) return false
        for (w in TOPIC_WORDS) if (c.contains(w)) return true
        return false
    }

    // ───────────────────── v3.6.10-anti-echo: 짧은 키워드 힌트 ─────────────────────

    /**
     * v3.6.12 (P1-5): 힌트 낱말의 같은 말 반복만 제거한다 (순서 유지 · 공백·문장부호·대소문자 무시).
     *  - **정확히 동일한 낱말**만 중복으로 본다. 부분 포함(k.contains(n) / n.contains(k))은 다른 낱말로 보존한다.
     *    예: "치앙마이 치앙마이 맛집 맛집" → "치앙마이 맛집" · "Seoul seoul" → "Seoul"
     *    반면 "부산 부산역 호텔" · "전주 전주비빔밥" · "강남 강남구청역" 은 서로 다른 고유명사라 그대로 둔다.
     *    (v3.6.11 은 부분 포함을 지워 "부산 부산역 호텔" → "부산 호텔" 처럼 정상 고유명사를 삭제했다)
     *  - 문장이 아니라 낱말 목록의 중복만 다룬다 (AI 답변 문장 규칙은 [buildKeywordHint] 그대로).
     */
    fun dedupeKeywords(text: String?): String {
        val raw = (text ?: "").trim()
        if (raw.isEmpty()) return ""
        val out = ArrayList<String>()
        val norms = ArrayList<String>()
        for (tok in raw.split(Regex("[\\s,]+"))) {
            val t = tok.trim()
            if (t.isEmpty()) continue
            val n = compactOf(t)
            if (n.isEmpty()) continue
            var dup = false
            for (k in norms) {
                if (k == n) {
                    dup = true
                    break
                }
            }
            if (dup) continue
            out += t
            norms += n
        }
        return out.joinToString(" ")
    }

    /**
     * v3.6.12 (P1-5): 힌트 낱말로 쓰면 안 되는 실패·오인식 표현인가 — 부분 포함이 아니라 낱말 단위·문장 구조로 본다.
     *  1) 낱말 전체가 실패 낱말(NOISE_HINT_WORDS) — "검색" · "결과" · "없어요" · "실패"
     *  2) 문장 구조가 실패 응답(isFailureReply) — "검색 결과가 없어요" · "다시 말씀해 주세요"
     *  3) 실패 어간 + 서술형 끝맺음 모양 — "실패했어" · "오류입니다" · "없어졌어요"
     *  → "오류동" · "검색대" 같은 정상 고유명사·지명은 보존한다.
     */
    fun isNoiseHintWord(token: String?): Boolean {
        val c = compactOf(token)
        if (c.isEmpty()) return false
        if (c in NOISE_HINT_WORDS) return true
        if (isFailureReply(token)) return true
        for (stem in FAILURE_WORD_STEMS) {
            if (c.startsWith(stem) && c.length > stem.length) {
                for (e in FAILURE_WORD_ENDINGS) if (c.endsWith(e)) return true
            }
        }
        return false
    }

    /** v3.6.10-anti-echo + v3.6.11: 서버 place_hint → 힌트 문자열 (실패 문구 제외 · 같은 낱말 제거 · 정리 후 ≤40자) */
    fun placeHintOf(raw: String?): String {
        val s = sanitizeHint(raw)
        if (s.isEmpty()) return ""
        // v3.6.11: 실패 응답 문구는 확정 검색 조건이 아니다
        if (isFailureReply(s)) return ""
        val d = dedupeKeywords(s)
        if (d.isEmpty() || isFailureReply(d)) return ""
        return d.take(PLACE_HINT_MAX_CHARS).trim()
    }

    /**
     * v3.6.10-anti-echo: 문장형 힌트인가 — 문장부호가 있거나, 32자를 넘거나, 서술형으로 끝난다.
     *  실사고의 "눈을 감고 편안한 자세를 유지하며 방금 안내한 근육 이완법을 바로 시작해 보세요." 처럼
     *  Whisper 가 그대로 복창할 수 있는 문장은 힌트로 쓰지 않는다.
     */
    fun isSentenceLikeHint(text: String?): Boolean {
        val s = (text ?: "").trim()
        if (s.isEmpty()) return false
        if (s.length > KEYWORD_HINT_MAX_CHARS) return true
        for (ch in s) if (ch in SENTENCE_PUNCT) return true
        for (e in arrayOf("요", "다", "까", "죠", "니다", "니까")) {
            if (s.length > e.length && s.endsWith(e)) return true
        }
        return false
    }

    /** v3.6.10-anti-echo: 서버 힌트 문자열이 '짧은 키워드'로 쓸 수 있는가 (≤32자 · 문장형 아님) */
    fun isKeywordLikeHint(text: String?): Boolean {
        val s = sanitizeHint(text)
        if (s.isEmpty() || s.length > KEYWORD_HINT_MAX_CHARS) return false
        return !isSentenceLikeHint(s)
    }

    /**
     * v3.6.10-anti-echo: 일반 대화용 '짧은 키워드' 힌트 (≤32자 · 기본 "").
     *  - AI 답변 문장은 넣지 않는다 — [assistantText] 에서는 지역·주제 낱말([TOPIC_WORDS])만 취한다.
     *  - [userText] 낱말을 순서대로: 주제·지역 낱말과 정확히 같은 낱말이면 그 낱말, 주제 낱말을 품은 다른 고유명사
     *    (예: 부산역·강남구청역)는 줄이지 않고 그 낱말 그대로, 아니면 조사를 뗀 2~12자 내용어(지시어·요청 어구·서술형 어미 제외)를
     *    최대 5개까지. 정확히 같은 낱말의 반복만 제거한다 (v3.6.12).
     *  - 공백으로 이은 낱말 목록이며 문장이 아니다. 뽑을 것이 없으면 "".
     */
    fun buildKeywordHint(userText: String?, assistantText: String? = null): String {
        val user = sanitizeHint(userText)
        val picked = ArrayList<String>()
        fun add(word: String) {
            val w = word.trim()
            if (w.isEmpty() || picked.size >= KEYWORD_HINT_MAX_TOKENS) return
            val c = compactOf(w)
            if (c.isEmpty()) return
            // v3.6.11: 실패·오인식 표현은 힌트 키워드로 넣지 않는다 (v3.6.12: 낱말 단위 판정)
            if (isNoiseHintWord(w)) return
            for (p in picked) {
                val cp = compactOf(p)
                // v3.6.12 (P1-5): 정확히 같은 낱말만 중복으로 본다 — 부분 포함(부산/부산역)은 다른 고유명사로 보존
                if (cp == c) return
            }
            picked += w
        }
        for (raw in user.split(Regex("[\\s,.!?~·/()\\[\\]{}\"'“”‘’…]+"))) {
            val t = raw.trim()
            if (t.isEmpty()) continue
            val ct = compactOf(t)
            var topicHit = false
            for (topic in TOPIC_WORDS) {
                if (ct == topic) {
                    add(topic)
                    topicHit = true
                    break
                }
                if (ct.contains(topic)) {
                    // v3.6.12 (P1-5): 주제 낱말을 품은 서로 다른 고유명사(부산역·강남구청역·해운대역·제주공항…)는
                    // 주제 낱말로 줄이지 않고 낱말 그대로 보존한다 (정확히 같은 낱말끼리만 중복 제거)
                    val whole = if (isAsciiWord(t)) t else stripParticle(t)
                    if (whole.length in 2..12 && whole !in HINT_STOPWORDS && !endsWithParticleOnly(whole) && !endsWithVerbEnding(whole)) {
                        add(whole)
                    } else {
                        add(topic)
                    }
                    topicHit = true
                    break
                }
            }
            if (topicHit) continue
            if (isAsciiWord(t)) {
                if (t.length < 2 || t.length > 16) continue
                if (t.lowercase(Locale.US) in HINT_STOPWORDS) continue
                add(t)
            } else {
                val tok = stripParticle(t)
                if (tok.length < 2 || tok.length > 12) continue
                if (tok in HINT_STOPWORDS) continue
                if (endsWithParticleOnly(tok)) continue
                if (endsWithVerbEnding(tok)) continue
                add(tok)
            }
        }
        // 지니 답변에서는 지역·주제 낱말만 (문장·임의 낱말 금지)
        val ca = compactOf(sanitizeHint(assistantText))
        if (ca.isNotEmpty()) {
            for (topic in TOPIC_WORDS) if (ca.contains(topic)) add(topic)
        }
        // ≤32자 — 낱말 경계에서 자른다
        val sb = StringBuilder()
        for (w in picked) {
            if (sb.isEmpty()) {
                if (w.length > KEYWORD_HINT_MAX_CHARS) continue
                sb.append(w)
            } else {
                if (sb.length + 1 + w.length > KEYWORD_HINT_MAX_CHARS) break
                sb.append(' ').append(w)
            }
        }
        // v3.6.11: 마지막으로 같은 낱말 반복을 한 번 더 정리한다
        return dedupeKeywords(sb.toString())
    }

    private fun isAsciiWord(s: String): Boolean {
        for (ch in s) if (ch.code > 127) return false
        return true
    }

    private fun stripParticle(token: String): String {
        if (token.length < 3) return token
        for (p in PARTICLE_SUFFIXES) {
            if (token.endsWith(p) && token.length - p.length >= 2) return token.substring(0, token.length - p.length)
        }
        return token
    }

    /** 2음절 낱말이 조사로 끝나면(눈을 · 사과 · 포도) 조사가 붙은 변형으로 보고 키워드에서 뺀다 */
    private fun endsWithParticleOnly(tok: String): Boolean {
        if (tok.length != 2) return false
        val last = tok[1]
        return last == '을' || last == '를' || last == '은' || last == '는' || last == '이' || last == '가' ||
            last == '에' || last == '의' || last == '로' || last == '와' || last == '과' || last == '도' || last == '만'
    }

    private fun endsWithVerbEnding(token: String): Boolean {
        for (e in VERB_ENDINGS) if (token.length > e.length && token.endsWith(e)) return true
        return false
    }

    // ───────────────────── v3.6.10-anti-echo: 힌트 메아리(환각) 판정 ─────────────────────

    /**
     * v3.6.10-anti-echo: Whisper 결과가 보낸 힌트의 메아리(환각)인가.
     *  - 대비 ≥ 26dB 인 정상 발화는 절대 드롭하지 않는다.
     *  - 대비 < 26dB (또는 신호 ≤ 300ms) 이고, 동시에 힌트의 부분 문자열이거나
     *    공백·구두점 제거 후 정규화 일치율 ≥ [ECHO_MATCH_RATIO] 이면 메아리로 본다.
     */
    fun isHintEcho(text: String?, hint: String?, contrastDb: Double, activeMs: Int): Boolean =
        echoReason(text, hint, contrastDb, activeMs).isNotEmpty()

    /** v3.6.10-anti-echo: 드롭 사유 — 메아리가 아니면 "" (진단 로그·단위시험용) */
    fun echoReason(text: String?, hint: String?, contrastDb: Double, activeMs: Int): String {
        // 정상 높은 대비 발화(≥26dB)는 절대 드롭하지 않는다
        if (contrastDb >= ECHO_CONTRAST_DB) return ""
        val lowContrast = contrastDb < ECHO_CONTRAST_DB
        val shortActive = activeMs <= ECHO_SHORT_ACTIVE_MS
        if (!lowContrast && !shortActive) return ""
        val t = compactOf(text)
        val h = compactOf(hint)
        if (t.isEmpty() || h.isEmpty()) return ""
        val why = when {
            h.contains(t) -> "힌트 부분 문자열"
            else -> {
                val ratio = echoMatchRatio(text, hint)
                if (ratio >= ECHO_MATCH_RATIO) String.format(Locale.US, "정규화 일치율 %.2f", ratio) else return ""
            }
        }
        return String.format(Locale.US, "%s · 대비 %.1fdB · 신호 %dms", why, contrastDb, activeMs)
    }

    /** 공백·구두점 제거 후 정규화 일치율 (0..1) — 힌트의 부분 문자열이면 1.0 */
    fun echoMatchRatio(text: String?, hint: String?): Double {
        val t = compactOf(text)
        val h = compactOf(hint)
        if (t.isEmpty() || h.isEmpty()) return 0.0
        if (h.contains(t)) return 1.0
        val lcs = longestCommonSubstring(t, h).toDouble() / t.length
        val raw = (text ?: "").trim()
        val toks = raw.split(Regex("[\\s,.!?~·/()\\[\\]{}\"'“”‘’…]+")).filter { it.isNotEmpty() }
        var tokenCov = 0.0
        if (toks.isNotEmpty()) {
            var hit = 0
            for (tok in toks) {
                val ct = compactOf(tok)
                if (ct.isNotEmpty() && h.contains(ct)) hit++
            }
            tokenCov = hit.toDouble() / toks.size
        }
        return Math.max(lcs, tokenCov)
    }

    private fun longestCommonSubstring(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        val prev = IntArray(b.length + 1)
        val cur = IntArray(b.length + 1)
        var best = 0
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                if (a[i - 1] == b[j - 1]) {
                    val v = prev[j - 1] + 1
                    cur[j] = v
                    if (v > best) best = v
                } else {
                    cur[j] = 0
                }
            }
            System.arraycopy(cur, 0, prev, 0, cur.size)
        }
        return best
    }

    /**
     * 힌트 정리 — 공백을 한 칸으로, 링크·메일·전화번호·토큰/키·JWT·긴 영숫자 토큰 모양·민감 낱말을 지우고
     * 160자로 자른다. 남는 것이 없으면 "".
     */
    fun sanitizeHint(raw: String?): String {
        if (raw == null) return ""
        var s = raw.replace(Regex("[\\r\\n\\t]+"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        if (s.isEmpty()) return ""
        s = s.replace(Regex("https?://\\S+", RegexOption.IGNORE_CASE), " ")
        s = s.replace(Regex("[\\w.+-]+@[\\w-]+\\.[A-Za-z]{2,}"), " ")
        s = s.replace(Regex("(?i)bearer\\s+\\S+"), " ")
        s = s.replace(Regex("(?i)\\b(sk|pk|rk|ghp|gho|ghs|xox[baprs])[-_][A-Za-z0-9_-]{6,}"), " ")
        s = s.replace(Regex("\\beyJ[A-Za-z0-9_-]{8,}"), " ")
        s = s.replace(Regex("\\b(?=[A-Za-z0-9_-]*[0-9])(?=[A-Za-z0-9_-]*[A-Za-z])[A-Za-z0-9_-]{24,}\\b"), " ")
        s = s.replace(Regex("\\b01[016789][- .]?\\d{3,4}[- .]?\\d{4}\\b"), " ")
        s = s.replace(Regex("\\b0\\d{1,2}[- .]?\\d{3,4}[- .]?\\d{4}\\b"), " ")
        s = s.replace(Regex("\\b\\d{6}[- ]?\\d{7}\\b"), " ")
        s = s.replace(Regex("\\s+"), " ").trim()
        if (s.isEmpty()) return ""
        // 민감 낱말이 나오면 그 앞까지만 남긴다
        val cut = indexOfSensitive(s)
        if (cut >= 0) s = s.substring(0, cut).trim()
        if (s.isEmpty()) return ""
        return s.take(WhisperSttClient.HINT_MAX_CHARS).trim()
    }

    /** 서버 응답의 선택 필드(stt_hint · hint · context_hint) 중 처음 쓸 수 있는 값을 정리해 돌려준다 */
    fun pickServerHint(vararg candidates: String?): String {
        for (c in candidates) {
            val s = sanitizeHint(c)
            if (s.length >= 2) return s
        }
        return ""
    }

    /**
     * v3.6.9: 서버 /voice 응답 JSON 의 선택 힌트 필드 — 없으면 "" (기존 서버·기존 API 100% 호환).
     *  우선순위: stt_hint · hint · context_hint(문자열) → place_hint(객체/문자열).
     */
    fun pickServerHintFromJson(obj: JSONObject?): String {
        if (obj == null) return ""
        val direct = pickServerHint(
            obj.optString("stt_hint", ""),
            obj.optString("hint", ""),
            obj.optString("context_hint", "")
        )
        if (direct.isNotEmpty()) return direct
        return pickPlaceHintFromJson(obj)
    }

    /**
     * v3.6.9: 서버 place_hint(정상 확정 검색 문맥) → Whisper 힌트 문자열.
     *  예: {"country":"태국","city":"치앙마이","district":"싼티탐","cuisine":"무카타","purpose":"맛집",
     *       "query":"치앙마이 싼티탐 무카타 맛집 찾아 줘"} → "태국 치앙마이 싼티탐 무카타 맛집 찾아 줘"
     *  query 가 없으면 도시·세부지역·음식·목적을 합친다. 없거나 비면 "".
     */
    fun pickPlaceHintFromJson(obj: JSONObject?): String {
        if (obj == null) return ""
        val holders = listOfNotNull(
            obj,
            obj.optJSONObject("g1"),
            obj.optJSONObject("diagnostic"),
            obj.optJSONObject("meta"),
            obj.optJSONObject("status")
        )
        var ph: JSONObject? = null
        var phString = ""
        for (h in holders) {
            if (ph == null) ph = h.optJSONObject("place_hint")
            if (phString.isEmpty()) {
                val raw = h.opt("place_hint")
                if (raw is String) phString = raw
            }
        }
        if (ph != null) {
            val query = sanitizeHint(ph.optString("query", ""))
            val parts = ArrayList<String>()
            for (k in PLACE_HINT_FIELDS) {
                val v = sanitizeHint(ph.optString(k, ""))
                if (v.isNotEmpty() && parts.none { compactOf(it) == compactOf(v) }) parts += v
            }
            if (query.isNotEmpty()) {
                var s = query
                val cq = compactOf(s)
                for (p in parts) {
                    // v3.6.11: query 안에 이미 있는 낱말(부분 포함까지)은 앞에 다시 붙이지 않는다
                    if (!cq.contains(compactOf(p))) s = p + " " + s
                }
                val out = dedupeKeywords(sanitizeHint(s))
                if (out.length >= 2) return out
            }
            val joined = dedupeKeywords(sanitizeHint(parts.joinToString(" ")))
            if (joined.length >= 2) return joined
        }
        if (phString.isNotEmpty()) {
            val s = dedupeKeywords(sanitizeHint(phString))
            if (s.length >= 2 && !isFailureReply(s)) return s
        }
        return ""
    }

    /**
     * v3.6.9: /voice 응답 JSON → 구조화 상태. 필드는 최상위 · g1 · diagnostic · meta · status 어디에 있어도 읽는다.
     *  - quality: quality / review_quality
     *  - evidence_fallback: bool 또는 quality == "evidence_fallback"
     *  - no_new_place / no_evidence: bool 또는 quality 값
     *  - error: error · g1_error · result.error (clarify · search_failed · approval_required …)
     *  - route: route · routed_to · source
     *  - place_hint: place_hint 객체(또는 문자열) → 힌트 문자열
     *  어느 것도 없으면 structured=false (기존 서버와 100% 호환).
     */
    fun statusFromJson(obj: JSONObject?): ReplyStatus {
        if (obj == null) return ReplyStatus()
        val holders = ArrayList<JSONObject>()
        holders += obj
        obj.optJSONObject("g1")?.let { holders += it }
        obj.optJSONObject("diagnostic")?.let { holders += it }
        obj.optJSONObject("meta")?.let { holders += it }
        obj.optJSONObject("status")?.let { holders += it }

        fun pickStr(vararg keys: String): String {
            for (h in holders) {
                for (k in keys) {
                    if (!h.has(k) || h.isNull(k)) continue
                    val v = h.optString(k, "").trim()
                    if (v.isNotEmpty() && !v.equals("null", true)) return v
                }
            }
            return ""
        }

        fun pickBool(vararg keys: String): Boolean? {
            for (h in holders) {
                for (k in keys) {
                    if (!h.has(k) || h.isNull(k)) continue
                    when (val v = h.opt(k)) {
                        is Boolean -> return v
                        is Number -> return v.toInt() != 0
                        is String -> when (v.trim().lowercase(Locale.US)) {
                            "true", "1", "yes", "on" -> return true
                            "false", "0", "no", "off" -> return false
                        }
                    }
                }
            }
            return null
        }

        val quality = pickStr("quality", "review_quality")
        val q = quality.trim().lowercase(Locale.US)
        val evidencedRaw = pickBool("evidence_fallback")
        val evidenceFallback = (evidencedRaw == true) || q == "evidence_fallback"
        val noNewPlace = (pickBool("no_new_place") == true) || q == "no_new_place"
        val noEvidence = (pickBool("no_evidence") == true) || q == "no_evidence"
        var error = pickStr("error", "g1_error")
        val route = pickStr("route", "routed_to", "source")
        val placeHint = pickPlaceHintFromJson(obj)
        val structured = quality.isNotEmpty() || evidencedRaw != null || pickBool("no_new_place") != null ||
            pickBool("no_evidence") != null || error.isNotEmpty() || route.isNotEmpty() || placeHint.isNotEmpty()
        if (error.isEmpty() && q == "clarify") error = "clarify"
        return ReplyStatus(
            quality = quality,
            evidenceFallback = evidenceFallback,
            noNewPlace = noNewPlace,
            noEvidence = noEvidence,
            error = error,
            route = route,
            placeHint = placeHint,
            structured = structured
        )
    }

    private fun indexOfSensitive(s: String): Int {
        // 공백·문장부호를 무시한 소문자 문자열에서 찾고, 원문 위치로 되돌린다
        val compact = StringBuilder(s.length)
        val map = IntArray(s.length)
        var n = 0
        for (i in s.indices) {
            val ch = s[i]
            if (ch.isWhitespace() || ch in PUNCT) continue
            compact.append(ch.lowercaseChar())
            map[n++] = i
        }
        val c = compact.toString()
        var best = -1
        for (w in SENSITIVE_WORDS) {
            val idx = c.indexOf(w)
            if (idx >= 0) {
                val pos = map[idx]
                if (best < 0 || pos < best) best = pos
            }
        }
        return best
    }
}
