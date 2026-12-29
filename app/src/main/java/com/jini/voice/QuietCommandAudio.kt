package com.jini.voice

import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.ParcelFileDescriptor
import kotlin.math.*

/** Adaptive command PCM. No recordings persisted. Noise mode is not a TV voice separator. */
internal class QuietCommandAudio(private val initialAmbient: Double) : AutoCloseable {
    private val pipe = ParcelFileDescriptor.createPipe()
    val input = pipe[0]
    private val output = pipe[1]
    @Volatile private var running = true
    @Volatile private var recorder: AudioRecord? = null
    @Volatile var noisyMode = initialAmbient < 0 || initialAmbient >= 100.0
        private set
    @Volatile var acceptedFrames = 0
        private set
    @Volatile var sentSamples = 0
        private set
    fun start(onFirstSamples: () -> Unit) {
        Thread({
            var rec: AudioRecord? = null
            var frames = 0
            var sent = 0
            try {
                val size = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                check(size > 0)
                rec = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, max(size, 6400))
                recorder = rec
                check(rec.state == AudioRecord.STATE_INITIALIZED)
                if (!running) return@Thread
                rec.startRecording()
                LogBus.add("명령마이크", "Adaptive PCM 시작 · VOICE_RECOGNITION · 16kHz")
                val samples = ShortArray(320)
                val bytes = ByteArray(640)
                val bands = Array(4) { DoubleArray(320) }
                val history = Array(4) { DoubleArray(100) }
                val floors = DoubleArray(4) { 12.0 }
                val gains = DoubleArray(4) { 1.0 }
                val lp = DoubleArray(4)
                val alpha = doubleArrayOf(100.0, 350.0, 1800.0, 3800.0).map { 1.0-exp(-2.0*PI*it/16000.0) }
                var gain = 1.0
                var noisy = noisyMode
                var modeVotes = if(noisy) 4 else -4
                var quietFrames = 0
                var speechFrames = 0
                ParcelFileDescriptor.AutoCloseOutputStream(output).use { stream ->
                    while (running && frames < 750) {
                        val n = rec.read(samples, 0, samples.size)
                        if (n <= 0) { if (running) LogBus.add("명령마이크", "PCM read 오류=$n"); break }
                        val energy = DoubleArray(4)
                        for (i in 0 until n) {
                            val x = samples[i].toDouble()
                            for (b in 0..3) lp[b] += alpha[b]*(x-lp[b])
                            for (b in 0..3) {
                                val v = if (b == 3) x-lp[3] else lp[b+1]-lp[b]
                                bands[b][i] = v
                                energy[b] += v*v
                            }
                        }
                        val rms = DoubleArray(4) { sqrt(energy[it]/n) }
                        for (b in 0..3) history[b][frames%100] = rms[b]
                        frames++
                        if (frames >= 15 && frames%5 == 0) {
                            val count = min(frames,100)
                            for (b in 0..3) {
                                val q = history[b].copyOf(count).sortedArray()[(count-1)/5]
                                floors[b] = (floors[b]*.65+q*.35).coerceAtLeast(3.0)
                            }
                            val ambient = sqrt(floors.sumOf { it*it })
                            modeVotes = (modeVotes + if (ambient > 100.0) 1 else if (ambient < 65.0) -1 else 0).coerceIn(-4,4)
                            val next = if (noisy) modeVotes > -4 else modeVotes >= 3
                            if (next != noisy) { noisy = next; noisyMode = next; LogBus.add("명령마이크", "환경 전환: ${if(noisy) "배경소음" else "조용함"} · floor=${ambient.toInt()}") }
                        }
                        val ambient = sqrt(floors.sumOf { it*it })
                        val raw = sqrt(energy.sum()/n)
                        val voiced = raw > max(if(noisy) 45.0 else 12.0, ambient * if(noisy) 2.2 else 1.15)
                        if (voiced) { speechFrames++; acceptedFrames++; quietFrames=0 } else quietFrames++
                        for (b in 0..3) {
                            val ratio = floors[b]/max(rms[b],1.0)
                            val target = if(noisy) sqrt(max(.04, 1.0-2.2*ratio*ratio)) else 1.0
                            val weight = if(noisy) doubleArrayOf(.60,1.0,1.0,.65)[b] else 1.0
                            gains[b] += .22*(target*weight-gains[b])
                        }
                        var e=0.0; var peak=1.0
                        val clean=DoubleArray(n)
                        for(i in 0 until n) { var v=0.0; for(b in 0..3) v+=bands[b][i]*gains[b]; clean[i]=v; e+=v*v; peak=max(peak,abs(v)) }
                        val level=sqrt(e/n)
                        val cap=if(noisy) 2.0 else 10.0
                        val target=min(cap, min((if(noisy) 2300.0 else 2500.0)/max(level,1.0), 27000.0/peak)).coerceAtLeast(.1)
                        val desired=if(noisy && !voiced) min(target,.45) else target
                        gain=if(desired<gain) desired else gain*.65+desired*.35
                        val safe=min(gain,27000.0/peak)
                        for(i in 0 until n) { val v=(clean[i]*safe).toInt().coerceIn(-32768,32767); bytes[i*2]=v.toByte(); bytes[i*2+1]=(v shr 8).toByte() }
                        stream.write(bytes,0,n*2); sent+=n; sentSamples=sent
                        if (frames == 1) onFirstSamples()
                        if(frames%50==0) LogBus.add("명령마이크", "${if(noisy) "소음" else "조용"} · RMS=${raw.toInt()} · floor=${ambient.toInt()} · gain=${String.format(java.util.Locale.US,"%.1f",safe)}x · PCM=$sent")
                        if(speechFrames>=8 && quietFrames>=125 && !noisy) break
                    }
                }
            } catch (e: Exception) {
                if(running) LogBus.add("명령마이크", "PCM 실패: ${e.javaClass.simpleName}: ${e.message}")
            } finally {
                try { rec?.stop() } catch (_: Exception) {}
                try { rec?.release() } catch (_: Exception) {}
                recorder=null
                try { output.close() } catch (_: Exception) {}
                LogBus.add("명령마이크", "PCM 종료 · frames=$frames · samples=$sent")
            }
        }, "jini-adaptive-command").start()
    }
    override fun close() {
        running=false
        try { recorder?.stop() } catch (_: Exception) {}
        try { input.close() } catch (_: Exception) {}
        try { output.close() } catch (_: Exception) {}
    }
}
