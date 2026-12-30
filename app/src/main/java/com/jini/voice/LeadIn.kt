package com.jini.voice

import java.util.Arrays

/**
 * v3.5.5-wake114-eco: Jini-WakeCheck-1.14 `LeadIn` 이식 (말머리 160ms 프리롤 링 · Android 의존 없음).
 *
 *  - "네, 말씀하세요." 안내 TTS 가 끝나기 전까지 마이크를 끊지 않고 계속 읽으며,
 *    최근 160ms(16kHz · 2560샘플)만 고리 버퍼에 담아 둔다.
 *  - 안내가 끝나면 `take()` 로 그 꼬리를 꺼내 명령 인식 첫머리에 이어 붙인다 (안내 직후 말머리 보존).
 */
class LeadIn {
    private val ring = ShortArray(SAMPLES)
    private var next = 0
    private var size = 0

    companion object {
        /** 160ms @ 16kHz */
        const val SAMPLES = 2560
    }

    /** pcm 의 앞 n 샘플을 링에 넣는다 (가장 최근 160ms 만 유지). */
    fun push(pcm: ShortArray, n: Int) {
        val count = Math.min(Math.max(n, 0), pcm.size)
        for (i in 0 until count) {
            ring[next] = pcm[i]
            next = (next + 1) % ring.size
        }
        size = Math.min(size + count, ring.size)
    }

    /** 링에 남은 최근 샘플을 시간순으로 꺼내고 비운다. */
    fun take(): ShortArray {
        val out = ShortArray(size)
        val p = (next + ring.size - size) % ring.size
        for (i in 0 until size) out[i] = ring[(p + i) % ring.size]
        Arrays.fill(ring, 0)
        next = 0
        size = 0
        return out
    }
}
