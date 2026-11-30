package com.libexil.quakeforge.notify

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.util.Log
import com.libexil.quakeforge.data.AppSettings
import java.util.Locale

/** Spoken announcements via the system text-to-speech engine. */
object Speaker {
    private const val TAG = "QF.Speaker"
    private var tts: TextToSpeech? = null
    private var ready = false
    private var pending: Pair<String, AppSettings>? = null
    private val main = Handler(Looper.getMainLooper())
    private val shutdown = Runnable { release() }

    fun speak(ctx: Context, text: String, s: AppSettings, delayMs: Long = 0) {
        main.postDelayed({ speakNow(ctx.applicationContext, text, s) }, delayMs)
    }

    private fun speakNow(ctx: Context, text: String, s: AppSettings) {
        try {
            val am = ctx.getSystemService(AudioManager::class.java)
            if (am != null && am.ringerMode != AudioManager.RINGER_MODE_NORMAL && !s.ttsWhenSilent) {
                Log.i(TAG, "Phone is silent/vibrate; skipping speech")
                return
            }
            main.removeCallbacks(shutdown)
            val t = tts
            if (t == null) {
                pending = text to s
                tts = TextToSpeech(ctx) { status ->
                    ready = status == TextToSpeech.SUCCESS
                    if (ready) {
                        tts?.setLanguage(Locale.getDefault())
                        pending?.let { (txt, st) -> say(txt, st) }
                    } else Log.w(TAG, "TTS init failed: $status")
                    pending = null
                }
            } else if (ready) say(text, s) else pending = text to s
            main.postDelayed(shutdown, 60_000)   // free the engine when idle
        } catch (e: Exception) {
            Log.e(TAG, "Speech failed", e)
        }
    }

    private fun say(text: String, s: AppSettings) {
        val t = tts ?: return
        val usage = if (s.ttsWhenSilent) AudioAttributes.USAGE_ALARM else AudioAttributes.USAGE_ASSISTANCE_SONIFICATION
        t.setAudioAttributes(AudioAttributes.Builder().setUsage(usage)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
        t.setSpeechRate(s.ttsRate.coerceIn(0.5f, 2.0f))
        t.speak(text, TextToSpeech.QUEUE_FLUSH, null, "qf-${System.currentTimeMillis()}")
    }

    private fun release() {
        try { tts?.shutdown() } catch (_: Exception) {}
        tts = null
        ready = false
    }
}
