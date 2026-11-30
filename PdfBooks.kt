package com.powerlock.app

import android.app.AlertDialog
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.SystemClock
import android.provider.OpenableColumns
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

// =====================================================================
// PDF BOOK LIBRARY — "আমার বই" (build 126: library + reader;
// build 127: bookmarks, night mode, notes — plus the setItems
// Array<CharSequence> compile fix that failed build 126's run #98)
// build 128: auto-scroll, sepia theme (night becomes a 3-way theme),
// one-tap resume button on book rows, library title search,
// focus timer, in-book search via PdfBox-Android (text extraction +
// per-book cache).
// build 130: page-turn sound (generated noise burst, toggleable),
// daily reading goal + encouragement when met, in-book search history
// (last 10, tap to re-search, clear option), font-size slider (render
// zoom — pages are bitmaps, so zoom IS the text size), page-colour
// picker (white / soft sepia / dark — the existing 3-way theme, now a
// picker instead of a cycle button), weekly reading report (last 7 days
// from the same per-day minutes store as the daily goal).
// build 131: "আমার বই" becomes its own full-screen bottom-nav tab
// ("বই") instead of a small card in the Stats grid opening a small
// dialog; the library and the reader are both full-screen now, with a
// prominent "শেষ পড়া বই" resume card at the top of the library.
// The user adds their own PDF books from the phone
// BEFORE a lock starts, then reads them DURING the lock, whenever they
// want — no other app needed, no internet needed. Books are copied into
// the app's private storage (filesDir/books/) and organised into
// categories. Adding is disabled during a lock: the system file picker
// would be blocked then anyway, so the button says so instead of failing.
// =====================================================================

/** One PDF book in the library. [lastPage] is 0-based (the resume point). */
data class PdfBook(
    val id: String,
    val title: String,
    val fileName: String,
    val category: String,
    val addedAt: Long,
    val pageCount: Int,
    val lastPage: Int
)

/** A PDF that was just picked and copied, waiting for its category. */
data class PendingPdf(val title: String, val fileName: String, val pageCount: Int)

/** One saved bookmark: a page in a book. [addedAt] is its unique id. */
data class PdfMark(val page: Int, val addedAt: Long)

/** One note written while reading, tied to a page. [addedAt] is its unique id. */
data class PdfNote(val page: Int, val text: String, val addedAt: Long)

/** One search hit: the page and a short snippet of the matching line. */
data class PdfSearchResult(val page: Int, val snippet: String)

/** A finished search: hits, plus whether the book has any text at all. */
data class PdfSearchOutcome(val hits: List<PdfSearchResult>, val hasText: Boolean)

/** Colour matrix that inverts a page (white pages become dark) for night reading. */
private val INVERT_MATRIX = ColorMatrix(
    floatArrayOf(
        -1f, 0f, 0f, 0f, 255f,
        0f, -1f, 0f, 0f, 255f,
        0f, 0f, -1f, 0f, 255f,
        0f, 0f, 0f, 1f, 0f
    )
)

/** Warm sepia matrix: white pages become old-paper cream, black text stays black. */
private val SEPIA_MATRIX = ColorMatrix(
    floatArrayOf(
        0.393f, 0.769f, 0.189f, 0f, 0f,
        0.349f, 0.686f, 0.168f, 0f, 0f,
        0.272f, 0.534f, 0.131f, 0f, 0f,
        0f, 0f, 0f, 1f, 0f
    )
)

/** Renders a copy of a page bitmap through a colour matrix (night / sepia). */
private fun tintBitmap(src: Bitmap, matrix: ColorMatrix): Bitmap {
    val out = Bitmap.createBitmap(src.width, src.height, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(out)
    val paint = Paint()
    paint.colorFilter = ColorMatrixColorFilter(matrix)
    canvas.drawBitmap(src, 0f, 0f, paint)
    return out
}

/**
 * Soft page-flip sound (build 130): a short (~180 ms) filtered-noise
 * burst generated at runtime and played through AudioTrack — no audio
 * file is bundled (the push tooling only handles text files), and the
 * volume is kept low on purpose. Played only when the page actually
 * changes, and only while the reader setting is on.
 */
object PageFlipSound {
    private const val SR = 22050
    private var pcm: ByteArray? = null

    private fun buffer(): ByteArray {
        pcm?.let { return it }
        val n = (SR * 0.18).toInt()
        val out = ByteArray(n * 2)
        var prev = 0f
        for (i in 0 until n) {
            val t = i.toFloat() / n
            // White noise, softened by a one-pole low-pass, decaying fast.
            val white = (Math.random() * 2.0 - 1.0).toFloat()
            prev += 0.25f * (white - prev)
            val env = (1f - t) * (1f - t) * 0.35f
            val s = (prev * env * 32767f).toInt().coerceIn(-32768, 32767)
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        pcm = out
        return out
    }

    fun play(ctx: Context) {
        if (!PdfBooks.pageSoundOn(ctx)) return
        try {
            val data = buffer()
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SR)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build()
                )
                .setBufferSizeInBytes(data.size)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()
            track.setVolume(0.6f)
            track.write(data, 0, data.size)
            track.play()
            Handler(Looper.getMainLooper()).postDelayed({
                try {
                    track.stop()
                    track.release()
                } catch (_: Exception) {
                }
            }, 300L)
        } catch (e: Exception) {
            Log.e(TAG, "page flip sound failed", e)
        }
    }
}

object PdfBooks {
    private const val KEY = "pdf_books_v1"

    /** Default categories offered when adding a book. */
    val DEFAULT_CATEGORIES = listOf("গল্প", "উপন্যাস", "ধর্ম", "ইতিহাস", "পড়াশোনা", "অন্যান্য")

