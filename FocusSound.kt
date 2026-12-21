package com.powerlock.app

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.util.Log
import org.json.JSONObject
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

/**
 * Focus sounds: calming noise generated in code (no downloads, no audio assets).
 * White / Brown / Rain, played through AudioTracks.
 *
 * Two ways to listen, never at the same time:
 *  - the lock sound: one chosen sound, auto-played while a lock runs
 *    ([sync]/[startExplicit]/[stop]);
 *  - the mixer: the user plays 2–3 sounds together with a per-sound volume,
 *    started explicitly from the Settings sound dialog ([startMixSound],
 *    [setMixVolume], [stopMixSound]). The mixer is manual-only: it plays
 *    whether or not a lock runs, and a lock ending never stops it.
 * One shared audio-focus request covers all streams; losing focus halts
 * everything and regaining it resumes whatever was playing.
 */
object FocusSound {
    const val OFF = "off"
    const val WHITE = "white"
    const val BROWN = "brown"
    const val RAIN = "rain"

    val SOUNDS = listOf(WHITE, BROWN, RAIN)

    fun choice(ctx: Context): String = Store.settings(ctx).getString("focus_sound", OFF) ?: OFF

    fun setChoice(ctx: Context, c: String) {
        Store.settings(ctx).edit().putString("focus_sound", c).apply()
    }

    fun label(c: String): String = when (c) {
        WHITE -> L.t("White noise", "হোয়াইট নয়েজ")
        BROWN -> L.t("Brown noise", "ব্রাউন নয়েজ")
        RAIN -> L.t("Rain", "বৃষ্টি")
        else -> L.t("Off", "বন্ধ")
    }

    private const val RATE = 22050
    private const val SINGLE_VOLUME = 0.6f
    private const val DEFAULT_MIX_VOLUME = 0.6f

    /** One playing sound: its track, its writer thread, and its own stop flag. */
    private class Stream(val choice: String, val track: AudioTrack, var volume: Float) {
        @Volatile var running = true
        var worker: Thread? = null

        fun halt() {
            running = false
            worker?.interrupt()
            worker = null
            // Never join/stop on the UI thread: stopping several streams
            // used to freeze the screen. Release on a daemon thread.
            val t = track
            Thread {
                try { t.stop() } catch (_: Exception) { }
                try { t.release() } catch (_: Exception) { }
            }.apply { isDaemon = true }.start()
        }
    }

    /** Currently playing streams, keyed by sound (single sound and mix share the map). */
    private val streams = HashMap<String, Stream>()
    private var appCtx: Context? = null
    private var focusReq: AudioFocusRequest? = null
    @Volatile private var wantsPlay = false
    @Volatile private var generation = 0
    private var singleChoice = OFF

    // ---------- lock sound (one sound, auto-played during a lock) ----------

    /** Called on lock start/end and on service restart: play iff the
     * lock is actually protecting (not armed waiting) and a sound is
     * chosen. Store state is read BEFORE taking this lock: Store's
     * synchronized finalize calls stop() here, so reading Store inside
     * would invert lock order and can deadlock with the Watchdog. */
    fun sync(ctx: Context) {
        return // Build 236: sound option removed at user request
        val gen = generation
        val protecting = Store.isSessionProtecting(ctx) || Store.isLocProtecting(ctx)
        val ch = choice(ctx)
        synchronized(this) {
            if (gen != generation) return // a stop landed meanwhile: it wins
            if (protecting && ch != OFF) startInternal(ctx, explicit = false)
            else stopLocked()
        }
    }

    /** Restore mixer sounds left on before a restart/process death. */
    fun restoreMix(ctx: Context) {
        return // Build 236: sound option removed
        synchronized(this) {
            // Read the mix map under the lock: a stop landing between
            // the read and the lock must not be undone by stale data.
            val mix = mixVolumes(ctx)
            if (mix.isEmpty()) return
            generation++ // a sync() that read Store before this must not stop the restored mix
            appCtx = ctx.applicationContext
            if (!ensureFocus(ctx)) return
            for ((ch, vol) in mix) {
                if (!streams.containsKey(ch)) startStream(ch, vol)
            }
            abandonFocusIfIdle() // build 234: all failed = do not hold focus
        }
    }

    /** The user picked a sound in Settings: start right away even on silent/vibrate. */
    @Synchronized
    fun startExplicit(ctx: Context) {
        return // Build 236: sound option removed
        // Bump the token: a sync() that captured the old generation and
        // read "not protecting" before this preview must not kill it
        generation++
        if (choice(ctx) != OFF) startInternal(ctx, explicit = true)
    }

