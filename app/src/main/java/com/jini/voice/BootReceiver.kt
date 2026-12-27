package com.jini.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 재부팅·앱 업데이트 후 서비스를 자동으로 다시 켠다. */
class BootReceiver : BroadcastReceiver() {
    companion object {
        /**
         * v1.5: 부팅 직후에는 마이크가 아직 다른 앱/시스템에 점유돼 있어 "소리 입력 0" 이 생긴다.
         * BroadcastReceiver 안에서 10초를 기다리면 ANR 이 나므로, 포그라운드 서비스를 먼저 띄우고
         * 서비스 내부 Handler 가 이 시간만큼 기다린 뒤에 마이크(호출어 대기)를 연다.
         */
        const val BOOT_MIC_DELAY_MS = 10_000L
    }

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED &&
            action != Intent.ACTION_MY_PACKAGE_REPLACED &&
            action != "android.intent.action.QUICKBOOT_POWERON"
        ) {
            return
        }
        if (!Settings.autoStart(context)) {
            LogBus.add("부팅", "자동 시작이 꺼져 있어 건너뜁니다")
            return
        }
        // v3.1-kws: 설정의 호출 방식(전용 호출어 ↔ 자유 받아쓰기)에 맞는 모델이 있어야 자동 시작
        val kwsMode = Settings.wakeMode(context) == Settings.WAKE_MODE_KWS
        val modelReady = if (kwsMode) KwsModelManager.isReady(context) else SherpaModelManager.isReady(context)
        if (!modelReady) {
            LogBus.add(
                "부팅",
                if (kwsMode) {
                    "전용 호출어 모델이 없어 자동 시작을 건너뜁니다 — 앱을 열어 '전용 호출어 모델 다운로드'를 눌러 주세요"
                } else {
                    "한국어 모델이 없어 자동 시작을 건너뜁니다 — 앱을 열어 '한국어 모델 다운로드'를 눌러 주세요"
                }
            )
            return
        }
        try {
            // v1.5: 부팅(콜드부팅·퀵부팅)일 때만 마이크를 10초 뒤에 연다. 앱 업데이트 직후는 바로 시작.
            val isBoot = action == Intent.ACTION_BOOT_COMPLETED || action == "android.intent.action.QUICKBOOT_POWERON"
            val delayMs = if (isBoot) BOOT_MIC_DELAY_MS else 0L
            VoiceService.start(context, delayMs)
            if (delayMs > 0L) {
                LogBus.add("부팅", "자동 시작 요청 (" + action + ", 마이크 " + (delayMs / 1000L) + "초 대기 후 시작)")
            } else {
                LogBus.add("부팅", "자동 시작 요청 (" + action + ")")
            }
        } catch (t: Throwable) {
            LogBus.add("부팅", "자동 시작 실패: " + t.javaClass.simpleName + " " + (t.message ?: ""))
        }
    }
}