    fun booksDir(ctx: Context): File {
        val d = File(ctx.filesDir, "books")
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun fileFor(ctx: Context, book: PdfBook): File = File(booksDir(ctx), book.fileName)

    /** All books, newest first. A corrupt entry list reads as empty. */
    fun all(ctx: Context): List<PdfBook> {
        val out = ArrayList<PdfBook>()
        try {
            val arr = JSONArray(Store.settings(ctx).getString(KEY, "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(
                    PdfBook(
                        id = o.optString("id"),
                        title = o.optString("title"),
                        fileName = o.optString("file"),
                        category = o.optString("cat", "অন্যান্য"),
                        addedAt = o.optLong("added", 0),
                        pageCount = o.optInt("pages", 0),
                        lastPage = o.optInt("last", 0)
                    )
                )
            }
        } catch (e: Exception) {
            Log.e(TAG, "pdf books load failed", e)
        }
        return out.filter { it.id.isNotEmpty() && it.fileName.isNotEmpty() }
            .sortedByDescending { it.addedAt }
    }

    private fun save(ctx: Context, list: List<PdfBook>) {
        try {
            val arr = JSONArray()
            for (b in list) {
                val o = JSONObject()
                o.put("id", b.id)
                o.put("title", b.title)
                o.put("file", b.fileName)
                o.put("cat", b.category)
                o.put("added", b.addedAt)
                o.put("pages", b.pageCount)
                o.put("last", b.lastPage)
                arr.put(o)
            }
            Store.settings(ctx).edit().putString(KEY, arr.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "pdf books save failed", e)
        }
    }

    /** Categories for the add dialog: defaults first, then any custom ones already used. */
    fun categories(ctx: Context): List<String> {
        val used = all(ctx).map { it.category }.distinct()
        val out = ArrayList<String>()
        for (c in DEFAULT_CATEGORIES) if (c !in out) out.add(c)
        for (c in used) if (c !in out) out.add(c)
        return out
    }

    /** Categories that have at least one book, defaults first. */
    fun orderedCategories(books: List<PdfBook>): List<String> {
        val used = books.map { it.category }.distinct()
        val out = ArrayList<String>()
        for (c in DEFAULT_CATEGORIES) if (c in used) out.add(c)
        for (c in used) if (c !in out) out.add(c)
        return out
    }

    fun add(ctx: Context, title: String, fileName: String, category: String, pageCount: Int): PdfBook {
        val book = PdfBook(
            UUID.randomUUID().toString(), title, fileName, category,
            System.currentTimeMillis(), pageCount, 0
        )
        val list = all(ctx).toMutableList()
        list.add(book)
        save(ctx, list)
        return book
    }

    /** Removes the entry and its file, plus its bookmarks and notes. */
    fun remove(ctx: Context, id: String) {
        val list = all(ctx)
        val book = list.firstOrNull { it.id == id } ?: return
        try {
            File(booksDir(ctx), book.fileName).delete()
        } catch (_: Exception) {
        }
        val bm = loadMap(ctx, BM_KEY)
        bm.remove(id)
        saveMap(ctx, BM_KEY, bm)
        val nt = loadMap(ctx, NOTE_KEY)
        nt.remove(id)
        saveMap(ctx, NOTE_KEY, nt)
        try {
            File(booksDir(ctx), id + ".txt").delete()
        } catch (_: Exception) {
        }
        save(ctx, list.filter { it.id != id })
    }

    /** Remembers the resume page for a book (+ when it was last read,
     * so the library can show the "শেষ পড়া বই" resume card). */
    fun setLastPage(ctx: Context, id: String, page: Int) {
        val list = all(ctx).map {
            if (it.id == id) it.copy(lastPage = page.coerceAtLeast(0)) else it
        }
        save(ctx, list)
        val m = loadMap(ctx, LASTREAD_KEY)
        m.put(id, System.currentTimeMillis())
        saveMap(ctx, LASTREAD_KEY, m)
    }

    /** The book read most recently (by resume time), if any. */
    fun lastReadBook(ctx: Context): PdfBook? {
        val times = loadMap(ctx, LASTREAD_KEY)
        var best: PdfBook? = null
        var bestAt = -1L
        for (b in all(ctx)) {
            val at = times.optLong(b.id, -1)
            if (at > bestAt) {
                bestAt = at
                best = b
            }
        }
        return best
    }

    // ---- Bookmarks & notes (build 127): per book, in SharedPreferences
    // JSON as {bookId: [{page, addedAt}]} and {bookId: [{page, text, addedAt}]}.
    // Separate from the last-page resume point above.
    private const val BM_KEY = "pdf_marks_v1"
    private const val NOTE_KEY = "pdf_notes_v1"
    private const val NIGHT_KEY = "pdf_night_mode"
    private const val LASTREAD_KEY = "pdf_lastread_v1"

    private fun loadMap(ctx: Context, key: String): JSONObject {
        return try {
            JSONObject(Store.settings(ctx).getString(key, "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
    }

    private fun saveMap(ctx: Context, key: String, obj: JSONObject) {
        Store.settings(ctx).edit().putString(key, obj.toString()).apply()
    }

    /** Bookmarks of one book, in page order. */
    fun bookmarks(ctx: Context, bookId: String): List<PdfMark> {
        val out = ArrayList<PdfMark>()
        try {
            val arr = loadMap(ctx, BM_KEY).optJSONArray(bookId) ?: return out
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(PdfMark(o.optInt("page", 0), o.optLong("added", 0)))
            }
        } catch (e: Exception) {
            Log.e(TAG, "pdf marks load failed", e)
        }
        return out.sortedBy { it.page }
    }

    private fun saveMarks(ctx: Context, bookId: String, list: List<PdfMark>) {
        val map = loadMap(ctx, BM_KEY)
        val arr = JSONArray()
        for (m in list.sortedBy { it.page }) {
            val o = JSONObject()
            o.put("page", m.page)
            o.put("added", m.addedAt)
            arr.put(o)
        }
        map.put(bookId, arr)
        saveMap(ctx, BM_KEY, map)
    }

    /** Saves the page as a bookmark. False when this page is already bookmarked. */
    fun addBookmark(ctx: Context, bookId: String, page: Int): Boolean {
        val list = bookmarks(ctx, bookId).toMutableList()
        if (list.any { it.page == page }) return false
        list.add(PdfMark(page, System.currentTimeMillis()))
        saveMarks(ctx, bookId, list)
        return true
    }

    fun removeBookmark(ctx: Context, bookId: String, addedAt: Long) {
        saveMarks(ctx, bookId, bookmarks(ctx, bookId).filter { it.addedAt != addedAt })
    }

    /** Notes of one book, in page order. */
    fun notes(ctx: Context, bookId: String): List<PdfNote> {
        val out = ArrayList<PdfNote>()
        try {
            val arr = loadMap(ctx, NOTE_KEY).optJSONArray(bookId) ?: return out
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                out.add(PdfNote(o.optInt("page", 0), o.optString("text"), o.optLong("added", 0)))
            }
        } catch (e: Exception) {
            Log.e(TAG, "pdf notes load failed", e)
        }
        return out.sortedBy { it.page }
    }

    private fun saveNotes(ctx: Context, bookId: String, list: List<PdfNote>) {
        val map = loadMap(ctx, NOTE_KEY)
        val arr = JSONArray()
        for (n in list.sortedBy { it.page }) {
            val o = JSONObject()
            o.put("page", n.page)
            o.put("text", n.text)
            o.put("added", n.addedAt)
            arr.put(o)
        }
        map.put(bookId, arr)
        saveMap(ctx, NOTE_KEY, map)
    }

    fun addNote(ctx: Context, bookId: String, page: Int, text: String) {
        val list = notes(ctx, bookId).toMutableList()
        list.add(PdfNote(page, text, System.currentTimeMillis()))
        saveNotes(ctx, bookId, list)
    }

    fun removeNote(ctx: Context, bookId: String, addedAt: Long) {
        saveNotes(ctx, bookId, notes(ctx, bookId).filter { it.addedAt != addedAt })
    }

    // ---- Reading theme (build 128): "normal" | "sepia" | "night".
    // Replaces the build-127 night on/off switch; a stored night=true
    // from build 127 migrates to "night". Remembered across books/restarts.
    private const val THEME_KEY = "pdf_theme"

    fun theme(ctx: Context): String {
        val p = Store.settings(ctx)
        p.getString(THEME_KEY, null)?.let { return it }
        return if (p.getBoolean(NIGHT_KEY, false)) "night" else "normal"
    }

    fun setTheme(ctx: Context, t: String) {
        Store.settings(ctx).edit().putString(THEME_KEY, t).apply()
    }

    // ---- Page-turn sound (build 130): on by default, toggleable in the
    // reader settings. The sound itself is generated (see PageFlipSound),
    // so no audio file is needed.
    private const val SOUND_KEY = "pdf_page_sound"

    fun pageSoundOn(ctx: Context): Boolean =
        Store.settings(ctx).getBoolean(SOUND_KEY, true)

    fun setPageSoundOn(ctx: Context, on: Boolean) {
        Store.settings(ctx).edit().putBoolean(SOUND_KEY, on).apply()
    }

    // ---- Daily reading goal (build 130): goal in minutes (default 30),
    // changeable in the reader settings or from the library. Reading time
    // is stored as seconds per day (yyyy-MM-dd), so a goal reached at
    // 23:59 still counts and a new day starts fresh. The weekly report
    // (build 130) reads this same store.
    private const val GOAL_KEY = "pdf_daily_goal_min"
    private const val READ_KEY = "pdf_read_secs_v1"
    private const val GOAL_MET_KEY = "pdf_goal_met_date"

    fun dailyGoal(ctx: Context): Int =
        Store.settings(ctx).getInt(GOAL_KEY, 30).coerceIn(5, 300)

    fun setDailyGoal(ctx: Context, minutes: Int) {
        Store.settings(ctx).edit().putInt(GOAL_KEY, minutes.coerceIn(5, 300)).apply()
    }

    private fun todayKey(): String =
        SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date(System.currentTimeMillis()))

    private fun readSecsMap(ctx: Context): JSONObject {
        return try {
            JSONObject(Store.settings(ctx).getString(READ_KEY, "{}") ?: "{}")
        } catch (_: Exception) {
            JSONObject()
        }
    }

    /** Seconds read today (all books combined). */
    fun todayReadSeconds(ctx: Context): Long =
        readSecsMap(ctx).optLong(todayKey(), 0L)

    fun todayReadMinutes(ctx: Context): Int = (todayReadSeconds(ctx) / 60).toInt()

    fun goalMetToday(ctx: Context): Boolean =
        todayReadMinutes(ctx) >= dailyGoal(ctx)

    /** Adds reading seconds to today's total (days older than 30 pruned). */
    fun addReadSeconds(ctx: Context, seconds: Long) {
        if (seconds <= 0) return
        try {
            val map = readSecsMap(ctx)
            val key = todayKey()
            map.put(key, map.optLong(key, 0L) + seconds)
            val cutoff = SimpleDateFormat("yyyy-MM-dd", Locale.US)
                .format(Date(System.currentTimeMillis() - 30L * 24 * 3600 * 1000))
            val keys = map.keys()
            val drop = ArrayList<String>()
            while (keys.hasNext()) {
                val k = keys.next()
                if (k < cutoff) drop.add(k)
            }
            for (k in drop) map.remove(k)
            Store.settings(ctx).edit().putString(READ_KEY, map.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "pdf read secs save failed", e)
        }
    }

    /** The goal cheer was already shown today (once per day only). */
    fun goalCheerShownToday(ctx: Context): Boolean =
        Store.settings(ctx).getString(GOAL_MET_KEY, "") == todayKey()

    fun markGoalCheerShown(ctx: Context) {
        Store.settings(ctx).edit().putString(GOAL_MET_KEY, todayKey()).apply()
    }

    // ---- Weekly reading report (build 130): minutes per day for the
    // last 7 days (today last), from the same per-day store as the goal.
    // Day label is the Bengali weekday name; today is marked "(আজ)".
    data class DayMinutes(val label: String, val minutes: Int, val isToday: Boolean)

    fun last7Days(ctx: Context): List<DayMinutes> {
        val map = readSecsMap(ctx)
        val out = ArrayList<DayMinutes>()
        val cal = Calendar.getInstance()
        for (back in 6 downTo 0) {
            cal.timeInMillis = System.currentTimeMillis() - back.toLong() * 24 * 3600 * 1000
            val key = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(cal.time)
            val dow = cal.get(Calendar.DAY_OF_WEEK) // 1=Sun .. 7=Sat
            val idx = (dow + 5) % 7 // L.dayLong: 0=Mon .. 6=Sun
            val name = L.dayLong(idx)
            val isToday = back == 0
            val label = if (isToday) "$name (আজ)" else name
            out.add(DayMinutes(label, (map.optLong(key, 0L) / 60).toInt(), isToday))
        }
        return out
    }

    // ---- In-book search history (build 130): last 10 search terms,
    // most recent first. Tapping one searches it again.
    private const val HIST_KEY = "pdf_search_history_v1"
    private const val HIST_MAX = 10

    fun searchHistory(ctx: Context): List<String> {
        val out = ArrayList<String>()
        try {
            val arr = JSONArray(Store.settings(ctx).getString(HIST_KEY, "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val s = arr.optString(i)
                if (s.isNotBlank()) out.add(s)
            }
        } catch (e: Exception) {
            Log.e(TAG, "pdf search history load failed", e)
        }
        return out
    }

    fun addSearchHistory(ctx: Context, query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        try {
            val list = searchHistory(ctx).toMutableList()
            list.remove(q)
            list.add(0, q)
            val arr = JSONArray()
            for (s in list.take(HIST_MAX)) arr.put(s)
            Store.settings(ctx).edit().putString(HIST_KEY, arr.toString()).apply()
        } catch (e: Exception) {
            Log.e(TAG, "pdf search history save failed", e)
        }
    }

    fun clearSearchHistory(ctx: Context) {
        Store.settings(ctx).edit().remove(HIST_KEY).apply()
    }

    // ---- In-book search (build 128): PdfBox-Android extracts the text
    // per page (lazily, on first search) and caches it in a .txt file
    // next to the PDF, so later searches are instant. Scanned/image-only
    // books have no text layer — the UI says so honestly.
    private const val SEARCH_MARK = "\u0001PAGE\u0001"

    fun searchCacheFile(ctx: Context, book: PdfBook): File =
        File(booksDir(ctx), book.id + ".txt")

    /** Parses a cached text file back into per-page text, or null when corrupt. */
    private fun parseSearchCache(text: String): List<String>? {
        val chunks = text.split(SEARCH_MARK).drop(1)
        if (chunks.isEmpty()) return null
        val pages = ArrayList<String>()
        for (c in chunks) {
            val nl = c.indexOf('\n')
            if (nl < 0) return null
            val pg = c.substring(0, nl).toIntOrNull() ?: return null
            while (pages.size <= pg) pages.add("")
            pages[pg] = c.substring(nl + 1)
        }
        return pages
    }

    /**
     * All page texts of a book: from the cache when valid, else extracted
     * with PdfBox on this (background) thread. [onProgress] gets
     * (donePages, totalPages) during extraction. Null when the PDF cannot
     * be opened at all.
     */
    fun extractAllPages(
        ctx: Context,
        book: PdfBook,
        onProgress: ((Int, Int) -> Unit)?
    ): List<String>? {
        val cache = searchCacheFile(ctx, book)
        if (cache.exists()) {
            try {
                val parsed = parseSearchCache(cache.readText())
                if (parsed != null && parsed.size == book.pageCount) return parsed
            } catch (_: Exception) {
            }
        }
        return try {
            val doc = PDDocument.load(fileFor(ctx, book))
            try {
                val total = doc.numberOfPages
                val out = ArrayList<String>()
                val stripper = PDFTextStripper()
                val sb = StringBuilder()
                for (i in 0 until total) {
                    stripper.setStartPage(i + 1)
                    stripper.setEndPage(i + 1)
                    val t = try {
                        stripper.getText(doc) ?: ""
                    } catch (_: Exception) {
                        ""
                    }
                    out.add(t)
                    sb.append(SEARCH_MARK).append(i).append("\n").append(t).append("\n")
                    onProgress?.invoke(i + 1, total)
                }
                try {
                    cache.writeText(sb.toString())
                } catch (_: Exception) {
                }
                out
            } finally {
                try {
                    doc.close()
                } catch (_: Exception) {
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "pdf search extract failed", e)
            null
        }
    }

    /** Case-insensitive substring search over all pages. Null when extraction failed. */
    fun searchBook(
        ctx: Context,
        book: PdfBook,
        query: String,
        onProgress: ((Int, Int) -> Unit)?
    ): PdfSearchOutcome? {
        val pages = extractAllPages(ctx, book, onProgress) ?: return null
        val q = query.lowercase()
        val hits = ArrayList<PdfSearchResult>()
        var hasText = false
        for ((i, text) in pages.withIndex()) {
            if (text.isNotBlank()) hasText = true
            val low = text.lowercase()
            val idx = low.indexOf(q)
            if (idx < 0) continue
            val start = (idx - 40).coerceAtLeast(0)
            val end = (idx + q.length + 40).coerceAtMost(text.length)
            var snip = text.substring(start, end).replace(Regex("\\s+"), " ").trim()
            if (start > 0) snip = "…$snip"
            if (end < text.length) snip = "$snip…"
            hits.add(PdfSearchResult(i, snip))
        }
        return PdfSearchOutcome(hits, hasText)
    }

    /** Page count of a PDF file, or -1 when it cannot be opened. */
    fun pageCountOf(file: File): Int {
        var pfd: ParcelFileDescriptor? = null
        var renderer: PdfRenderer? = null
        return try {
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd)
            renderer.pageCount
        } catch (e: Exception) {
            Log.e(TAG, "pdf count failed", e)
            -1
        } finally {
            try {
                renderer?.close()
            } catch (_: Exception) {
            }
            try {
                pfd?.close()
            } catch (_: Exception) {
            }
        }
    }

    /**
     * Copies a picked PDF (Storage Access Framework URI) into the app's
     * private books folder. Returns null when the file is not a readable PDF.
     */
    fun copyFromUri(ctx: Context, uri: Uri): PendingPdf? {
        return try {
            var name = "book.pdf"
            ctx.contentResolver.query(uri, null, null, null, null)?.use { cur ->
                val idx = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0 && cur.moveToFirst()) {
                    cur.getString(idx)?.let { if (it.isNotBlank()) name = it }
                }
            }
            val title = name.removeSuffix(".pdf").removeSuffix(".PDF").ifBlank { "বই" }
            val fileName = UUID.randomUUID().toString() + ".pdf"
            val out = File(booksDir(ctx), fileName)
            ctx.contentResolver.openInputStream(uri)?.use { input ->
                FileOutputStream(out).use { o -> input.copyTo(o) }
            } ?: return null
            val pages = pageCountOf(out)
            if (pages <= 0) {
                out.delete()
                return null
            }
            PendingPdf(title, fileName, pages)
        } catch (e: Exception) {
            Log.e(TAG, "pdf copy failed", e)
            null
        }
    }
}

/** The "আমার বই" tab (build 131): the library as a full-screen tab
 * page — header, search, a "শেষ পড়া বই" resume card, then category
 * chips and book rows below. Replaces the old small dialog window. */
fun MainActivity.buildPdfLibraryScreen(): View {
    var selectedCat = "সব"
    var titleQuery = ""
    val root = LinearLayout(this)
    root.orientation = LinearLayout.VERTICAL
    root.setPadding(dp(20), dp(16), dp(20), dp(24))
    // Header, like the Home tab: green book tile + title.
    val header = LinearLayout(this)
    header.gravity = Gravity.CENTER_VERTICAL
    val tile = LinearLayout(this)
    tile.gravity = Gravity.CENTER
    tile.background = rounded(Color.parseColor("#14392A"), dp(16).toFloat())
    tile.addView(IconView(this, Ic.BOOK, C.primary), lp(dp(30), dp(30)))
    header.addView(tile, lp(dp(52), dp(52)))
    val names = LinearLayout(this)
    names.orientation = LinearLayout.VERTICAL
    names.addView(tv(L.t("My books", "আমার বই"), 24f, C.text, 1))
    names.addView(tv(L.t("PDF books", "পিডিএফ বই"), 12f, C.muted, 1))
    header.addView(names, lp(0, WRAP, l = dp(14), weight = 1f))
    root.addView(header, lp(MATCH, WRAP, b = dp(12)))
    val sv = ScrollView(this)
    sv.isVerticalScrollBarEnabled = false
    val col = LinearLayout(this)
    col.orientation = LinearLayout.VERTICAL
    sv.addView(col, lp(MATCH, WRAP))
    fun rebuild() {
        col.removeAllViews()
        PdfBooks.lastReadBook(this)?.let {
            col.addView(buildPdfResumeCard(it), lp(MATCH, WRAP, b = dp(12)))
        }
        col.addView(
            buildPdfLibraryBody(selectedCat, titleQuery) { c ->
                selectedCat = c
                rebuild()
            },
            lp(MATCH, WRAP)
        )
    }
    val searchEt = edit(L.t("Search books…", "বই খুঁজুন…"), false)
    searchEt.gravity = Gravity.START or Gravity.CENTER_VERTICAL
    searchEt.addTextChangedListener(object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            titleQuery = s?.toString()?.trim() ?: ""
            rebuild()
        }
    })
    root.addView(searchEt, lp(MATCH, WRAP, b = dp(12)))
    root.addView(sv, lp(MATCH, 0, weight = 1f))
    rebuild()
    pdfLibraryRefresh = { rebuild() }
    return root
}

