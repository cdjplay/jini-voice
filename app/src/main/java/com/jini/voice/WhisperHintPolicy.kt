package com.jini.voice

import org.json.JSONObject

/**
 * v3.6.8-context-vad: Whisper 힌트 문맥 오염 방지 정책 (Android 의존 없음 · JVM 단위시험 가능).
 *
 * 실사고(2026-12-31 12:40:18 → 12:40:33):
 *   "치앙마이 싼티탐 맛집 알려줘" → 정상 검색(힌트에 치앙마이·싼티탐이 들어감)
 *   → "문과 따마 집으로 찾아줘"(STT 오인식) → "검색 결과가 없어요."
 *   기존 앱은 마지막 사용자 발화 + 마지막 지니 답변을 그대로 합쳐 160자 힌트를 만들었기 때문에
 *   오인식 문장과 실패 응답이 직전 정상 힌트("치앙마이 싼티탐 맛집")를 덮어써 다음 Whisper 인식까지 오염시켰습니다.
 *
 * 이 정책은 [WhisperHintState] 에서 "마지막 정상 대화/검색 힌트"를 일반 직전 발화와 분리해 보관한다.
 *  - 통신 오류(replyOk=false) · 검색 실패 응답 · 잘린 인식/군말("아" · "음 음") · 세션 리셋 응답은
 *    정상 힌트를 덮어쓰지 않고 그대로 유지(KEPT)한다.
 *  - 정상 응답이면 새 힌트로 교체(REPLACED) — 새 주제·명시적 국내/해외 지역 전환도 이 경로다.
 *  - 대화 종료(finishConversation) · 새 대화(beginConversation) · 정지/일시 중지/세션 리셋이면 초기화(RESET)한다.
 *  - 서버가 선택 필드(stt_hint · hint · context_hint)로 확정 문맥을 보내오면 실패 응답이 아닐 때만 그 값을 쓴다.
 *  - 힌트에는 링크·메일·전화번호·토큰·인증키·비밀번호 같은 민감 정보를 남기지 않고 160자로 자른다.
 *  - 힌트는 Whisper `?hint=` 보조 자료로만 쓰이며 사용자 발화 자체를 바꾸지 않는다.
 */
enum class HintAction { NONE, KEPT, REPLACED, RESET }

/** onReply/reset 결과 — 어떤 이유로 힌트가 유지·교체·초기화됐는지 (진단 로그용 · 힌트 원문은 로그에 남기지 않는다) */
data class HintDecision(
    val action: HintAction,
    val reason: String,
    val hint: String,
    val length: Int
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
     */
    fun onReply(
        userText: String?,
        assistantText: String?,
        replyOk: Boolean = true,
        replyText: String? = assistantText,
        serverHint: String? = null
    ): HintDecision {
        val server = WhisperHintPolicy.sanitizeHint(serverHint)
        val spoken = WhisperHintPolicy.sanitizeHint(assistantText)
        val rawReply = replyText ?: assistantText ?: ""
        // 1) 서버 세션 리셋 응답("질문을 처음부터 다시 말씀해 주세요.") → 힌트 초기화
        if (WhisperHintPolicy.isSessionResetReply(rawReply) || WhisperHintPolicy.isSessionResetReply(spoken)) return reset("세션 리셋 응답")
        // 2) 통신 오류 → 정상 힌트 유지
        if (!replyOk) return hold("통신 오류")
        // 3) 검색 실패·오류 안내 응답 → 정상 힌트 유지 (실사고 12:40:33 "검색 결과가 없어요.")
        if (WhisperHintPolicy.isFailureReply(rawReply) || WhisperHintPolicy.isFailureReply(spoken)) return hold("검색 실패 응답")
        // 4) 서버가 확정 문맥 힌트를 주면 그것을 사용 (없으면 기존 API 그대로)
        if (server.isNotEmpty()) return replace(server, "서버 힌트")
        // 5) 잘린 인식·군말 등 의미 불명확 발화 → 정상 힌트 유지
        val u = WhisperHintPolicy.sanitizeHint(userText)
        if (!WhisperHintPolicy.isMeaningfulUtterance(u)) return hold("잘린/의미 불명확 발화")
        // 6) 정상 대화·검색 → 새 힌트로 교체
        val built = WhisperSttClient.buildHint(u, spoken)
        if (built.isEmpty()) return hold("빈 힌트")
        val reason = if (WhisperHintPolicy.isExplicitTopicSwitch(u)) "새 주제·지역 전환" else "정상 대화"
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

    /** 검색 실패·통신 오류·확인 불가 안내를 알아보는 표시 (공백·문장부호 제거 후) */
    private val FAILURE_MARKERS = arrayOf(
        "검색결과가없", "검색결과없", "검색결과를찾지못", "결과를찾지못", "결과가없",
        "찾지못했", "찾을수없", "검색실패", "검색에실패",
        "정보를찾을수없", "확인할수없", "답변을만들지못", "답변을생성하지못",
        "답할수없", "대답할수없", "연결하지못", "대답을받지못", "응답이없",
        "시간초과", "서버오류", "오류가발생", "잠시후에다시", "다시말씀해주세요",
        "질문을처음부터다시", "잘못들었", "인터넷연결"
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
        return false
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

    /** 서버 /voice 응답 JSON 의 선택 힌트 필드 — 없으면 "" (기존 서버·기존 API 100% 호환) */
    fun pickServerHintFromJson(obj: JSONObject?): String {
        if (obj == null) return ""
        return pickServerHint(
            obj.optString("stt_hint", ""),
            obj.optString("hint", ""),
            obj.optString("context_hint", "")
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
