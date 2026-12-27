package com.jini.voice

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** 재부팅·앱 업데이트 후 서비스를 자동으로 다시 켠다. */
class BootReceiver : BroadcastReceiver() {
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
        if (!ModelManager.isReady(context)) {
            LogBus.add("부팅", "한국어 모델이 없어 자동 시작을 건너뜁니다 — 앱을 열어 모델을 받아 주세요")
            return
        }
        try {
            VoiceService.start(context)
            LogBus.add("부팅", "자동 시작 요청 (" + action + ")")
        } catch (t: Throwable) {
            LogBus.add("부팅", "자동 시작 실패: " + t.javaClass.simpleName + " " + (t.message ?: ""))
        }
    }
}