/** Prominent "শেষ পড়া বই" card at the top of the library tab (build 131):
 * title, progress bar, and a one-tap "এখান থেকে পড়ো" button reusing
 * the existing last-page resume store. */
private fun MainActivity.buildPdfResumeCard(book: PdfBook): View {
    val c = card(20)
    c.addView(section(L.t("Last read book", "শেষ পড়া বই")))
    c.addView(tv(book.title, 17f, C.text, 1), lp(MATCH, WRAP, t = dp(6)))
    val pct = if (book.pageCount > 0) {
        ((book.lastPage + 1) * 100 / book.pageCount).coerceIn(0, 100)
    } else {
        0
    }
    c.addView(
        tv(
            book.category + " · " + L.t("Page ", "পৃষ্ঠা ") +
                L.num((book.lastPage + 1).toString()) + " / " +
                L.num(book.pageCount.toString()) +
                " (" + L.num(pct.toString()) + "%)",
            13f, C.muted
        ),
        lp(MATCH, WRAP, t = dp(4))
    )
    // Progress bar: green fill over the card background.
    val barRow = LinearLayout(this)
    barRow.orientation = LinearLayout.HORIZONTAL
    val fill = View(this)
    fill.background = rounded(C.mint, dp(4).toFloat())
    barRow.addView(fill, lp(0, dp(8), weight = pct.coerceAtLeast(1).toFloat()))
    if (pct < 100) {
        val rest = View(this)
        rest.background = rounded(C.card2, dp(4).toFloat())
        barRow.addView(rest, lp(0, dp(8), weight = (100 - pct).toFloat()))
    }
    c.addView(barRow, lp(MATCH, WRAP, t = dp(10)))
    val btn = primaryBtn(
        if (book.lastPage > 0) L.t("Continue reading", "এখান থেকে পড়ো")
        else L.t("Start reading", "পড়া শুরু করো")
    )
    btn.setOnClickListener { openPdfReader(book) }
    c.addView(btn, lp(MATCH, dp(48), t = dp(12)))
    return c
}

