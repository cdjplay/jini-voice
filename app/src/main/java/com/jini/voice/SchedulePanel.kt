package com.jini.voice

import android.app.Activity
import android.app.AlertDialog
import android.app.TimePickerDialog
import android.view.View
import android.widget.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.concurrent.thread

/** Authenticated native controls. No token in links, browser storage or logs. */
internal class SchedulePanel(private val host: Activity) {
    companion object {
        private val intent = Regex("예약|타이머|스케[줄쥴]")
        private val timing = Regex("내일|모레|오늘|오전|오후|새벽|아침|저녁|자정|정오|매일|매주|평일|주말|요일|나중|이따|몇시|시간후|분뒤|[0-9한두세네섯곱덟홉열십]+(시|분|초)|[0-9]:[0-9]")
        private val control = Regex("켜|꺼|끄|열어|닫아|멈춰|작동|틀어|점등|소등|전원|키워|오프|켜기|끄기")
        fun isSchedule(text: String): Boolean {
            val t = text.filterNot { it.isWhitespace() }
            return (intent.containsMatchIn(t) && !Regex("여행|항공|호텔|병원|식당|기차|숙소").containsMatchIn(t)) ||
                (timing.containsMatchIn(t) && control.containsMatchIn(t))
        }
    }

    private val cfg = Settings.get(host)
    private val base = JiniClient.normalizeBaseUrl(cfg.baseUrl.trim()).trimEnd('/')
    private val box = LinearLayout(host).apply { orientation = LinearLayout.VERTICAL; setPadding(36,20,36,24) }
    private val scroll = ScrollView(host).apply { addView(box) }
    private val dialog = AlertDialog.Builder(host).setTitle("기기 예약 관리 · 한국 시간").setView(scroll)
        .setNegativeButton("닫기", null).create()
    private val clock = DateTimeFormatter.ofPattern("M월 d일 HH:mm:ss").withZone(ZoneId.of("Asia/Seoul"))
    private var busy = false
    private var catalog = listOf<JSONObject>()
    private val states = mapOf("pending" to "실행 예정","review" to "승인 대기","paused" to "일시정지",
        "sent" to "전송","cancelled" to "취소","failed" to "실패","missed" to "시각 경과","uncertain" to "결과 미확인")

    fun open() { dialog.show(); refresh() }

