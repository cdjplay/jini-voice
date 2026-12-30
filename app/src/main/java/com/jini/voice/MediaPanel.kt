package com.jini.voice

import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.content.Intent
import android.graphics.*
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.speech.RecognizerIntent
import android.util.Base64
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.util.UUID
import kotlin.math.*

class MediaPanel(private val a: MainActivity) : DefaultLifecycleObserver {
    private val resolver = a.contentResolver
    private val speaker = Speaker(a)
    private var question: EditText? = null
    private var kind = ""
    @Volatile private var worker: Thread? = null
    @Volatile private var connection: HttpURLConnection? = null
    private val main=android.os.Handler(android.os.Looper.getMainLooper())
    private var reading=false
    private val finishRead=Runnable {
        if(reading) {
            reading=false
            speaker.stopSpeaking()
            VoiceService.releaseMedia(this)
        }
    }
    private fun reserve():Boolean {
        if(VoiceService.holdMedia(this)) return true
        notice("진행 중인 음성 대화 또는 첨부 분석이 끝나면 다시 시도하세요.")
        return false
    }
    private fun readReply(result:String,rate:Float) {
        if(!reserve()) return
        reading=true
        main.postDelayed(finishRead,95000L)
        try {
            val plain=result.removePrefix("GPT 유료 답변\n").removePrefix("G1 사용량 차감 없음\n")
            val voice=runCatching { KoreanSpeech.natural(plain.take(3800)) }.getOrDefault("화면에서 내용을 확인해 주세요.")
            val spoken=if(voice.length<=3000) voice else voice.take(2950).substringBeforeLast(". ",voice.take(2950))+". 나머지는 화면에서 확인해 주세요."
            speaker.speak(spoken,rate) {
                main.removeCallbacks(finishRead)
                main.postDelayed(finishRead,350L)
            }
        } catch (_:Exception) { finishRead.run() }
    }
    private val dictate = a.registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        VoiceService.releaseMedia(this)
        it.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let { s -> question?.setText(s) }
    }
    private val camera = a.registerForActivityResult(ActivityResultContracts.TakePicturePreview()) { bmp ->
        if (bmp != null) prompt(emptyList(),bmp)
    }
    private val picker = a.registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) {
        if (it.isNotEmpty() && kind.isNotEmpty()) {
            if (it.size > (if (kind=="photo") 6 else 1)) notice("사진은 최대 6장, 나머지는 한 파일씩 선택하세요.")
            else prompt(it,null)
        }
    }
    init { a.lifecycle.addObserver(this) }
    override fun onDestroy(owner: LifecycleOwner) { dialog?.dismiss(); dialog=null; cancel(); speaker.shutdown(); question=null }
    private fun notice(text:String) = Toast.makeText(a,text,Toast.LENGTH_LONG).show()
    fun open() {
        if(reading) { cancel();notice("낭독을 중지했습니다.");return }
        if(worker!=null) return
        MaterialAlertDialogBuilder(a).setTitle("첨부 분석").setItems(arrayOf("사진 · 저장된 캡처","카메라 미리보기","TXT · CSV · PDF","영상 4프레임")) { _,i ->
            choose(i)
        }.show()
    }
    fun choose(i:Int) {
            if(reading) { cancel() }
            if(worker!=null) return
            kind=listOf("photo","camera","doc","video")[i]
            try {
                when(i) {
                    1 -> camera.launch(null)
                    0 -> picker.launch(arrayOf("image/*"))
                    2 -> picker.launch(arrayOf("text/*","application/pdf","application/csv","application/vnd.ms-excel"))
                    else -> picker.launch(arrayOf("video/*"))
                }
            } catch (_:Exception) { notice("선택 앱을 열 수 없습니다.") }
    }
    private var dialog: androidx.appcompat.app.AlertDialog? = null
    fun receive(source:Intent) {
        if(source.action!=Intent.ACTION_SEND && source.action!=Intent.ACTION_SEND_MULTIPLE) return
        if(worker!=null) { notice("진행 중인 분석을 마친 뒤 공유해 주세요.");return }
        if(reading) cancel()
        try {
            val files=sharedStreams(source)
            val types=files.map { resolver.getType(it)?.lowercase() ?: source.type.orEmpty().lowercase() }
            kind=when {
                types.all { it.startsWith("image/") } -> "photo"
                files.size==1 && types.first().startsWith("video/") -> "video"
                files.size==1 && (types.first().startsWith("text/") || types.first() in listOf("application/pdf","application/csv","application/vnd.ms-excel")) -> "doc"
                else -> error("unsupported")
            }
            prompt(files,null)
        } catch (_:Exception) { notice("사진 최대 6장 또는 문서·영상 한 개를 공유해 주세요.") }
    }
    private fun prompt(files:List<Uri>,bmp:Bitmap?) {
        dialog?.dismiss()
        val selection=kind
        val doc=selection=="doc"
        val name=if(doc) a.attachmentName(files.first()) else ""
        if(name.endsWith(".xls",true) || name.endsWith(".xlsx",true)) { notice("엑셀에서 CSV로 저장한 뒤 선택하세요.");return }
        val input=EditText(a).apply { hint="질문을 입력하거나 말해 보세요";setMaxLines(4);textSize=16f }
        question=input
        val pad=(22*a.resources.displayMetrics.density).toInt()
        val panel=LinearLayout(a).apply { orientation=LinearLayout.VERTICAL;setPadding(pad,pad/3,pad,0) }
        val prepared=ArrayList<ByteArray>()
        val preview=ImageView(a).apply {
            scaleType=ImageView.ScaleType.FIT_CENTER
            contentDescription="첫 번째 사진 미리보기"
        }
        val state=TextView(a).apply { text="사진을 확인하고 있어요…" }
        if(selection=="photo") {
            panel.addView(preview,-1,pad*6)
            panel.addView(state)
        }
        panel.addView(TextView(a).apply {
            text=if(doc) "$name\n문서 앞 3만 자 또는 스캔 PDF 앞 6쪽" else when(selection) {
                "photo" -> "사진 ${files.size}장 선택됨"
                "video" -> "영상에서 장면 4개를 추출합니다."
                else -> "카메라 사진 1장"
            }
            maxLines=3
        })
        panel.addView(input)
        val shortcuts=LinearLayout(a)
        val actions=if(doc) listOf("요약" to "핵심 내용을 요약해 줘","검산" to "품목별 수량과 단가를 검산하고 합계를 알려 줘") else
            listOf("화면 설명" to "화면 내용을 설명해 줘","글자 읽기" to "보이는 글자를 원문대로 읽어 줘")
        for((label,prompt) in actions) shortcuts.addView(android.widget.Button(a, null, android.R.attr.borderlessButtonStyle).apply {
            text=label;setOnClickListener { input.setText(prompt);input.setSelection(prompt.length) }
        },LinearLayout.LayoutParams(0,-2,1f))
        panel.addView(shortcuts)
        val paidLast=CheckBox(a).apply {
            text="무료 AI가 풀지 못하면 이 자료를 GPT로 전송해 한 번 더 풀기 (유료)"
            textSize=14f
            isChecked=false
        }
        panel.addView(paidLast)
        val selectedBase=AutoUrl.effectiveBaseUrl(a)
        val endpoint=runCatching { MediaEndpoint.resolve(selectedBase,"vision") }.getOrNull()
        if(endpoint?.protocol=="http") {
            panel.addView(TextView(a).apply {
                text="내부망 HTTP · 사진·문서와 인증 토큰이 암호화되지 않습니다. 신뢰하는 집 Wi-Fi에서만 전송하세요."
                setTextColor(Color.rgb(153,64,15))
                textSize=13f
            })
        }
        panel.addView(TextView(a).apply { text="전송하면 서버와 외부 AI가 자료를 처리할 수 있어요. 민감한 정보가 있는지 확인하세요.";textSize=13f })
        val d=MaterialAlertDialogBuilder(a).setTitle(if(doc) "문서 분석" else "무엇이 궁금하세요?")
            .setView(ScrollView(a).apply { addView(panel) }).setPositiveButton("전송") { _,_ -> start(files,bmp,input.text.toString().ifBlank { "핵심 내용을 한국어로 요약해 줘" },selection,name,prepared.toList(),selectedBase,paidLast.isChecked) }
            .setNeutralButton("말하기",null).setNegativeButton("취소",null).show()
        dialog=d
        var loading:Thread?=null
        d.setOnDismissListener {
            loading?.interrupt()
            prepared.clear()
            preview.setImageDrawable(null)
            if(dialog===d) { dialog=null;question=null }
        }
        if(selection=="photo") {
            val send=d.getButton(-1)
            send.isEnabled=false
            loading=Thread {
                var index=0
                try {
                    val batch=files.mapIndexed { i,uri ->
                        index=i+1
                        readPhoto(uri,files.size)
                    }
                    val first=batch.first()
                    val thumb=BitmapFactory.decodeByteArray(first,0,first.size,
                        BitmapFactory.Options().apply { inSampleSize=2 }) ?: throw PictureIssue("P04","미리보기를 만들 수 없어요.")
                    a.runOnUiThread {
                        if(dialog===d && d.isShowing) {
                            prepared.addAll(batch)
                            preview.setImageBitmap(thumb)
                            state.text="전송 준비 완료 · ${batch.sumOf { it.size }/1024} KB"
                            send.isEnabled=true
                        } else thumb.recycle()
                    }
                } catch (err:Throwable) {
                    if(err is InterruptedException || Thread.currentThread().isInterrupted) return@Thread
                    if(err !is Exception && err !is OutOfMemoryError) throw err
                    val info=when(err) {
                        is PictureIssue -> "[${err.code}] ${err.message}"
                        is SecurityException -> "[P01] 공유 권한이 만료됐어요."
                        is OutOfMemoryError -> "[P05] 사진을 처리할 메모리가 부족해요."
                        else -> "[P02] 사진을 읽을 수 없어요. (${err.javaClass.simpleName})"
                    }
                    a.runOnUiThread {
                        if(dialog===d && d.isShowing) {
                            preview.visibility=android.view.View.GONE
                            state.text="$index 번째 사진 $info\n취소 후 갤러리에서 저장된 사진을 선택해 주세요."
                            LogBus.add("Media",info)
                        }
                    }
                }
            }.also { it.start() }
        }
        d.getButton(-3).setOnClickListener {
            if(!reserve()) return@setOnClickListener
            try { dictate.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL,RecognizerIntent.LANGUAGE_MODEL_FREE_FORM).putExtra(RecognizerIntent.EXTRA_LANGUAGE,"ko-KR")) }
            catch (_:Exception) { VoiceService.releaseMedia(this);notice("음성 입력을 열 수 없습니다.") }
        }
    }
    private fun cancel() {
        main.removeCallbacks(finishRead)
        reading=false
        speaker.stopSpeaking()
        VoiceService.releaseMedia(this)
        worker?.interrupt();worker=null
        val old=connection
        if(old!=null) Thread { old.disconnect() }.start()
    }
    private class LocalNetworkUnavailable:Exception()
    private class MediaLimit: Exception()
    private fun active() { check(worker===Thread.currentThread() && !Thread.currentThread().isInterrupted) }
    private fun jpeg(b:Bitmap,limit:Int):JSONObject {
        val scale=min(1.0,1920.0/max(b.width,b.height))
        val scaled=Bitmap.createScaledBitmap(b,max(1,(scale*b.width).roundToInt()),max(1,(scale*b.height).roundToInt()),true)
        try {
            for (quality in listOf(88,75,60,45,30)) {
                active()
                val out=ByteArrayOutputStream()
                check(scaled.compress(Bitmap.CompressFormat.JPEG,quality,out))
                if(out.size()<=limit) return JSONObject().put("mime","image/jpeg").put("data_b64",Base64.encodeToString(out.toByteArray(),Base64.NO_WRAP))
            }
            error("image")
        } finally { if(scaled!==b) scaled.recycle();b.recycle() }
    }
    private class PictureIssue(val code:String,msg:String):Exception(msg)

    // The sender may supply a one-shot pipe. Never reopen it for the preview or POST.
    private fun readPhoto(uri:Uri,count:Int):ByteArray {
        fun alive() { if(Thread.currentThread().isInterrupted) throw InterruptedException() }
        alive()
        val source=resolver.openInputStream(uri)?.use { stream ->
            val buf=ByteArray(65536)
            val out=ByteArrayOutputStream()
            while(true) {
                alive()
                val n=stream.read(buf)
                if(n<0) break
                if(out.size()+n>32*1024*1024) throw PictureIssue("P06","원본이 32MB를 넘어요. 사진을 잘라서 공유해 주세요.")
                out.write(buf,0,n)
            }
            out.toByteArray()
        } ?: throw PictureIssue("P01","공유 파일을 열 수 없어요.")
        val o=BitmapFactory.Options().apply { inJustDecodeBounds=true;inSampleSize=1 }
        BitmapFactory.decodeByteArray(source,0,source.size,o)
        if(o.outWidth<1 || o.outHeight<1) throw PictureIssue("P03","이미지 형식을 읽을 수 없어요.")
        while(max(o.outWidth,o.outHeight)/o.inSampleSize>3200 ||
            (o.outWidth.toLong()*o.outHeight)/(o.inSampleSize.toLong()*o.inSampleSize)>5000000L) o.inSampleSize*=2
        o.inJustDecodeBounds=false
        o.inPreferredConfig=Bitmap.Config.ARGB_8888
        alive()
        var photo=BitmapFactory.decodeByteArray(source,0,source.size,o)
            ?: throw PictureIssue("P03","이미지를 변환할 수 없어요.")
        try {
            val limit=min(2097152,6291456/count)
            var edge=1920
            for(pass in 0..3) {
                val scale=min(1.0,edge.toDouble()/max(photo.width,photo.height))
                if(scale<1.0 || photo.hasAlpha()) {
                    val dst=Bitmap.createBitmap(max(1,(photo.width*scale).roundToInt()),
                        max(1,(photo.height*scale).roundToInt()),Bitmap.Config.ARGB_8888)
                    val canvas=Canvas(dst)
                    canvas.drawColor(Color.WHITE)
                    canvas.drawBitmap(photo,null,Rect(0,0,dst.width,dst.height),Paint(Paint.FILTER_BITMAP_FLAG))
                    photo.recycle()
                    photo=dst
                }
                for(quality in listOf(90,80,65,48)) {
                    alive()
                    val out=ByteArrayOutputStream()
                    if(photo.compress(Bitmap.CompressFormat.JPEG,quality,out) && out.size() in 25..limit) return out.toByteArray()
                }
                edge=edge*3/4
            }
            throw PictureIssue("P07","사진을 전송 크기로 압축하지 못했어요.")
        } finally { photo.recycle() }
    }
    private fun document(uri:Uri,obj:JSONObject,images:JSONArray,name:String) {
        val pdf=name.endsWith(".pdf",true) || resolver.getType(uri)=="application/pdf"
        val text=if(pdf) {
            PDFBoxResourceLoader.init(a.applicationContext)
            resolver.openAssetFileDescriptor(uri,"r")!!.use { require(it.length in 1L..16777216L) }
            resolver.openInputStream(uri)!!.use { stream ->
                PDDocument.load(stream).use { doc ->
                    val stripper=PDFTextStripper()
                    val buf=StringBuilder()
                    for(i in 1..doc.numberOfPages) {
                        active();stripper.startPage=i;stripper.endPage=i
                        val part=stripper.getText(doc).trim()
                        if(part.isNotEmpty()) buf.append("[").append(i).append("쪽] ").append(part).append('\n')
                        if(buf.length>30000) break
                    }
                    buf.toString()
                }
            }
        } else {
            fun readText(charset:java.nio.charset.Charset):String {
                val decoder=charset.newDecoder().onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                    .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
                return java.io.InputStreamReader(resolver.openInputStream(uri)!!,decoder).use { reader ->
                    val chars=CharArray(30001)
                    var n=0
                    while(n<chars.size) {
                        active()
                        val got=reader.read(chars,n,chars.size-n)
                        if(got<=0) break
                        n+=got
                    }
                    String(chars,0,n).removePrefix("\uFEFF")
                }
            }
            try { readText(Charsets.UTF_8) }
            catch (_:java.nio.charset.CharacterCodingException) {
                val encoding=listOf("x-windows-949","MS949","EUC-KR").first { java.nio.charset.Charset.isSupported(it) }
                readText(java.nio.charset.Charset.forName(encoding))
            }
        }
        if(text.isNotBlank()) {
            require(!text.contains('\u0000'))
            obj.put("text",text.take(30001)).put("file_name",name)
        } else if(pdf) {
            PdfRenderer(resolver.openFileDescriptor(uri,"r")!!).use { pdfDoc ->
                for(i in 0 until min(6,pdfDoc.pageCount)) pdfDoc.openPage(i).use { page ->
                    active()
                    val ratio=1600.0/max(page.width,page.height)
                    val b=Bitmap.createBitmap(max(1,(page.width*ratio).toInt()),max(1,(page.height*ratio).toInt()),Bitmap.Config.ARGB_8888)
                    b.eraseColor(Color.WHITE);page.render(b,null,null,PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    images.put(jpeg(b,1048576))
                }
            }
        } else error("empty")
    }
    private fun start(files:List<Uri>,bmp:Bitmap?,q:String,selection:String,name:String,prepared:List<ByteArray>,selectedBase:String,allowPaid:Boolean) {
        if(worker!=null)return
        if(q.length>3500) { notice("질문은 3,500자 이내로 작성하세요.");return }
        val cfg=Settings.get(a)
        if(cfg.baseUrl!=selectedBase) { notice("서버 주소가 변경됐어요. 다시 선택해 주세요.");return }
        if(cfg.token.isBlank()) { notice("서버 인증 설정을 확인하세요.");return }
        if(!reserve()) return
        val session=Settings.sessionId(a)
        val progress=MaterialAlertDialogBuilder(a).setTitle("자료 준비 중").setMessage("압축 및 분석 중입니다. 전송 후 취소하면 사용량이 차감될 수 있습니다.")
            .setNegativeButton("취소"){_,_->cancel()}.setOnCancelListener { cancel() }.show()
        val t=Thread {
            val me=Thread.currentThread()
            var conn:HttpURLConnection?=null
            var phase="M01"
            var success=false
            val result=try {
                val obj=JSONObject().put("question",AnswerGuide.mediaRequest(q)).put("session_id",session).put("client_request_id",UUID.randomUUID().toString())
                if(allowPaid) obj.put("allow_gpt_last",true)
                val images=JSONArray()
                when(selection) {
                    "camera" -> images.put(jpeg(bmp!!,2097152))
                    "doc" -> document(files.first(),obj,images,name)
                    "video" -> {
                        val m=MediaMetadataRetriever()
                        try {
                            m.setDataSource(a,files.first())
                            val duration=m.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)!!.toLong()
                            for(i in 0..3) {
                                active()
                                val ms=duration*(2*i+1)/8
                                val b=(if(android.os.Build.VERSION.SDK_INT>=27)
                                    m.getScaledFrameAtTime(ms*1000,MediaMetadataRetriever.OPTION_CLOSEST,1920,1920)
                                else m.getFrameAtTime(ms*1000,MediaMetadataRetriever.OPTION_CLOSEST)) ?: error("frame")
                                images.put(jpeg(b,1572864).put("time_ms",ms))
                            }
                        } finally { m.release() }
                    }
                    else -> {
                        check(prepared.size==files.size && prepared.isNotEmpty())
                        prepared.forEach { bytes ->
                            active()
                            images.put(JSONObject().put("mime","image/jpeg")
                                .put("data_b64",Base64.encodeToString(bytes,Base64.NO_WRAP)))
                        }
                    }
                }
                val mode=if(images.length()>0) "vision" else "doc"
                if(mode=="vision")obj.put("images",images)
                val data=obj.put("mode",mode).toString().toByteArray()
                if(data.size>9437184) throw MediaLimit()
                phase="M02"
                val url=MediaEndpoint.resolve(cfg.baseUrl,mode)
                active()
                phase="M03"
                val c=if(url.protocol=="http") {
                    val cm=a.getSystemService(android.content.Context.CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
                    val network=cm.activeNetwork ?: throw LocalNetworkUnavailable()
                    val caps=cm.getNetworkCapabilities(network) ?: throw LocalNetworkUnavailable()
                    if(!caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) &&
                       !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET)) throw LocalNetworkUnavailable()
                    network.openConnection(url,java.net.Proxy.NO_PROXY) as HttpURLConnection
                } else url.openConnection() as HttpURLConnection
                conn=c;connection=c;c.instanceFollowRedirects=false;c.requestMethod="POST";c.doOutput=true
                c.connectTimeout=10000;c.readTimeout=45000;c.setFixedLengthStreamingMode(data.size)
                c.setRequestProperty("Authorization","Bearer "+cfg.token.trim());c.setRequestProperty("Content-Type","application/json")
                active();c.outputStream.use { stream ->
                    var offset=0
                    while(offset<data.size) {
                        active()
                        val count=min(65536,data.size-offset)
                        stream.write(data,offset,count)
                        offset+=count
                    }
                }
                active()
                phase="M04"
                val status=c.responseCode
                if(status!=200) "[HTTP $status] "+when(status) {
                    400 -> "서버가 첨부 형식을 거절했어요. 8095와 8096의 사진 분석 지원 버전을 확인하세요."
                    404 -> "서버에서 첨부 분석 경로를 찾지 못했어요. 8095 주소와 버전을 확인하세요."
                    401,403 -> "서버 인증에 실패했습니다. 주소와 인증 설정을 확인하세요."
                    409 -> "중복 요청 또는 요청 번호 충돌입니다. 이전 처리 결과를 확인하세요."
                    413 -> "첨부 용량 초과입니다. 사진은 최대 6장, 장당 2MiB, 합계 6MiB입니다."
                    429 -> "사용량 또는 호출 제한입니다. 잔여량을 확인하세요."
                    502,503,504 -> "분석 서버가 응답하지 않거나 사용 중입니다. 재전송 전 사용량을 확인하세요."
                    else -> "분석 요청 실패 (HTTP $status)"
                } else {
                    phase="M05"
                    val reply=JSONObject(c.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }.removePrefix("\uFEFF"))
                    if(reply.has("ok") && !reply.optBoolean("ok")) {
                        "[M06] 서버가 분석 실패를 반환했어요. 8096의 이미지 모델과 잔여량을 확인하세요."
                    } else {
                        val answers=reply.optJSONObject("answers")
                        val answer=listOfNotNull(reply.opt("reply") as? String, reply.opt("answer") as? String)
                            .firstOrNull { it.isNotBlank() } ?: answers?.let { values ->
                                values.keys().asSequence().mapNotNull { key -> values.opt(key) as? String }
                                    .firstOrNull { it.isNotBlank() }
                            }
                        if(answer.isNullOrBlank()) "[M07] 서버 응답에서 분석 내용을 찾지 못했어요."
                        else {
                            success=true
                            (if(reply.optString("routed_to")=="gpt_fallback") "GPT 유료 답변\n"
                            else if(reply.has("gpt_error")) "GPT 연결 실패 · 무료 AI 답변\n"
                            else if(reply.optInt("g1_charged",-1)==0) "G1 사용량 차감 없음\n" else "")+
                            (if(reply.optBoolean("truncated_input")) "문서 앞 3만 자 기준입니다.\n" else "")+answer
                        }
                    }
                }
            } catch (_:MediaLimit) { "[M08] 전송 크기가 9MiB를 넘었습니다. 첨부 수를 줄여 주세요." }
            catch (_:LocalNetworkUnavailable) { "[M11] 내부 서버를 사용하려면 집 Wi-Fi 또는 유선망에 연결해 주세요." }
            catch (_:javax.net.ssl.SSLException) { "[M09] 보안 연결 실패. HTTPS 주소와 인증서의 유효기간을 확인하세요." }
            catch (_:java.net.UnknownHostException) { "[M10] 서버 주소를 찾지 못했어요. 네트워크와 도메인을 확인하세요." }
            catch (_:java.net.SocketTimeoutException) { "[$phase] 요청 시간이 초과됐어요. 다시 보내기 전에 사용량을 확인하세요." }
            catch (_:OutOfMemoryError) { "[$phase] 메모리가 부족해요. 사진 한 장으로 시도해 주세요." }
            catch (e:Exception) {
                val hint=when(phase) {
                    "M01" -> "첨부 준비에 실패했어요. 파일을 다시 선택해 주세요."
                    "M02" -> "내부망은 http://내부IP:8095 형식으로, 외부망은 HTTPS 주소로 설정해 주세요."
                    "M03" -> "서버 연결 또는 업로드 실패. 네트워크와 인증 설정을 확인하세요."
                    "M04" -> "서버 응답을 받지 못했어요. 재전송 전 사용량을 확인하세요."
                    else -> "서버 응답을 해석하지 못했어요. 8095 주소와 버전을 확인하세요."
                }
                "[$phase] $hint (${e.javaClass.simpleName})"
            }
            finally { conn?.disconnect();if(connection===conn)connection=null }
            a.runOnUiThread {
                if(worker===me && !a.isFinishing && !a.isDestroyed) {
                    worker=null;VoiceService.releaseMedia(this);progress.dismiss()
                    if(!success) LogBus.add("Media",result)
                    MaterialAlertDialogBuilder(a).setTitle(if(success) "분석 결과" else "분석 안내").setMessage(result)
                        .setNegativeButton("공유") { _,_ ->
                            a.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
                                type="text/plain";putExtra(Intent.EXTRA_TEXT,result)
                            },"분석 결과 공유"))
                        }.setPositiveButton("닫기",null)
                        .setNeutralButton("읽기"){_,_-> readReply(result,cfg.ttsRate) }.show()
                }
            }
        }
        worker=t;t.start()
    }
}