/** Library content, built fresh on every refresh (dialog bodies must not be reused). */
private fun MainActivity.buildPdfLibraryBody(
    selectedCat: String,
    titleQuery: String,
    onSelectCat: (String) -> Unit
): View {
    val c = card()
    c.addView(section(L.t("My books", "আমার বই")))
    val books = PdfBooks.all(this)
    c.addView(
        tv(
            L.t(
                "Your own PDF books — read them during a lock, anytime.",
                "আপনার নিজের পিডিএফ বই — লক চলাকালীন যেকোনো সময় পড়ুন।"
            ),
            13f, C.muted
        ),
        lp(MATCH, WRAP, t = dp(4))
    )
    val locked = Store.isActive(this) || Store.isLocProtecting(this)
    // Daily reading goal progress (build 130) + weekly report.
    val goalRow = LinearLayout(this)
    goalRow.orientation = LinearLayout.HORIZONTAL
    goalRow.gravity = Gravity.CENTER_VERTICAL
    val goalLine = tv(
        L.t("Today's reading: ", "আজ পড়া হয়েছে: ") +
            L.num(PdfBooks.todayReadMinutes(this).toString()) + "/" +
            L.num(PdfBooks.dailyGoal(this).toString()) +
            L.t(" min", " মিনিট"),
        12f, C.muted
    )
    goalRow.addView(goalLine, lp(0, WRAP, weight = 1f))
    val goalChange = tv(L.t("Change goal", "লক্ষ্য বদলান"), 12f, C.mint, 1)
    goalChange.setPadding(dp(8), dp(8), dp(8), dp(8))
    goalChange.setOnClickListener {
        showPdfGoalPicker { pdfLibraryRefresh?.invoke() }
    }
    goalRow.addView(goalChange)
    c.addView(goalRow, lp(MATCH, WRAP, t = dp(8)))
    val reportBtn = outlineBtn(L.t("Weekly report", "সাপ্তাহিক রিপোর্ট"), C.mint)
    reportBtn.setOnClickListener { showPdfWeeklyReport() }
    c.addView(reportBtn, lp(MATCH, dp(44), t = dp(8)))
    val addBtn = primaryBtn(L.t("Add book", "বই যোগ করো"))
    addBtn.setOnClickListener {
        if (locked) {
            toast(
                L.t(
                    "You cannot add books during a lock — add them before starting a lock",
                    "লক চলাকালীন বই যোগ করা যাবে না — লক শুরুর আগে যোগ করুন"
                )
            )
        } else {
            pickPdf()
        }
    }
    if (locked) addBtn.alpha = 0.5f
    c.addView(addBtn, lp(MATCH, dp(48), t = dp(12)))
    if (locked) {
        c.addView(
            tv(
                L.t(
                    "Adding books is off during a lock.",
                    "লক চলাকালীন বই যোগ করা যাবে না — লক শুরুর আগে যোগ করুন।"
                ),
                12f, C.warn
            ),
            lp(MATCH, WRAP, t = dp(6))
        )
    }
    if (books.isEmpty()) {
        c.addView(
            tv(
                L.t(
                    "No books yet. Tap \"Add book\" and pick a PDF from any folder on your phone — Downloads or anywhere else. The book is copied into the app, so you can read it offline, even during a lock.",
                    "এখনো কোনো বই যোগ করা হয়নি। \"বই যোগ করো\" চাপলে ফোনের যেকোনো ফোল্ডার থেকে পিডিএফ বেছে নিতে পারবেন — ডাউনলোডস বা যেকোনো জায়গা থেকে। বইটি অ্যাপের ভেতরে কপি হয়ে যাবে, তাই ইন্টারনেট ছাড়াও পড়া যাবে, লক চলাকালীনও।"
                ),
                13f, C.muted
            ),
            lp(MATCH, WRAP, t = dp(12))
        )
        return c
    }
    // Category chips with a book count each.
    val counts = books.groupingBy { it.category }.eachCount()
    val cats = PdfBooks.orderedCategories(books)
    val chipRow = LinearLayout(this)
    chipRow.orientation = LinearLayout.HORIZONTAL
    val allChip = chip(
        L.t("All", "সব") + " (" + L.num(books.size.toString()) + ")",
        selectedCat == "সব"
    )
    allChip.setOnClickListener { onSelectCat("সব") }
    chipRow.addView(allChip, lp(WRAP, WRAP, r = dp(8)))
    for (cat in cats) {
        val ch = chip(
            cat + " (" + L.num((counts[cat] ?: 0).toString()) + ")",
            selectedCat == cat
        )
        ch.setOnClickListener { onSelectCat(cat) }
        chipRow.addView(ch, lp(WRAP, WRAP, r = dp(8)))
    }
    val hsv = HorizontalScrollView(this)
    hsv.isHorizontalScrollBarEnabled = false
    hsv.addView(chipRow)
    c.addView(hsv, lp(MATCH, WRAP, t = dp(12)))
    // Book rows (category filter + title search combined).
    val byCat = if (selectedCat == "সব") books else books.filter { it.category == selectedCat }
    val q = titleQuery.lowercase()
    val shown = if (q.isEmpty()) byCat else byCat.filter { it.title.lowercase().contains(q) }
    if (shown.isEmpty()) {
        c.addView(
            tv(
                L.t(
                    "No books match this search.",
                    "এই নামে কোনো বই পাওয়া যায়নি।"
                ),
                13f, C.muted
            ),
            lp(MATCH, WRAP, t = dp(12))
        )
        return c
    }
    for (book in shown) {
        val r = LinearLayout(this)
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(0, dp(10), 0, dp(10))
        val badge = tv("PDF", 12f, C.mint, 1)
        badge.gravity = Gravity.CENTER
        badge.background = rounded(C.card2, dp(8).toFloat())
        r.addView(badge, lp(dp(44), dp(32), r = dp(12)))
        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.addView(tv(book.title, 15f, C.text, 1))
        val prog = if (book.pageCount > 0) {
            " · " + L.t("Page ", "পৃষ্ঠা ") + L.num((book.lastPage + 1).toString()) +
                " / " + L.num(book.pageCount.toString())
        } else {
            ""
        }
        col.addView(
            tv(
                book.category + " · " + L.num(book.pageCount.toString()) +
                    L.t(" pages", " পৃষ্ঠা") + prog,
                12f, C.muted
            )
        )
        r.addView(col, lp(0, WRAP, weight = 1f))
        val del = tv("✕", 16f, C.danger, 1)
        del.setPadding(dp(8), dp(8), dp(8), dp(8))
        del.setOnClickListener {
            dlg().setTitle(book.title)
                .setMessage(L.t("Delete this book?", "এই বইটি মুছবেন?"))
                .setPositiveButton(L.t("Delete", "মুছুন")) { _, _ ->
                    PdfBooks.remove(this, book.id)
                    toast(L.t("Book deleted", "বইটি মোছা হয়েছে"))
                    pdfLibraryRefresh?.invoke()
                }
                .setNegativeButton(L.t("Cancel", "বাতিল"), null)
                .show()
        }
        val resumeBtn = outlineBtn(
            if (book.lastPage > 0) L.t("Continue reading", "এখান থেকে পড়ো")
            else L.t("Start reading", "পড়া শুরু করো"),
            C.primary
        )
        resumeBtn.textSize = 13f
        resumeBtn.setPadding(dp(10), dp(6), dp(10), dp(6))
        resumeBtn.setOnClickListener { openPdfReader(book) }
        r.addView(resumeBtn, lp(WRAP, WRAP, l = dp(4), r = dp(4)))
        r.addView(del)
        r.pressFeedback()
        r.setOnClickListener { openPdfReader(book) }
        c.addView(r, lp(MATCH, WRAP))
    }
    return c
}

/** Daily reading goal picker (build 130): presets + custom minutes. */
fun MainActivity.showPdfGoalPicker(onPicked: (() -> Unit)? = null) {
    val presets = listOf(10, 20, 30, 45, 60)
    val labels = presets.map { L.num(it.toString()) + " " + L.t("min", "মিনিট") } +
        L.t("Custom minutes…", "নিজের সময়…")
    val items: Array<CharSequence> = labels.map { it as CharSequence }.toTypedArray()
    dlg().setTitle(L.t("Daily reading goal", "দৈনিক পড়ার লক্ষ্য"))
        .setItems(items) { _, which ->
            if (which < presets.size) {
                PdfBooks.setDailyGoal(this, presets[which])
                toast(
                    L.t("Daily goal: ", "দৈনিক লক্ষ্য: ") +
                        L.num(presets[which].toString()) + L.t(" min", " মিনিট")
                )
                onPicked?.invoke()
            } else {
                val et = edit(L.t("Minutes (5–300)", "মিনিট (৫–৩০০)"), true)
                dlg().setTitle(L.t("Custom minutes", "নিজের সময়"))
                    .setView(et)
                    .setPositiveButton(L.t("Save", "সংরক্ষণ করুন")) { _, _ ->
                        val m = et.text.toString().trim().toIntOrNull() ?: 0
                        if (m in 5..300) {
                            PdfBooks.setDailyGoal(this, m)
                            onPicked?.invoke()
                        } else {
                            toast(
                                L.t(
                                    "Enter 5 to 300 minutes.",
                                    "৫ থেকে ৩০০ মিনিটের মধ্যে লেখো।"
                                )
                            )
                        }
                    }
                    .setNegativeButton(L.t("Cancel", "বাতিল"), null)
                    .show()
            }
        }
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        .show()
}