    /** Stops the lock sound. The mixer is user-controlled and keeps playing. */
    @Synchronized
    fun stop() {
        generation++
        stopLocked()
    }

    private fun stopLocked() {
        wantsPlay = false
        stopSingle()
    }

    private fun startInternal(ctx: Context, explicit: Boolean) {
        val ch = choice(ctx)
        if (ch == OFF) {
            stopSingle()
            return
        }
        if (singleChoice == ch && streams.containsKey(ch)) {
            wantsPlay = true
            return
        }
        // the mixer owns playback while it runs — never play on top of it
        if (isMixPlaying(ctx)) {
            wantsPlay = true
            return
        }
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
        // never auto-play on silent/vibrate; an explicit user choice may
        if (!explicit && am.ringerMode != AudioManager.RINGER_MODE_NORMAL) return
        appCtx = ctx.applicationContext
        wantsPlay = true
        stopSingle()
        // Build 235: an explicit choice plays even when the focus
        // request is refused (see startMixSound); auto-play still
        // respects a refusal, e.g. during a call.
        if (!ensureFocus(ctx) && !explicit) {
            wantsPlay = false
            return
        }
        if (!startStream(ch, SINGLE_VOLUME)) {
            wantsPlay = false
            abandonFocusIfIdle()
            return
        }
        singleChoice = ch
    }

    private fun stopSingle() {
        if (singleChoice != OFF) {
            streams.remove(singleChoice)?.halt()
            singleChoice = OFF
        }
        abandonFocusIfIdle()
    }

    // ---------- mixer (several sounds together, each with its own volume) ----------

    /** Persisted mixer: enabled sounds with their volumes (0..1). */
    fun mixVolumes(ctx: Context): Map<String, Float> {
        val out = HashMap<String, Float>()
        try {
            val obj = JSONObject(Store.settings(ctx).getString("mixer", "{}"))
            for (ch in SOUNDS) {
                if (obj.has(ch)) out[ch] = obj.optDouble(ch, DEFAULT_MIX_VOLUME.toDouble()).toFloat().coerceIn(0f, 1f)
            }
        } catch (e: Exception) {
            backupCorruptJson(Store.settings(ctx), "mixer", Store.settings(ctx).all["mixer"]?.toString())
            Log.e(TAG, "mixer read failed", e)
        }
        return out
    }

    private fun saveMix(ctx: Context, mix: Map<String, Float>) {
        try {
            val obj = JSONObject()
            for ((ch, v) in mix) obj.put(ch, v.toDouble())
            Store.settings(ctx).edit().putString("mixer", obj.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "mixer save failed", e)
        }
    }

    /** True when at least one mixer sound is enabled (the mix owns playback then). */
    fun isMixPlaying(ctx: Context): Boolean = mixVolumes(ctx).isNotEmpty()

    /** True only when a stream is really running now (UI truth, not saved wish). */
    @Synchronized
    fun isActuallyPlaying(ch: String): Boolean = streams[ch]?.running == true

    /** Mixer: start one sound now at [vol] (0..1). Explicit choice — plays even on silent.
     * Returns false when audio focus could not be taken (nothing is left enabled then). */
    @Synchronized
    fun startMixSound(ctx: Context, ch: String, vol: Float): Boolean {
        return false // Build 236: sound option removed
        if (ch !in SOUNDS) return false
        generation++ // explicit mixer start wins over any stale sync() still in flight
        val v = vol.coerceIn(0f, 1f)
        appCtx = ctx.applicationContext
        stopSingle() // the mix and the lock sound never play together
        val mix = mixVolumes(ctx).toMutableMap()
        mix[ch] = v
        saveMix(ctx, mix)
        if (streams.containsKey(ch)) {
            try {
                streams[ch]?.volume = v // build 216: duck-restore base
                streams[ch]?.track?.setVolume(v)
            } catch (_: Exception) {
            }
            return true
        }
        // Build 235 (phone test 2026-12-21): on the user's phone the
        // focus request is refused even with nothing else playing, and
        // the mixer then never started. This is an explicit user tap,
        // so play anyway without focus — focus is a courtesy to other
        // apps, not a permission to make sound.
        ensureFocus(ctx)
        if (!startStream(ch, v)) {
            // stream failed to start: roll the sound back out
            val rolled = mixVolumes(ctx).toMutableMap()
            rolled.remove(ch)
            saveMix(ctx, rolled)
            abandonFocusIfIdle()
            return false
        }
        return true
    }