    private fun request(body: JSONObject?, load: Boolean = false): JSONObject {
        require(base.isNotEmpty() && cfg.token.isNotBlank())
        val endpoint = base + "/voice/schedule" + if (load) "?catalog=1" else ""
        val c = URL(endpoint).openConnection() as HttpURLConnection
        try {
            c.instanceFollowRedirects = false
            c.connectTimeout = 7000
            c.readTimeout = 30000
            c.setRequestProperty("Authorization", "Bearer " + cfg.token.trim())
            if (body != null) {
                c.requestMethod = "POST"
                c.doOutput = true
                c.setRequestProperty("Content-Type","application/json")
                val bytes = body.toString().toByteArray(Charsets.UTF_8)
                c.setFixedLengthStreamingMode(bytes.size)
                c.outputStream.use { it.write(bytes) }
            }
            check(c.responseCode == 200)
            return JSONObject(c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
        } finally { c.disconnect() }
    }

    private fun label(s: String) {
        box.addView(TextView(host).apply { text = s; textSize = 16f; setPadding(4,16,4,10) })
    }
    private fun button(s: String, action: () -> Unit) {
        box.addView(Button(host).apply { text = s; setOnClickListener { if (!busy) action() } })
    }
    private fun refresh(body: JSONObject? = null) {
        if (busy) return
        busy = true
        box.removeAllViews()
        label("예약 서버에 연결 중입니다…")
        val load = body == null || catalog.isEmpty()
        thread(name="JiniSchedule") {
            var message = ""
            val result = runCatching {
                if (body != null) message = request(body).getString("reply")
                request(null, load).also { check(it.optString("build") == "R2") }
            }
            host.runOnUiThread {
                busy = false
                if (!dialog.isShowing || host.isFinishing || host.isDestroyed) return@runOnUiThread
                box.removeAllViews()
                if (message.isNotBlank()) label(message)
                val data = result.getOrNull()
                if (data == null) {
                    label("8095 주소와 토큰, 서버 R2 설치 여부를 확인하세요. 재등록 전에 목록을 먼저 확인하세요.")
                    button("목록 다시 확인") { refresh() }
                } else {
                    if (load) data.getJSONArray("devices").let { arr -> catalog = List(arr.length()) { arr.getJSONObject(it) } }
                    button("새 예약 · 기기 선택") { chooseDevice() }
                    button("목록 새로고침") { refresh() }
                    val arr = data.getJSONArray("jobs")
                    val jobs = List(arr.length()) { arr.getJSONObject(it) }
                    val (next, history) = jobs.partition { it.getString("state") in listOf("review","pending","paused") }
                    label("다음 예약  " + next.size + "건")
                    next.forEach { row(it) }
                    if (history.isNotEmpty()) {
                        label("최근 이력")
                        history.takeLast(10).reversed().forEach { label(title(it)) }
                    }
                }
                scroll.scrollTo(0,0)
            }
        }
    }
    private fun title(j: JSONObject): String {
        val date = clock.format(Instant.ofEpochSecond(j.getDouble("due").toLong()))
        return j.getString("device")+" · "+j.getString("label")+
            "\n"+j.optString("repeat")+" "+date+"  "+states[j.getString("state")]
    }
    private fun row(j: JSONObject) {
        val id = j.getInt("id")
        val state = j.getString("state")
        val ops = arrayOf(when(state) { "review" -> "승인"; "paused" -> "활성"; else -> "비활성" }, "변경","취소")
        button(title(j)+"\n관리하기") {
            AlertDialog.Builder(host).setTitle(title(j)).setItems(ops) { _, index ->
                val op = ops[index]
                if (op == "변경") pick { stamp -> refresh(JSONObject().put("text","예약 "+id+"번 변경 "+stamp)) }
                else {
                    val body = JSONObject().put("text","예약 "+id+"번 "+op)
                    if (op == "승인") body.put("approval",j.getString("due"))
                    confirm(title(j),op,op=="승인") { refresh(body) }
                }
            }.show()
        }
    }
    private fun confirm(title: String, op: String, review: Boolean, yes: () -> Unit) {
        val note = if (review) "\n예약 작동에 적합한 기기인지 확인하세요. 반복 예약은 매회 승인이 필요합니다." else ""
        AlertDialog.Builder(host).setTitle(op+" 확인").setMessage(title+note)
            .setNegativeButton("돌아가기",null).setPositiveButton(op) { _,_ -> yes() }.show()
    }
    private fun chooseDevice() {
        AlertDialog.Builder(host).setTitle("기기 선택").setItems(catalog.map { it.getString("name") }.toTypedArray()) { _,index ->
            val d = catalog[index]
            val actions = d.getJSONObject("actions")
            val keys = actions.keys().asSequence().toList()
            AlertDialog.Builder(host).setTitle(d.getString("name")).setItems(keys.map { actions.getString(it) }.toTypedArray()) { _,i ->
                val key = keys[i]
                val review = d.getJSONArray("review").let { a -> (0 until a.length()).any { a.getString(it)==key } }
                pick { stamp ->
                    val body = JSONObject().put("device",d.getString("name")).put("identity",d.getString("identity")).put("verb",key).put("stamp",stamp)
                    val summary = d.getString("name")+" "+actions.getString(key)+" · "+stamp+if(review)"\n등록 후 관리하기에서 승인해 주세요." else ""
                    confirm(summary,"등록",false) { refresh(body) }
                }
            }.show()
        }.show()
    }
    private fun pick(done: (String) -> Unit) {
        val days = arrayOf("오늘","내일","모레","매일","평일","주말","월요일","화요일","수요일","목요일","금요일","토요일","일요일")
        AlertDialog.Builder(host).setTitle("날짜 또는 반복 요일").setItems(days) { _,i ->
            TimePickerDialog(host,{ _,h,m -> done(days[i]+String.format(Locale.US,"%02d:%02d",h,m)) },8,0,true).show()
        }.show()
    }
}