/** Weekly reading report (build 130): last 7 days as simple bars. */
fun MainActivity.showPdfWeeklyReport() {
    val days = PdfBooks.last7Days(this)
    val total = days.sumOf { it.minutes }
    val best = days.maxByOrNull { it.minutes }
    val holder = LinearLayout(this)
    holder.orientation = LinearLayout.VERTICAL
    val cc = card()
    cc.addView(section(L.t("This week's reading", "এই সপ্তাহের পড়া")))
    val maxMin = (days.maxOfOrNull { it.minutes } ?: 0).coerceAtLeast(1)
    for (d in days) {
        val r = LinearLayout(this)
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(0, dp(6), 0, dp(6))
        val name = tv(d.label, 13f, if (d.isToday) C.text else C.muted, if (d.isToday) 1 else 0)
        name.gravity = Gravity.START
        r.addView(name, lp(dp(86), WRAP))
        val bar = View(this)
        bar.background = rounded(C.mint, dp(4).toFloat())
        val barW = (d.minutes * 100 / maxMin).coerceAtLeast(if (d.minutes > 0) 4 else 0)
        r.addView(bar, lp(0, dp(14), l = dp(4), r = dp(8), weight = barW.toFloat()))
        r.addView(
            tv(
                L.num(d.minutes.toString()) + L.t(" min", " মিনিট"),
                12f, C.muted
            ),
            lp(WRAP, WRAP)
        )
        cc.addView(r, lp(MATCH, WRAP))
    }
    cc.addView(
        tv(
            L.t("Total this week: ", "এই সপ্তাহে মোট: ") +
                L.num(total.toString()) + L.t(" min", " মিনিট"),
            14f, C.text, 1
        ),
        lp(MATCH, WRAP, t = dp(12))
    )
    if (best != null && best.minutes > 0) {
        cc.addView(
            tv(
                L.t("Best day: ", "সবচেয়ে বেশি পড়া: ") + best.label + " — " +
                    L.num(best.minutes.toString()) + L.t(" min", " মিনিট"),
                13f, C.mint, 1
            ),
            lp(MATCH, WRAP, t = dp(4))
        )
    }
    if (total == 0) {
        cc.addView(
            tv(
                L.t(
                    "No reading recorded this week yet.",
                    "এই সপ্তাহে এখনো পড়ার হিসাব নেই।"
                ),
                13f, C.muted
            ),
            lp(MATCH, WRAP, t = dp(8))
        )
    }
    holder.addView(cc, lp(MATCH, WRAP))
    val rBody = LinearLayout(this)
    rBody.orientation = LinearLayout.VERTICAL
    val rSv = ScrollView(this)
    rSv.addView(holder)
    rBody.addView(rSv, lp(MATCH, dp(420)))
    dlg().setTitle(L.t("Weekly report", "সাপ্তাহিক রিপোর্ট"))
        .setView(rBody)
        .setNegativeButton(L.t("Close", "বন্ধ করুন"), null)
        .show()
}

/** After picking a PDF, ask which category it belongs to (or a new one). */
fun MainActivity.showPdfCategoryDialog(pending: PendingPdf) {
    val cats = PdfBooks.categories(this)
    // NB: setItems needs Array<CharSequence> — a plain toTypedArray() gives
    // Array<String>, which Kotlin will not pass (arrays are invariant).
    val items: Array<CharSequence> = (cats + L.t("New category…", "নতুন ক্যাটাগরি…"))
        .map { it as CharSequence }.toTypedArray()
    dlg().setTitle(L.t("Choose a category", "ক্যাটাগরি বাছুন"))
        .setItems(items) { _, which ->
            if (which == cats.size) {
                val et = edit(L.t("New category name", "নতুন ক্যাটাগরির নাম"), false)
                et.gravity = Gravity.START or Gravity.CENTER_VERTICAL
                val wrap = LinearLayout(this)
                wrap.setPadding(dp(20), dp(8), dp(20), dp(8))
                wrap.addView(et, lp(MATCH, WRAP))
                dlg().setTitle(L.t("New category", "নতুন ক্যাটাগরি"))
                    .setView(wrap)
                    .setPositiveButton(L.t("Add", "যোগ করুন")) { _, _ ->
                        val cat = et.text.toString().trim().ifEmpty { "অন্যান্য" }
                        finishAddBook(pending, cat)
                    }
                    .setNegativeButton(L.t("Cancel", "বাতিল"), null)
                    .show()
            } else {
                finishAddBook(pending, cats[which])
            }
        }
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        .show()
}

private fun MainActivity.finishAddBook(pending: PendingPdf, category: String) {
    PdfBooks.add(this, pending.title, pending.fileName, category, pending.pageCount)
    toast(L.t("Book added", "বই যোগ হয়েছে"))
    pdfLibraryRefresh?.invoke()
}

/**
 * Built-in PDF reader (PdfRenderer, no other app needed). Renders the page
 * as a sharp image (~2x screen width), with previous/next, zoom buttons and
 * a resume bookmark. Works offline and during a lock.
 */