    /** Mixer: change one sound's volume live (0..1). No-op when it isn't enabled. */
    @Synchronized
    fun setMixVolume(ctx: Context, ch: String, vol: Float) {
        val v = vol.coerceIn(0f, 1f)
        val mix = mixVolumes(ctx).toMutableMap()
        if (!mix.containsKey(ch)) return
        mix[ch] = v
        saveMix(ctx, mix)
        try {
            streams[ch]?.volume = v // build 216: duck-restore base
            streams[ch]?.track?.setVolume(v)
        } catch (_: Exception) {
        }
    }

    /** Mixer: stop one sound. */
    @Synchronized
    fun stopMixSound(ctx: Context, ch: String) {
        val mix = mixVolumes(ctx).toMutableMap()
        mix.remove(ch)
        saveMix(ctx, mix)
        streams.remove(ch)?.halt()
        abandonFocusIfIdle()
    }

    // ---------- streams + audio focus (shared by both modes) ----------

    private fun startStream(ch: String, vol: Float): Boolean {
        // Build 235: if the 22050 Hz path is dead on this device,
        // retry once at 44100 Hz before giving up.
        if (startStreamAt(ch, vol, RATE)) return true
        return startStreamAt(ch, vol, 44100)
    }

    private fun startStreamAt(ch: String, vol: Float, rate: Int): Boolean {
        var tr: AudioTrack? = null
        try {
            val minBuf = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            if (minBuf <= 0) return false // build 234: dead audio path, do not start a zombie
            val bufSize = (minBuf * 2).coerceAtLeast(rate / 2)
            tr = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(bufSize)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            if (tr.state != AudioTrack.STATE_INITIALIZED) throw IllegalStateException("track not initialized")
            tr.setVolume(vol.coerceIn(0f, 1f))
            tr.play()
            val st = Stream(ch, tr, vol.coerceIn(0f, 1f)) // build 216
            val w = Thread { writeLoop(ch, st) }
            st.worker = w
            streams[ch] = st
            w.start()
            return true
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "focus sound: start OOM", e)
            streams.remove(ch)?.halt()
            try { tr?.stop(); tr?.release() } catch (_: Exception) { }
            return false
        } catch (e: Exception) {
            Log.e(TAG, "focus sound: start failed", e)
            streams.remove(ch)?.halt()
            try {
                tr?.stop()
                tr?.release()
            } catch (_: Exception) {
            }
            return false
        }
    }

    /** Halts every stream (audio-focus loss). Playback wishes are kept, so a
     * focus regain can resume via [resumeAll].
     * Build 221 (serious batch 4): on a TRANSIENT loss (a phone call)
     * the focus request must NOT be abandoned - abandoning it meant
     * the system never sent AUDIOFOCUS_GAIN when the call ended, so
     * the sound never resumed. Only a permanent loss abandons. */
    private fun haltAll(abandonFocus: Boolean) {
        for ((_, st) in streams) st.halt()
        streams.clear()
        singleChoice = OFF
        if (abandonFocus) abandonFocusIfIdle()
    }

    /** Restarts whatever was playing before a focus loss: the mix first,
     * otherwise the lock sound when a lock is running. */
    private fun resumeAll(ctx: Context) {
        val mix = mixVolumes(ctx)
        if (mix.isNotEmpty()) {
            if (!ensureFocus(ctx)) return
            for ((ch, vol) in mix) {
                if (!streams.containsKey(ch)) startStream(ch, vol)
            }
            abandonFocusIfIdle()
            return
        }
        // wantsPlay already means a protecting lock asked for sound;
        // do not read Store inside this lock (lock-order inversion)
        if (wantsPlay) startInternal(ctx, explicit = true)
    }

    /** Requests audio focus once (shared by all streams). Returns true when held. */
    private fun ensureFocus(ctx: Context): Boolean {
        if (focusReq != null) return true
        val am = ctx.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        try {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            // Build 216 (audit C): MAY_DUCK instead of GAIN — other
            // music now only lowers its volume instead of stopping
            // completely while the focus sound plays.
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
                .setAudioAttributes(attrs)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener({ change ->
                    when (change) {
                        AudioManager.AUDIOFOCUS_LOSS -> {
                            synchronized(this) { haltAll(abandonFocus = true) }
                        }
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                            // e.g. a call: keep the focus request so
                            // AUDIOFOCUS_GAIN arrives afterwards and
                            // resumeAll restarts the sound (build 221)
                            synchronized(this) { haltAll(abandonFocus = false) }
                        }
                        // Another app wants the stage briefly: duck our
                        // own sound instead of stopping it.
                        AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                            synchronized(this) {
                                for ((_, st) in streams) {
                                    try { st.track.setVolume(st.volume * 0.2f) } catch (_: Exception) { }
                                }
                            }
                        }
                        AudioManager.AUDIOFOCUS_GAIN -> {
                            synchronized(this) {
                                for ((_, st) in streams) {
                                    try { st.track.setVolume(st.volume) } catch (_: Exception) { }
                                }
                            }
                            val c = appCtx
                            if (c != null) synchronized(this) { resumeAll(c) }
                        }
                    }
                }, Handler(Looper.getMainLooper()))
                .build()
            if (am.requestAudioFocus(req) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) return false
            focusReq = req
            return true
        } catch (e: Exception) {
            Log.e(TAG, "focus sound: audio focus failed", e)
            return false
        }
    }

    private fun abandonFocusIfIdle() {
        if (streams.isNotEmpty()) return
        try {
            val am = appCtx?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            val req = focusReq
            if (am != null && req != null) am.abandonAudioFocusRequest(req)
        } catch (_: Exception) {
        }
        focusReq = null
    }

    /** Generates the chosen noise in chunks and streams it to the track. */
    private fun writeLoop(ch: String, st: Stream) {
        val chunk = ShortArray(2048)
        val rnd = Random(System.currentTimeMillis())
        var brownLast = 0f
        var lp = 0f
        var phase = 0.0
        var deadWrites = 0
        var fastChunks = 0
        var chunks = 0
        loop@ while (st.running) {
            try {
                for (i in chunk.indices) {
                    val w = rnd.nextFloat() * 2f - 1f
                    val v = when (ch) {
                        BROWN -> {
                            brownLast = (brownLast + 0.02f * w) / 1.02f
                            (brownLast * 3.5f).coerceIn(-1f, 1f)
                        }
                        RAIN -> {
                            // low-passed noise + a slow amplitude wobble = rain-like patter
                            lp += 0.12f * (w - lp)
                            phase += 2.0 * PI * 0.09 / RATE
                            val lfo = 0.75f + 0.25f * sin(phase).toFloat()
                            (lp * 2.2f * lfo).coerceIn(-1f, 1f)
                        }
                        else -> w * 0.5f // white, gentler
                    }
                    chunk[i] = (v * 12000f).toInt().coerceIn(-32768, 32767).toShort()
                }
                if (!st.running) break
                // Build 234 (item 46): a dead sink can return 0 or eat
                // chunks instantly instead of erroring; without pacing
                // this loop pinned a CPU core for the whole lock.
                // Partial writes keep their remainder; 0-writes back
                // off then give up; a sink far faster than real time
                // (93 ms chunk in <15 ms, 100x after warmup) is dead.
                val t0 = System.nanoTime()
                var offset = 0
                while (offset < chunk.size && st.running) {
                    val written = st.track.write(chunk, offset, chunk.size - offset)
                    if (written < 0) {
                        Log.e(TAG, "focus sound: write error $written")
                        break@loop
                    }
                    if (written == 0) {
                        if (++deadWrites >= 20) {
                            Log.e(TAG, "focus sound: write stuck at 0, dead stream")
                            break@loop
                        }
                        try { Thread.sleep(50) } catch (_: InterruptedException) { break@loop }
                    } else {
                        deadWrites = 0
                        offset += written
                    }
                }
                chunks++
                if (chunks > 10 && (System.nanoTime() - t0) / 1_000_000 < 15) {
                    if (++fastChunks >= 100) {
                        Log.e(TAG, "focus sound: sink too fast, dead stream")
                        break
                    }
                } else fastChunks = 0
            } catch (e: Exception) {
                Log.e(TAG, "focus sound: write failed", e)
                break
            }
        }
        if (st.running) {
            st.running = false
            synchronized(this) {
                if (streams[ch] === st) streams.remove(ch)
                if (singleChoice == ch) singleChoice = OFF
                abandonFocusIfIdle()
            }
            try { st.track.release() } catch (_: Exception) { }
        }
    }
}
