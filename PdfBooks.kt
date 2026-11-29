package com.powerlock.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

// =====================================================================
// PDF BOOK LIBRARY — "আমার বই" (build 126)
// The user adds their own PDF books from the phone BEFORE a lock starts,
// then reads them DURING the lock, whenever they want — no other app
// needed, no internet needed. Books are copied into the app's private
// storage (filesDir/books/) and organised into categories.
// Adding is disabled during a lock: the system file picker would be
// blocked then anyway, so the button says so instead of failing.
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

    /** Removes the entry and its file. */
    fun remove(ctx: Context, id: String) {
        val list = all(ctx)
        val book = list.firstOrNull { it.id == id } ?: return
        try {
            File(booksDir(ctx), book.fileName).delete()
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
    val holder = LinearLayout(this)
    holder.orientation = LinearLayout.VERTICAL
    fun rebuild() {
        holder.removeAllViews()
        holder.addView(
            buildPdfLibraryBody(selectedCat) { c ->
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
    val sv = ScrollView(this)
    sv.addView(holder)
    body.addView(sv, lp(MATCH, dp(520)))
    val d = dlg()
        .setTitle(L.t("My books", "আমার বই"))
        .setView(body)
        .setNegativeButton(L.t("Close", "বন্ধ করুন"), null)
        .create()
    d.setOnDismissListener { pdfLibraryRefresh = null }
    d.show()
}

/** Library content, built fresh on every refresh (dialog bodies must not be reused). */
private fun MainActivity.buildPdfLibraryBody(selectedCat: String, onSelectCat: (String) -> Unit): View {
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
    // Book rows.
    val shown = if (selectedCat == "সব") books else books.filter { it.category == selectedCat }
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
        r.addView(del)
        r.addView(tv("›", 18f, C.mint, 1), lp(WRAP, WRAP, l = dp(4)))
        r.pressFeedback()
        r.setOnClickListener { openPdfReader(book) }
        c.addView(r, lp(MATCH, WRAP))
    }
    return c
}

/** After picking a PDF, ask which category it belongs to (or a new one). */
fun MainActivity.showPdfCategoryDialog(pending: PendingPdf) {
    val cats = PdfBooks.categories(this)
    val items = (cats + L.t("New category…", "নতুন ক্যাটাগরি…")).toTypedArray()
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
    body.addView(sv, lp(MATCH, dp(400)))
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

    fun updateStatus() {
        status.text = L.t("Page ", "পৃষ্ঠা ") + L.num((page + 1).toString()) +
            " / " + L.num(totalPages.toString())
        zoomLabel.text = L.t("Zoom ", "জুম ") + L.num((zooms[zoomIdx] * 100).toInt().toString()) + "%"
    }

    fun render() {
        val r = renderer ?: return
        val pg = page
        val zm = zooms[zoomIdx]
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
                    bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    p.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    p.close()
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

    prevBtn.setOnClickListener {
        if (page > 0) {
            page--
            PdfBooks.setLastPage(this, book.id, page)
            render()
        } else {
            toast(L.t("This is the first page", "এটাই প্রথম পৃষ্ঠা"))
        }
    }
    nextBtn.setOnClickListener {
        if (page < totalPages - 1) {
            page++
            PdfBooks.setLastPage(this, book.id, page)
            render()
        } else {
            toast(L.t("This is the last page", "এটাই শেষ পৃষ্ঠা"))
        }
    }
    zoomOut.setOnClickListener {
        if (zoomIdx > 0) {
            zoomIdx--
            render()
        }
    }
    zoomIn.setOnClickListener {
        if (zoomIdx < zooms.size - 1) {
            zoomIdx++
            render()
        }
    }

    updateStatus()
    val d = dlg().setTitle(book.title).setView(body)
        .setNegativeButton(L.t("Close", "বন্ধ করুন"), null).create()
    d.setOnDismissListener {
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
    render()
}