fun MainActivity.openPdfReader(book: PdfBook) {
    val file = PdfBooks.fileFor(this, book)
    if (!file.exists()) {
        dlg().setTitle(book.title)
            .setMessage(
                L.t(
                    "This book's file was not found on the phone.",
                    "এই বইয়ের ফাইলটি ফোনে পাওয়া যায়নি।"
                )
            )
            .setPositiveButton(L.t("Delete book", "বইটি মুছুন")) { _, _ ->
                PdfBooks.remove(this, book.id)
                toast(L.t("Book deleted", "বইটি মোছা হয়েছে"))
                pdfLibraryRefresh?.invoke()
            }
            .setNegativeButton(L.t("Close", "বন্ধ করুন"), null)
            .show()
        return
    }
    var pfd: ParcelFileDescriptor? = null
    var renderer: PdfRenderer? = null
    var total = book.pageCount
    try {
        pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
        renderer = PdfRenderer(pfd)
        total = renderer.pageCount
        if (total <= 0) throw IllegalStateException("empty pdf")
    } catch (e: Exception) {
        Log.e(TAG, "pdf open failed", e)
        try {
            renderer?.close()
        } catch (_: Exception) {
        }
        try {
            pfd?.close()
        } catch (_: Exception) {
        }
        dlg().setTitle(book.title)
            .setMessage(L.t("This PDF could not be opened.", "এই পিডিএফটি খোলা যায়নি।"))
            .setPositiveButton(L.t("Delete book", "বইটি মুছুন")) { _, _ ->
                PdfBooks.remove(this, book.id)
                toast(L.t("Book deleted", "বইটি মোছা হয়েছে"))
                pdfLibraryRefresh?.invoke()
            }
            .setNegativeButton(L.t("Close", "বন্ধ করুন"), null)
            .show()
        return
    }
    val totalPages = total
    var page = book.lastPage.coerceIn(0, totalPages - 1)
    var zoomIdx = 0
    val zooms = floatArrayOf(1f, 1.25f, 1.5f, 1.75f, 2f, 2.5f, 3f)
    var curBitmap: Bitmap? = null
    var closed = false
    val renderLock = Any()
    var theme = PdfBooks.theme(this)

    /** Plays the soft page-flip sound when the page actually changes. */
    fun playFlip() {
        PageFlipSound.play(this)
    }

    val pageView = ImageView(this)
    pageView.adjustViewBounds = true
    pageView.scaleType = ImageView.ScaleType.FIT_CENTER
    val status = tv("", 13f, C.muted)
    status.gravity = Gravity.CENTER
    val goalLabel = tv("", 12f, C.muted)
    goalLabel.gravity = Gravity.CENTER
    val sv = ScrollView(this)
    sv.addView(pageView)

    val body = LinearLayout(this)
    body.orientation = LinearLayout.VERTICAL
    body.setPadding(dp(16), dp(8), dp(16), dp(8))
    // Top bar (build 131): back + title — the reader is full-screen now,
    // so it carries its own chrome instead of a dialog title.
    val topBar = LinearLayout(this)
    topBar.orientation = LinearLayout.HORIZONTAL
    topBar.gravity = Gravity.CENTER_VERTICAL
    val backBtn = tv("‹", 28f, C.text, 1)
    backBtn.setPadding(dp(4), dp(2), dp(12), dp(2))
    val titleTv = tv(book.title, 16f, C.text, 1)
    titleTv.setSingleLine(true)
    topBar.addView(backBtn, lp(WRAP, WRAP))
    topBar.addView(titleTv, lp(0, WRAP, weight = 1f))
    body.addView(topBar, lp(MATCH, WRAP, b = dp(4)))
    body.addView(status, lp(MATCH, WRAP, b = dp(4)))
    body.addView(goalLabel, lp(MATCH, WRAP, b = dp(8)))
    body.addView(sv, lp(MATCH, 0, weight = 1f))
    val prevBtn = outlineBtn("‹ " + L.t("Previous", "আগের"), C.mint)
    val nextBtn = primaryBtn(L.t("Next", "পরের") + " ›")
    val navRow = LinearLayout(this)
    navRow.orientation = LinearLayout.HORIZONTAL
    navRow.addView(prevBtn, lp(0, dp(48), r = dp(8), weight = 1f))
    navRow.addView(nextBtn, lp(0, dp(48), weight = 1f))
    body.addView(navRow, lp(MATCH, WRAP, t = dp(10)))
    val zoomOut = outlineBtn("−", C.mint)
    val zoomLabel = tv("", 14f, C.text, 1)
    zoomLabel.gravity = Gravity.CENTER
    val zoomIn = outlineBtn("+", C.mint)
    val zoomRow = LinearLayout(this)
    zoomRow.orientation = LinearLayout.HORIZONTAL
    zoomRow.gravity = Gravity.CENTER_VERTICAL
    zoomRow.addView(zoomOut, lp(0, dp(44), r = dp(8), weight = 1f))
    zoomRow.addView(zoomLabel, lp(0, WRAP, weight = 1f))
    zoomRow.addView(zoomIn, lp(0, dp(44), l = dp(8), weight = 1f))
    body.addView(zoomRow, lp(MATCH, WRAP, t = dp(8)))
    // Font size slider (build 130): pages are rendered bitmaps, so the
    // render zoom IS the text size — the slider drives the same zoom the
    // +/- buttons use, and re-renders when released.
    val fontLabel = tv(L.t("Font size", "অক্ষরের আকার"), 13f, C.text)
    val fontSlider = SeekBar(this)
    fontSlider.max = zooms.size - 1
    fontSlider.progress = zoomIdx
    val fontRow = LinearLayout(this)
    fontRow.orientation = LinearLayout.HORIZONTAL
    fontRow.gravity = Gravity.CENTER_VERTICAL
    fontRow.addView(fontLabel, lp(WRAP, WRAP, r = dp(8)))
    fontRow.addView(fontSlider, lp(0, WRAP, weight = 1f))
    body.addView(fontRow, lp(MATCH, WRAP, t = dp(8)))
    // Bookmarks / notes / theme (build 127 night mode became a 3-way theme in 128).
    val bmAddBtn = outlineBtn(L.t("Bookmark", "বুকমার্ক"), C.warn)
    val noteAddBtn = outlineBtn(L.t("Note", "নোট"), C.mint)
    val themeBtn = outlineBtn("", C.mint)
    val actRow = LinearLayout(this)
    actRow.orientation = LinearLayout.HORIZONTAL
    actRow.addView(bmAddBtn, lp(0, dp(44), r = dp(8), weight = 1f))
    actRow.addView(noteAddBtn, lp(0, dp(44), r = dp(8), weight = 1f))
    actRow.addView(themeBtn, lp(0, dp(44), weight = 1f))
    body.addView(actRow, lp(MATCH, WRAP, t = dp(8)))
    val bmListBtn = outlineBtn("", C.warn)
    val noteListBtn = outlineBtn("", C.mint)
    val listRow = LinearLayout(this)
    listRow.orientation = LinearLayout.HORIZONTAL
    listRow.addView(bmListBtn, lp(0, dp(44), r = dp(8), weight = 1f))
    listRow.addView(noteListBtn, lp(0, dp(44), weight = 1f))
    body.addView(listRow, lp(MATCH, WRAP, t = dp(8)))
    // Auto-scroll, search, focus timer (build 128).
    val autoBtn = outlineBtn("", C.mint)
    val speedBtn = outlineBtn("", C.mint)
    val searchBtn = outlineBtn(L.t("Search", "খুঁজুন"), C.mint)
    val focusBtn = outlineBtn(L.t("Focus", "ফোকাস"), C.warn)
    val toolRow = LinearLayout(this)
    toolRow.orientation = LinearLayout.HORIZONTAL
    toolRow.addView(autoBtn, lp(0, dp(44), r = dp(8), weight = 1f))
    toolRow.addView(speedBtn, lp(0, dp(44), r = dp(8), weight = 1f))
    toolRow.addView(searchBtn, lp(0, dp(44), r = dp(8), weight = 1f))
    toolRow.addView(focusBtn, lp(0, dp(44), weight = 1f))
    body.addView(toolRow, lp(MATCH, WRAP, t = dp(8)))
    // Reader settings (build 130): page-turn sound toggle + daily goal.
    val soundBtn = outlineBtn("", C.mint)
    val goalBtn = outlineBtn("", C.warn)
    val setRow = LinearLayout(this)
    setRow.orientation = LinearLayout.HORIZONTAL
    setRow.addView(soundBtn, lp(0, dp(44), r = dp(8), weight = 1f))
    setRow.addView(goalBtn, lp(0, dp(44), weight = 1f))
    body.addView(setRow, lp(MATCH, WRAP, t = dp(8)))
    // Focus countdown (hidden unless a focus timer is running).
    val focusLabel = tv("", 14f, C.warn, 1)
    focusLabel.gravity = Gravity.CENTER
    val focusCancel = tv("✕", 16f, C.danger, 1)
    focusCancel.setPadding(dp(8), dp(8), dp(8), dp(8))
    val focusRow = LinearLayout(this)
    focusRow.orientation = LinearLayout.HORIZONTAL
    focusRow.gravity = Gravity.CENTER_VERTICAL
    focusRow.addView(focusLabel, lp(0, WRAP, weight = 1f))
    focusRow.addView(focusCancel)
    focusRow.visibility = View.GONE
    body.addView(focusRow, lp(MATCH, WRAP, t = dp(8)))

    /** Theme label: সাধারণ (normal) / সেপিয়া / রাত (dark). */
    fun themeLabel(): String = when (theme) {
        "sepia" -> L.t("Theme: sepia", "থিম: সেপিয়া")
        "night" -> L.t("Theme: night", "থিম: রাত")
        else -> L.t("Theme: normal", "থিম: সাধারণ")
    }

    /** Refreshes the bookmark/note counts and the theme label. */
    fun refreshActionLabels() {
        val bmCount = PdfBooks.bookmarks(this, book.id).size
        val noteCount = PdfBooks.notes(this, book.id).size
        bmListBtn.text = L.t("Bookmarks", "বুকমার্কগুলো") +
            " (" + L.num(bmCount.toString()) + ")"
        noteListBtn.text = L.t("Notes", "নোটগুলো") +
            " (" + L.num(noteCount.toString()) + ")"
        themeBtn.text = themeLabel()
    }

    /** Reader settings labels: sound toggle + current daily goal. */
    fun refreshSettingsLabels() {
        soundBtn.text = if (PdfBooks.pageSoundOn(this)) L.t("Page sound: on", "পাতার শব্দ: চালু")
        else L.t("Page sound: off", "পাতার শব্দ: বন্ধ")
        goalBtn.text = L.t("Daily goal: ", "দৈনিক লক্ষ্য: ") +
            L.num(PdfBooks.dailyGoal(this).toString()) + L.t(" min", " মিনিট")
    }

    /** Today's reading progress line under the page status. */
    fun refreshGoalLabel() {
        val mins = PdfBooks.todayReadMinutes(this)
        val goal = PdfBooks.dailyGoal(this)
        goalLabel.text = L.t("Today: ", "আজ ") + L.num("$mins/$goal") +
            L.t(" min", " মিনিট") +
            if (mins >= goal) " ✓ " + L.t("Goal reached!", "লক্ষ্য পূরণ হয়েছে!") else ""
    }

    /** Reader chrome for the current theme (the page itself is tinted at render). */
    fun applyThemeChrome() {
        when (theme) {
            "night" -> {
                body.setBackgroundColor(Color.BLACK)
                pageView.setBackgroundColor(Color.BLACK)
                status.setTextColor(C.textSoft)
            }
            "sepia" -> {
                body.setBackgroundColor(Color.parseColor("#2E2413"))
                pageView.setBackgroundColor(Color.parseColor("#F5E9C8"))
                status.setTextColor(C.textSoft)
            }
            else -> {
                // Full-screen reader (build 131): the body must be opaque —
                // a transparent body would show the library tab behind it.
                body.setBackgroundColor(C.bg)
                pageView.setBackgroundColor(Color.TRANSPARENT)
                status.setTextColor(C.muted)
            }
        }
    }

    fun updateStatus() {
        status.text = L.t("Page ", "পৃষ্ঠা ") + L.num((page + 1).toString()) +
            " / " + L.num(totalPages.toString())
        zoomLabel.text = L.t("Zoom ", "জুম ") + L.num((zooms[zoomIdx] * 100).toInt().toString()) + "%"
        fontSlider.progress = zoomIdx
    }

    fun render(r: PdfRenderer) {
        val pg = page
        val zm = zooms[zoomIdx]
        val themeNow = theme
        status.text = L.t("Loading…", "লোড হচ্ছে…")
        Thread {
            var bmp: Bitmap? = null
            synchronized(renderLock) {
                if (closed) return@Thread
                try {
                    val p = r.openPage(pg)
                    val w = (resources.displayMetrics.widthPixels * 0.92f * 2f * zm)
                        .toInt().coerceIn(400, 2800)
                    val h = (w * p.height.toFloat() / p.width.toFloat())
                        .toInt().coerceAtLeast(100)
                    val created = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    p.render(created, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    p.close()
                    bmp = when (themeNow) {
                        "night" -> tintBitmap(created, INVERT_MATRIX).also { created.recycle() }
                        "sepia" -> tintBitmap(created, SEPIA_MATRIX).also { created.recycle() }
                        else -> created
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "pdf render failed", e)
                }
            }
            val b = bmp
            runOnUiThread {
                if (closed) {
                    b?.recycle()
                    return@runOnUiThread
                }
                curBitmap?.recycle()
                curBitmap = b
                if (b != null) {
                    pageView.setImageBitmap(b)
                    updateStatus()
                    sv.scrollTo(0, 0)
                } else {
                    status.text = L.t("Could not open this page", "এই পৃষ্ঠাটি খোলা যায়নি")
                }
            }
        }.start()
    }

    // ---- Auto-scroll (build 128): the page advances on a timer until
    // paused, the page is tapped, the last page is reached, or the
    // reader closes. Speed: ধীরে = 30 s/page, মাঝারি = 15 s/page.
    var autoOn = false
    var speedSlow = true
    val autoHandler = Handler(Looper.getMainLooper())
    var autoRunnable: Runnable? = null
    fun refreshAutoLabels() {
        autoBtn.text = if (autoOn) L.t("Auto-scroll: on", "অটো স্ক্রল: চালু")
        else L.t("Auto-scroll: off", "অটো স্ক্রল: বন্ধ")
        speedBtn.text = if (speedSlow) L.t("Speed: slow", "গতি: ধীরে")
        else L.t("Speed: medium", "গতি: মাঝারি")
    }
    fun stopAutoScroll() {
        autoOn = false
        autoRunnable?.let { autoHandler.removeCallbacks(it) }
        refreshAutoLabels()
    }
    autoRunnable = object : Runnable {
        override fun run() {
            if (!autoOn) return
            if (page + 1 >= totalPages) {
                stopAutoScroll()
                return
            }
            page++
            PdfBooks.setLastPage(this@openPdfReader, book.id, page)
            renderer?.let { render(it) }
            playFlip()
            refreshAutoLabels()
            autoHandler.postDelayed(this, if (speedSlow) 30_000L else 15_000L)
        }
    }
    fun startAutoScroll() {
        if (page + 1 >= totalPages) return
        autoOn = true
        autoRunnable?.let { autoHandler.postDelayed(it, if (speedSlow) 30_000L else 15_000L) }
        refreshAutoLabels()
    }
    refreshAutoLabels()

    // ---- Daily reading goal tracking (build 130): while the reader is
    // open, time accrues to today's total every 30 s; the goal line
    // updates live and the cheer shows once per day when the goal is met.
    var lastSavedMs = SystemClock.elapsedRealtime()
    val goalHandler = Handler(Looper.getMainLooper())
    var goalRunnable: Runnable? = null
    goalRunnable = Runnable {
        val now = SystemClock.elapsedRealtime()
        val secs = (now - lastSavedMs) / 1000
        if (secs > 0) {
            PdfBooks.addReadSeconds(this, secs)
            lastSavedMs = now
        }
        refreshGoalLabel()
        if (PdfBooks.goalMetToday(this) && !PdfBooks.goalCheerShownToday(this)) {
            PdfBooks.markGoalCheerShown(this)
            toast(
                L.t(
                    "Today's reading goal is reached! Great!",
                    "আজকের পড়ার লক্ষ্য পূরণ হয়েছে! দারুণ!"
                )
            )
        }
        goalHandler.postDelayed(goalRunnable!!, 30_000L)
    }
    goalHandler.postDelayed(goalRunnable, 30_000L)

    // ---- Focus timer (build 128): counts down only while the reader is
    // open; at the end, a gentle break dialog; the page is already saved.
    var focusTimer: CountDownTimer? = null
    fun updateFocusLabel(msLeft: Long) {
        val totalSec = msLeft / 1000
        val mm = totalSec / 60
        val ss = totalSec % 60
        focusLabel.text = L.num(mm.toString()) + ":" +
            L.num(if (ss < 10) "0$ss" else ss.toString()) +
            " " + L.t("left", "বাকি")
    }
    fun stopFocusTimer() {
        focusTimer?.cancel()
        focusTimer = null
        focusRow.visibility = View.GONE
    }
    fun startFocusTimer(minutes: Int) {
        stopFocusTimer()
        focusRow.visibility = View.VISIBLE
        updateFocusLabel(minutes * 60_000L)
        focusTimer = object : CountDownTimer(minutes * 60_000L, 1_000L) {
            override fun onTick(millisUntilFinished: Long) {
                updateFocusLabel(millisUntilFinished)
            }
            override fun onFinish() {
                stopFocusTimer()
                dlg().setTitle(L.t("Time's up!", "সময় শেষ!"))
                    .setMessage(
                        L.t(
                            "Take a short break — your page is saved.",
                            "একটু বিরতি নাও — তোমার পৃষ্ঠা সংরক্ষণ করা আছে।"
                        )
                    )
                    .setPositiveButton(L.t("Keep reading", "আবার পড়ো"), null)
                    .show()
            }
        }.start()
    }
    fun showFocusPicker() {
        val labels = arrayOf(
            "15 " + L.t("min", "মিনিট"),
            "25 " + L.t("min", "মিনিট"),
            "45 " + L.t("min", "মিনিট"),
            L.t("Custom minutes…", "নিজের সময়…")
        )
        dlg().setTitle(L.t("Focus timer", "ফোকাস টাইমার"))
            .setItems(labels) { _, which ->
                when (which) {
                    0 -> startFocusTimer(15)
                    1 -> startFocusTimer(25)
                    2 -> startFocusTimer(45)
                    else -> {
                        val et = edit(L.t("Minutes (1–600)", "মিনিট (১–৬০০)"), true)
                        dlg().setTitle(L.t("Custom minutes", "নিজের সময়"))
                            .setView(et)
                            .setPositiveButton(L.t("Start", "শুরু করো")) { _, _ ->
                                val m = et.text.toString().trim().toIntOrNull() ?: 0
                                if (m in 1..600) startFocusTimer(m) else toast(
                                    L.t(
                                        "Enter 1 to 600 minutes.",
                                        "১ থেকে ৬০০ মিনিটের মধ্যে লেখো।"
                                    )
                                )
                            }
                            .setNegativeButton(L.t("Cancel", "বাতিল"), null)
                            .show()
                    }
                }
            }
            .show()
    }

    // ---- In-book search (build 128) + search history (build 130):
    // extracts the book's text once (background thread, cached next to
    // the PDF) and searches it. The last 10 search terms are shown under
    // the search box; tapping one searches it again.
    fun runPdfSearch(query: String) {
        val q = query.trim()
        if (q.isEmpty()) return
        PdfBooks.addSearchHistory(this, q)
        val prog = dlg()
            .setTitle(L.t("Searching…", "খুঁজছি…"))
            .setMessage(
                L.t("Reading page", "পড়ছি পৃষ্ঠা") + " " +
                    L.num("1") + " / " + L.num(book.pageCount.toString())
            )
            .setCancelable(false)
            .show()
        Thread {
            val outcome = PdfBooks.searchBook(this, book, q) { done, total ->
                runOnUiThread {
                    prog.setMessage(
                        L.t("Reading page", "পড়ছি পৃষ্ঠা") + " " +
                            L.num(done.toString()) + " / " +
                            L.num(total.toString())
                    )
                }
            }
            runOnUiThread {
                prog.dismiss()
                if (outcome == null) {
                    toast(
                        L.t(
                            "Could not search this book.",
                            "এই বইয়ে খোঁজা যায়নি।"
                        )
                    )
                    return@runOnUiThread
                }
                if (!outcome.hasText) {
                    toast(
                        L.t(
                            "No searchable text in this book.",
                            "এই বইয়ে খোঁজার মতো লেখা পাওয়া যায়নি"
                        )
                    )
                    return@runOnUiThread
                }
                if (outcome.hits.isEmpty()) {
                    toast(
                        L.t(
                            "No matches found.",
                            "এই শব্দটি এই বইয়ে পাওয়া যায়নি।"
                        )
                    )
                    return@runOnUiThread
                }
                val labels = outcome.hits.map { hit ->
                    L.t("Page", "পৃষ্ঠা") + " " +
                        L.num((hit.page + 1).toString()) + " — " + hit.snippet
                }.toTypedArray()
                dlg().setTitle(
                    L.t("Results", "ফলাফল") + " (" +
                        L.num(outcome.hits.size.toString()) + ")"
                )
                    .setItems(labels) { _, which ->
                        page = outcome.hits[which].page
                        PdfBooks.setLastPage(this, book.id, page)
                        renderer?.let { render(it) }
                        playFlip()
                    }
                    .show()
            }
        }.start()
    }

    fun showPdfSearchDialog() {
        val et = edit(L.t("Search this book…", "এই বইয়ে খুঁজুন…"), false)
        val wrap = LinearLayout(this)
        wrap.orientation = LinearLayout.VERTICAL
        wrap.setPadding(dp(20), dp(8), dp(20), dp(8))
        wrap.addView(et, lp(MATCH, WRAP))
        var sd: AlertDialog? = null
        val hist = PdfBooks.searchHistory(this)
        if (hist.isNotEmpty()) {
            val histCard = card()
            histCard.addView(section(L.t("Recent searches", "সাম্প্রতিক খোঁজ")))
            for (term in hist) {
                val r = LinearLayout(this)
                r.gravity = Gravity.CENTER_VERTICAL
                r.setPadding(0, dp(8), 0, dp(8))
                r.addView(tv(term, 14f, C.text), lp(0, WRAP, weight = 1f))
                r.addView(tv("›", 18f, C.mint, 1), lp(WRAP, WRAP, l = dp(4)))
                r.pressFeedback()
                r.setOnClickListener {
                    sd?.dismiss()
                    runPdfSearch(term)
                }
                histCard.addView(r, lp(MATCH, WRAP))
            }
            val clearHist = tv(L.t("Clear history", "ইতিহাস মুছুন"), 12f, C.danger, 1)
            clearHist.setPadding(dp(8), dp(8), dp(8), dp(8))
            clearHist.setOnClickListener {
                PdfBooks.clearSearchHistory(this)
                sd?.dismiss()
                toast(L.t("Search history cleared", "খোঁজের ইতিহাস মোছা হয়েছে"))
            }
            histCard.addView(clearHist, lp(MATCH, WRAP, t = dp(4)))
            wrap.addView(histCard, lp(MATCH, WRAP, t = dp(12)))
        }
        sd = dlg().setTitle(L.t("Search in book", "বইয়ে খুঁজুন"))
            .setView(wrap)
            .setPositiveButton(L.t("Search", "খুঁজুন")) { _, _ ->
                val query = et.text.toString().trim()
                if (query.isEmpty()) return@setPositiveButton
                runPdfSearch(query)
            }
            .setNegativeButton(L.t("Cancel", "বাতিল"), null)
            .create()
        sd?.show()
    }

    prevBtn.setOnClickListener {
        if (page > 0) {
            page--
            PdfBooks.setLastPage(this, book.id, page)
            renderer?.let { render(it) }
            playFlip()
        } else {
            toast(L.t("This is the first page", "এটাই প্রথম পৃষ্ঠা"))
        }
    }
    nextBtn.setOnClickListener {
        if (page < totalPages - 1) {
            page++
            PdfBooks.setLastPage(this, book.id, page)
            renderer?.let { render(it) }
            playFlip()
        } else {
            toast(L.t("This is the last page", "এটাই শেষ পৃষ্ঠা"))
        }
    }
    zoomOut.setOnClickListener {
        if (zoomIdx > 0) {
            zoomIdx--
            renderer?.let { render(it) }
        }
    }
    zoomIn.setOnClickListener {
        if (zoomIdx < zooms.size - 1) {
            zoomIdx++
            renderer?.let { render(it) }
        }
    }

    /** Bookmarks list: tap a bookmark to jump to its page, ✕ to delete it. */
    fun showPdfMarksDialog() {
        val holder = LinearLayout(this)
        holder.orientation = LinearLayout.VERTICAL
        var md: AlertDialog? = null
        fun rebuild() {
            holder.removeAllViews()
            val marks = PdfBooks.bookmarks(this, book.id)
            val cc = card()
            cc.addView(section(L.t("Bookmarks", "বুকমার্কগুলো")))
            if (marks.isEmpty()) {
                cc.addView(
                    tv(
                        L.t(
                            "No bookmarks yet. Tap \"Bookmark\" on any page to save it here.",
                            "এখনো কোনো বুকমার্ক নেই। যেকোনো পৃষ্ঠায় \"বুকমার্ক\" চাপলে এখানে জমা হবে।"
                        ),
                        13f, C.muted
                    ),
                    lp(MATCH, WRAP, t = dp(8))
                )
            }
            for (m in marks) {
                val r = LinearLayout(this)
                r.gravity = Gravity.CENTER_VERTICAL
                r.setPadding(0, dp(10), 0, dp(10))
                val col = LinearLayout(this)
                col.orientation = LinearLayout.VERTICAL
                col.addView(
                    tv(
                        L.t("Page ", "পৃষ্ঠা ") + L.num((m.page + 1).toString()),
                        15f, C.text, 1
                    )
                )
                r.addView(col, lp(0, WRAP, weight = 1f))
                val del = tv("✕", 16f, C.danger, 1)
                del.setPadding(dp(8), dp(8), dp(8), dp(8))
                del.setOnClickListener {
                    PdfBooks.removeBookmark(this, book.id, m.addedAt)
                    refreshActionLabels()
                    rebuild()
                }
                r.addView(del)
                r.addView(tv("›", 18f, C.mint, 1), lp(WRAP, WRAP, l = dp(4)))
                r.pressFeedback()
                r.setOnClickListener {
                    page = m.page
                    PdfBooks.setLastPage(this, book.id, page)
                    renderer?.let { render(it) }
                    playFlip()
                    md?.dismiss()
                }
                cc.addView(r, lp(MATCH, WRAP))
            }
            holder.addView(cc, lp(MATCH, WRAP))
        }
        rebuild()
        val mBody = LinearLayout(this)
        mBody.orientation = LinearLayout.VERTICAL
        val mSv = ScrollView(this)
        mSv.addView(holder)
        mBody.addView(mSv, lp(MATCH, dp(420)))
        md = dlg().setTitle(L.t("Bookmarks", "বুকমার্কগুলো")).setView(mBody)
            .setNegativeButton(L.t("Close", "বন্ধ করুন"), null).create()
        md?.show()
    }

    /** Notes list: tap a note to jump to its page, ✕ to delete it. */
    fun showPdfNotesDialog() {
        val holder = LinearLayout(this)
        holder.orientation = LinearLayout.VERTICAL
        var nd: AlertDialog? = null
        fun rebuild() {
            holder.removeAllViews()
            val list = PdfBooks.notes(this, book.id)
            val cc = card()
            cc.addView(section(L.t("Notes", "নোটগুলো")))
            if (list.isEmpty()) {
                cc.addView(
                    tv(
                        L.t(
                            "No notes yet. Tap \"Note\" on any page to write one.",
                            "এখনো কোনো নোট নেই। যেকোনো পৃষ্ঠায় \"নোট\" চাপলে লিখতে পারবেন।"
                        ),
                        13f, C.muted
                    ),
                    lp(MATCH, WRAP, t = dp(8))
                )
            }
            for (n in list) {
                val r = LinearLayout(this)
                r.gravity = Gravity.CENTER_VERTICAL
                r.setPadding(0, dp(10), 0, dp(10))
                val col = LinearLayout(this)
                col.orientation = LinearLayout.VERTICAL
                col.addView(
                    tv(
                        L.t("Page ", "পৃষ্ঠা ") + L.num((n.page + 1).toString()),
                        15f, C.text, 1
                    )
                )
                col.addView(tv(n.text, 13f, C.muted))
                r.addView(col, lp(0, WRAP, weight = 1f))
                val del = tv("✕", 16f, C.danger, 1)
                del.setPadding(dp(8), dp(8), dp(8), dp(8))
                del.setOnClickListener {
                    PdfBooks.removeNote(this, book.id, n.addedAt)
                    refreshActionLabels()
                    rebuild()
                }
                r.addView(del)
                r.addView(tv("›", 18f, C.mint, 1), lp(WRAP, WRAP, l = dp(4)))
                r.pressFeedback()
                r.setOnClickListener {
                    page = n.page
                    PdfBooks.setLastPage(this, book.id, page)
                    renderer?.let { render(it) }
                    playFlip()
                    nd?.dismiss()
                }
                cc.addView(r, lp(MATCH, WRAP))
            }
            holder.addView(cc, lp(MATCH, WRAP))
        }
        rebuild()
        val nBody = LinearLayout(this)
        nBody.orientation = LinearLayout.VERTICAL
        val nSv = ScrollView(this)
        nSv.addView(holder)
        nBody.addView(nSv, lp(MATCH, dp(420)))
        nd = dlg().setTitle(L.t("Notes", "নোটগুলো")).setView(nBody)
            .setNegativeButton(L.t("Close", "বন্ধ করুন"), null).create()
        nd?.show()
    }

    /** Writes a short note tied to the current page. */
    fun showAddNoteDialog() {
        val et = edit(L.t("Write a note for this page…", "এই পৃষ্ঠার জন্য নোট লিখুন…"), false)
        et.gravity = Gravity.START or Gravity.TOP
        et.setMinLines(3)
        val wrap = LinearLayout(this)
        wrap.setPadding(dp(20), dp(8), dp(20), dp(8))
        wrap.addView(et, lp(MATCH, WRAP))
        dlg().setTitle(
            L.t("Note — page ", "নোট — পৃষ্ঠা ") + L.num((page + 1).toString())
        )
            .setView(wrap)
            .setPositiveButton(L.t("Save", "সংরক্ষণ করুন")) { _, _ ->
                val text = et.text.toString().trim()
                if (text.isEmpty()) {
                    toast(L.t("Write something first", "আগে কিছু লিখুন"))
                } else {
                    PdfBooks.addNote(this, book.id, page, text)
                    toast(L.t("Note saved", "নোট সংরক্ষণ হয়েছে"))
                    refreshActionLabels()
                }
            }
            .setNegativeButton(L.t("Cancel", "বাতিল"), null)
            .show()
    }

    bmAddBtn.setOnClickListener {
        if (PdfBooks.addBookmark(this, book.id, page)) {
            toast(L.t("Bookmark added", "বুকমার্ক যোগ হয়েছে"))
            refreshActionLabels()
        } else {
            toast(L.t("This page is already bookmarked", "এই পৃষ্ঠায় বুকমার্ক আছেই"))
        }
    }
    bmListBtn.setOnClickListener { showPdfMarksDialog() }
    noteAddBtn.setOnClickListener { showAddNoteDialog() }
    noteListBtn.setOnClickListener { showPdfNotesDialog() }
    // Page colour picker (build 130): white / soft sepia / dark — the
    // existing 3-way theme, now chosen from a list instead of cycling.
    // The choice is saved (pdf_theme) and tints the page itself.
    fun showPdfThemePicker() {
        val labels: Array<CharSequence> = arrayOf<CharSequence>(
            L.t("White", "সাদা"),
            L.t("Soft sepia", "নরম সেপিয়া"),
            L.t("Dark (night)", "অন্ধকার (রাত)")
        )
        val values = arrayOf("normal", "sepia", "night")
        dlg().setTitle(L.t("Page colour", "পৃষ্ঠার রং"))
            .setItems(labels) { _, which ->
                theme = values[which]
                PdfBooks.setTheme(this, theme)
                applyThemeChrome()
                refreshActionLabels()
                renderer?.let { render(it) }
            }
            .show()
    }
    themeBtn.setOnClickListener { showPdfThemePicker() }
    autoBtn.setOnClickListener {
        if (autoOn) stopAutoScroll() else startAutoScroll()
    }
    speedBtn.setOnClickListener {
        speedSlow = !speedSlow
        refreshAutoLabels()
    }
    searchBtn.setOnClickListener { showPdfSearchDialog() }
    focusBtn.setOnClickListener { showFocusPicker() }
    focusCancel.setOnClickListener { stopFocusTimer() }
    soundBtn.setOnClickListener {
        val on = !PdfBooks.pageSoundOn(this)
        PdfBooks.setPageSoundOn(this, on)
        refreshSettingsLabels()
        if (on) PageFlipSound.play(this)
    }
    goalBtn.setOnClickListener {
        showPdfGoalPicker {
            refreshSettingsLabels()
            refreshGoalLabel()
        }
    }
    fontSlider.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
        override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
            if (fromUser) {
                zoomIdx = p
                zoomLabel.text = L.t("Zoom ", "জুম ") +
                    L.num((zooms[zoomIdx] * 100).toInt().toString()) + "%"
            }
        }

        override fun onStartTrackingTouch(sb: SeekBar?) {}
        override fun onStopTrackingTouch(sb: SeekBar?) {
            renderer?.let { render(it) }
        }
    })
    pageView.setOnClickListener { if (autoOn) stopAutoScroll() }

    /** Closes the reader: stops timers, banks the reading minutes, saves
     * the page, frees the renderer, and drops the full-screen overlay. */
    fun closeReader() {
        if (closed) return
        stopAutoScroll()
        stopFocusTimer()
        goalRunnable?.let { goalHandler.removeCallbacks(it) }
        val remSecs = (SystemClock.elapsedRealtime() - lastSavedMs) / 1000
        if (remSecs > 0) PdfBooks.addReadSeconds(this, remSecs)
        synchronized(renderLock) {
            closed = true
            try {
                renderer?.close()
            } catch (_: Exception) {
            }
            try {
                pfd?.close()
            } catch (_: Exception) {
            }
        }
        curBitmap?.recycle()
        curBitmap = null
        PdfBooks.setLastPage(this, book.id, page)
        hideOverlay(body)
        pdfLibraryRefresh?.invoke()
    }
    backBtn.setOnClickListener { closeReader() }

    applyThemeChrome()
    refreshActionLabels()
    refreshSettingsLabels()
    refreshGoalLabel()
    updateStatus()
    // Full-screen overlay (build 131) instead of a dialog: back closes it.
    showOverlay(body)
    overlayBack = { closeReader() }
    renderer?.let { render(it) }
}
