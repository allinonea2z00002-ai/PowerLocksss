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
import android.net.Uri
import android.os.CountDownTimer
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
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
// per-book cache). The user adds their own PDF books from the phone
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

    /** Remembers the resume page for a book. */
    fun setLastPage(ctx: Context, id: String, page: Int) {
        val list = all(ctx).map {
            if (it.id == id) it.copy(lastPage = page.coerceAtLeast(0)) else it
        }
        save(ctx, list)
    }

    // ---- Bookmarks & notes (build 127): per book, in SharedPreferences
    // JSON as {bookId: [{page, addedAt}]} and {bookId: [{page, text, addedAt}]}.
    // Separate from the last-page resume point above.
    private const val BM_KEY = "pdf_marks_v1"
    private const val NOTE_KEY = "pdf_notes_v1"
    private const val NIGHT_KEY = "pdf_night_mode"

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

/** The PDF library window: category chips on top, book rows below. */
fun MainActivity.openPdfLibrary() {
    var selectedCat = "সব"
    var titleQuery = ""
    val holder = LinearLayout(this)
    holder.orientation = LinearLayout.VERTICAL
    fun rebuild() {
        holder.removeAllViews()
        holder.addView(
            buildPdfLibraryBody(selectedCat, titleQuery) { c ->
                selectedCat = c
                rebuild()
            },
            lp(MATCH, WRAP)
        )
    }
    rebuild()
    pdfLibraryRefresh = { rebuild() }
    val body = LinearLayout(this)
    body.orientation = LinearLayout.VERTICAL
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
    body.addView(searchEt, lp(MATCH, WRAP, b = dp(8)))
    val sv = ScrollView(this)
    sv.addView(holder)
    body.addView(sv, lp(MATCH, dp(480)))
    val d = dlg()
        .setTitle(L.t("My books", "আমার বই"))
        .setView(body)
        .setNegativeButton(L.t("Close", "বন্ধ করুন"), null)
        .create()
    d.setOnDismissListener { pdfLibraryRefresh = null }
    d.show()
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
    val zooms = floatArrayOf(1f, 1.5f, 2f, 2.5f, 3f)
    var curBitmap: Bitmap? = null
    var closed = false
    val renderLock = Any()
    var theme = PdfBooks.theme(this)

    val pageView = ImageView(this)
    pageView.adjustViewBounds = true
    pageView.scaleType = ImageView.ScaleType.FIT_CENTER
    val status = tv("", 13f, C.muted)
    status.gravity = Gravity.CENTER
    val sv = ScrollView(this)
    sv.addView(pageView)

    val body = LinearLayout(this)
    body.orientation = LinearLayout.VERTICAL
    body.setPadding(dp(16), dp(8), dp(16), dp(8))
    body.addView(status, lp(MATCH, WRAP, b = dp(8)))
    body.addView(sv, lp(MATCH, dp(340)))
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
                body.setBackgroundColor(Color.TRANSPARENT)
                pageView.setBackgroundColor(Color.TRANSPARENT)
                status.setTextColor(C.muted)
            }
        }
    }

    fun updateStatus() {
        status.text = L.t("Page ", "পৃষ্ঠা ") + L.num((page + 1).toString()) +
            " / " + L.num(totalPages.toString())
        zoomLabel.text = L.t("Zoom ", "জুম ") + L.num((zooms[zoomIdx] * 100).toInt().toString()) + "%"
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

    // ---- In-book search (build 128): extracts the book's text once
    // (background thread, cached next to the PDF) and searches it.
    fun showPdfSearchDialog() {
        val et = edit(L.t("Search this book…", "এই বইয়ে খুঁজুন…"), false)
        dlg().setTitle(L.t("Search in book", "বইয়ে খুঁজুন"))
            .setView(et)
            .setPositiveButton(L.t("Search", "খুঁজুন")) { _, _ ->
                val query = et.text.toString().trim()
                if (query.isEmpty()) return@setPositiveButton
                val prog = dlg()
                    .setTitle(L.t("Searching…", "খুঁজছি…"))
                    .setMessage(
                        L.t("Reading page", "পড়ছি পৃষ্ঠা") + " " +
                            L.num("1") + " / " + L.num(book.pageCount.toString())
                    )
                    .setCancelable(false)
                    .show()
                Thread {
                    val outcome = PdfBooks.searchBook(this, book, query) { done, total ->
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
                            }
                            .show()
                    }
                }.start()
            }
            .setNegativeButton(L.t("Cancel", "বাতিল"), null)
            .show()
    }

    prevBtn.setOnClickListener {
        if (page > 0) {
            page--
            PdfBooks.setLastPage(this, book.id, page)
            renderer?.let { render(it) }
        } else {
            toast(L.t("This is the first page", "এটাই প্রথম পৃষ্ঠা"))
        }
    }
    nextBtn.setOnClickListener {
        if (page < totalPages - 1) {
            page++
            PdfBooks.setLastPage(this, book.id, page)
            renderer?.let { render(it) }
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
    themeBtn.setOnClickListener {
        theme = when (theme) {
            "normal" -> "sepia"
            "sepia" -> "night"
            else -> "normal"
        }
        PdfBooks.setTheme(this, theme)
        applyThemeChrome()
        refreshActionLabels()
        renderer?.let { render(it) }
    }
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
    pageView.setOnClickListener { if (autoOn) stopAutoScroll() }

    applyThemeChrome()
    refreshActionLabels()
    updateStatus()
    val d = dlg().setTitle(book.title).setView(body)
        .setNegativeButton(L.t("Close", "বন্ধ করুন"), null).create()
    d.setOnDismissListener {
        stopAutoScroll()
        stopFocusTimer()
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
        pdfLibraryRefresh?.invoke()
    }
    d.show()
    renderer?.let { render(it) }
}
