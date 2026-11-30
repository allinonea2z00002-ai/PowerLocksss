package com.powerlock.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.UUID

// =====================================================================
// PDF BOOK LIBRARY — "আমার বই" (build 132: SIMPLIFIED, exactly like
// the approved demo — one screen, one "PDF যোগ করো" option, folders,
// and a full-screen reader. Everything the user dropped is gone:
// The heavy extra library is gone (rendering already used Android's
// built-in PdfRenderer; only one dropped feature needed that library),
// and with it all the extra reader features from builds 127-130 and
// the whole old grouping system. The "শেষ পড়া বই" resume card from
// build 131 is gone too — reopening a book simply continues at its
// last page, silently, with no extra UI. Folders replace the old
// grouping: the user creates named folders and chooses where each PDF goes.
// The user adds their own PDF books from the phone BEFORE a lock
// starts, then reads them DURING the lock, whenever they want — no
// other app needed, no internet needed. Books are copied into the
// app's private storage (filesDir/books/). Adding is disabled during
// a lock: the system file picker would be blocked then anyway, so the
// button says so instead of failing.
// =====================================================================

/** One PDF book in the library. [lastPage] is 0-based (the silent resume point). */
data class PdfBook(
    val id: String,
    val title: String,
    val fileName: String,
    val folder: String,
    val addedAt: Long,
    val pageCount: Int,
    val lastPage: Int
)

/** A PDF that was just picked and copied, waiting for its folder. */
data class PendingPdf(val title: String, val fileName: String, val pageCount: Int)

object PdfBooks {
    private const val KEY = "pdf_books_v1"
    private const val FOLDERS_KEY = "pdf_folders_v1"

    /** Books with no folder live here. */
    const val ALL_FOLDER = "সব বই"

    fun booksDir(ctx: Context): File {
        val d = File(ctx.filesDir, "books")
        if (!d.exists()) d.mkdirs()
        return d
    }

    fun fileFor(ctx: Context, book: PdfBook): File = File(booksDir(ctx), book.fileName)

    /** All books, newest first. A corrupt entry list reads as empty.
     * Books saved before folders (with a category) land in "সব বই". */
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
                        folder = o.optString("folder").ifBlank { ALL_FOLDER },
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
                o.put("folder", b.folder)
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

    /** Folders: "সব বই" first, then the user's folders in creation order. */
    fun folders(ctx: Context): List<String> {
        val out = ArrayList<String>()
        out.add(ALL_FOLDER)
        try {
            val arr = JSONArray(Store.settings(ctx).getString(FOLDERS_KEY, "[]") ?: "[]")
            for (i in 0 until arr.length()) {
                val f = arr.optString(i).trim()
                if (f.isNotEmpty() && f != ALL_FOLDER && f !in out) out.add(f)
            }
        } catch (e: Exception) {
            Log.e(TAG, "pdf folders load failed", e)
        }
        return out
    }

    /** Creates a folder. False when the name is blank, "সব বই", or already used. */
    fun addFolder(ctx: Context, name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty() || n == ALL_FOLDER) return false
        val list = folders(ctx)
        if (n in list) return false
        try {
            val arr = JSONArray()
            for (f in list) if (f != ALL_FOLDER) arr.put(f)
            arr.put(n)
            Store.settings(ctx).edit().putString(FOLDERS_KEY, arr.toString()).apply()
            return true
        } catch (e: Exception) {
            Log.e(TAG, "pdf folder save failed", e)
            return false
        }
    }

    fun add(ctx: Context, title: String, fileName: String, folder: String, pageCount: Int): PdfBook {
        val book = PdfBook(
            UUID.randomUUID().toString(), title, fileName,
            folder.ifBlank { ALL_FOLDER },
            System.currentTimeMillis(), pageCount, 0
        )
        val list = all(ctx).toMutableList()
        list.add(book)
        save(ctx, list)
        return book
    }

    /** Removes the entry and its file (plus any leftover search cache file). */
    fun remove(ctx: Context, id: String) {
        val list = all(ctx)
        val book = list.firstOrNull { it.id == id } ?: return
        try {
            File(booksDir(ctx), book.fileName).delete()
        } catch (_: Exception) {
        }
        try {
            File(booksDir(ctx), id + ".txt").delete()
        } catch (_: Exception) {
        }
        save(ctx, list.filter { it.id != id })
    }

    /** Remembers the resume page for a book (silent — no card, no UI). */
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

/** The "আমার বই" tab (build 132): one simple screen, exactly like the
 * approved demo — "PDF যোগ করো", "ফোল্ডার বানাও", and a plain list of
 * folders; tapping a folder shows only its PDFs. No search, no goal,
 * no report, no resume card, no categories. */
fun MainActivity.buildPdfLibraryScreen(): View {
    var openFolder: String? = null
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
        val books = PdfBooks.all(this)
        val folder = openFolder
        if (folder == null) {
            col.addView(buildPdfLibraryHome(books) { name ->
                openFolder = name
                rebuild()
            }, lp(MATCH, WRAP))
        } else {
            col.addView(
                buildPdfFolderView(folder, books.filter { it.folder == folder }) {
                    openFolder = null
                    rebuild()
                },
                lp(MATCH, WRAP)
            )
        }
    }
    root.addView(sv, lp(MATCH, 0, weight = 1f))
    rebuild()
    pdfLibraryRefresh = { rebuild() }
    return root
}

/** "PDF যোগ করো" button: locked during a lock, otherwise opens the picker. */
private fun MainActivity.buildPdfAddButton(): View {
    val locked = Store.isActive(this) || Store.isLocProtecting(this)
    val addBtn = primaryBtn(L.t("Add book", "PDF যোগ করো"))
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
    return addBtn
}

/** Folder list view: add buttons, then one row per folder with its count. */
private fun MainActivity.buildPdfLibraryHome(
    books: List<PdfBook>,
    onOpenFolder: (String) -> Unit
): View {
    val c = card()
    c.addView(section(L.t("My books", "আমার বই")))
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
    c.addView(buildPdfAddButton(), lp(MATCH, dp(48), t = dp(12)))
    if (Store.isActive(this) || Store.isLocProtecting(this)) {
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
    val folderBtn = outlineBtn(L.t("Create folder", "ফোল্ডার বানাও"), C.mint)
    folderBtn.setOnClickListener {
        showPdfNewFolderDialog { pdfLibraryRefresh?.invoke() }
    }
    c.addView(folderBtn, lp(MATCH, dp(44), t = dp(8)))
    if (books.isEmpty()) {
        c.addView(
            tv(
                L.t(
                    "No books yet. Tap \"PDF যোগ করো\" and pick a PDF from any folder on your phone — Downloads or anywhere else. The book is copied into the app, so you can read it offline, even during a lock.",
                    "এখনো কোনো বই যোগ করা হয়নি। \"PDF যোগ করো\" চাপলে ফোনের যেকোনো ফোল্ডার থেকে পিডিএফ বেছে নিতে পারবেন — ডাউনলোডস বা যেকোনো জায়গা থেকে। বইটি অ্যাপের ভেতরে কপি হয়ে যাবে, তাই ইন্টারনেট ছাড়াও পড়া যাবে, লক চলাকালীনও।"
                ),
                13f, C.muted
            ),
            lp(MATCH, WRAP, t = dp(12))
        )
        return c
    }
    for (folder in PdfBooks.folders(this)) {
        val count = books.count { it.folder == folder }
        val r = LinearLayout(this)
        r.gravity = Gravity.CENTER_VERTICAL
        r.setPadding(0, dp(10), 0, dp(10))
        r.addView(
            tv(folder, 16f, C.text, 1),
            lp(0, WRAP, weight = 1f)
        )
        r.addView(
            tv(
                L.num(count.toString()) + L.t(" PDFs", "টি পিডিএফ"),
                13f, C.muted
            ),
            lp(WRAP, WRAP, r = dp(8))
        )
        r.addView(tv("›", 20f, C.mint, 1), lp(WRAP, WRAP))
        r.pressFeedback()
        r.setOnClickListener { onOpenFolder(folder) }
        c.addView(r, lp(MATCH, WRAP, t = dp(8)))
    }
    return c
}

/** One folder's books: back to the folder list, then plain book rows. */
private fun MainActivity.buildPdfFolderView(
    folder: String,
    books: List<PdfBook>,
    onBack: () -> Unit
): View {
    val c = card()
    val back = tv("‹ " + L.t("All folders", "সব ফোল্ডার"), 14f, C.mint, 1)
    back.setPadding(dp(4), dp(8), dp(4), dp(8))
    back.setOnClickListener { onBack() }
    c.addView(back, lp(MATCH, WRAP))
    c.addView(section(folder))
    c.addView(buildPdfAddButton(), lp(MATCH, dp(48), t = dp(8)))
    if (books.isEmpty()) {
        c.addView(
            tv(
                L.t(
                    "No books in this folder yet.",
                    "এই ফোল্ডারে এখনো কোনো বই নেই।"
                ),
                13f, C.muted
            ),
            lp(MATCH, WRAP, t = dp(12))
        )
        return c
    }
    for (book in books) {
        c.addView(buildPdfBookRow(book), lp(MATCH, WRAP))
    }
    return c
}

/** One plain book row: PDF badge, title, page count + resume page, delete. */
private fun MainActivity.buildPdfBookRow(book: PdfBook): View {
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
            L.num(book.pageCount.toString()) + L.t(" pages", " পৃষ্ঠা") + prog,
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
    r.pressFeedback()
    r.setOnClickListener { openPdfReader(book) }
    return r
}

/** Asks for a folder name and creates it. [onCreated] gets the new name. */
fun MainActivity.showPdfNewFolderDialog(onCreated: ((String) -> Unit)? = null) {
    val et = edit(L.t("Folder name", "ফোল্ডারের নাম"), false)
    et.gravity = Gravity.START or Gravity.CENTER_VERTICAL
    val wrap = LinearLayout(this)
    wrap.setPadding(dp(20), dp(8), dp(20), dp(8))
    wrap.addView(et, lp(MATCH, WRAP))
    dlg().setTitle(L.t("Create folder", "ফোল্ডার বানাও"))
        .setView(wrap)
        .setPositiveButton(L.t("Create", "বানাও")) { _, _ ->
            val name = et.text.toString().trim()
            if (name.isEmpty()) {
                toast(L.t("Write a folder name first", "আগে ফোল্ডারের নাম লিখুন"))
            } else if (PdfBooks.addFolder(this, name)) {
                toast(L.t("Folder created", "ফোল্ডার বানানো হয়েছে"))
                onCreated?.invoke(name)
            } else {
                toast(L.t("A folder with this name already exists", "এই নামে ফোল্ডার আছেই"))
            }
        }
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        .show()
}

/** After picking a PDF, ask which folder it goes into (or make a new one). */
fun MainActivity.showPdfFolderDialog(pending: PendingPdf) {
    val folders = PdfBooks.folders(this)
    // NB: setItems needs Array<CharSequence> — a plain toTypedArray() gives
    // Array<String>, which Kotlin will not pass (arrays are invariant).
    val items: Array<CharSequence> = (folders + L.t("New folder…", "নতুন ফোল্ডার…"))
        .map { it as CharSequence }.toTypedArray()
    dlg().setTitle(L.t("Choose a folder", "ফোল্ডার বাছুন"))
        .setItems(items) { _, which ->
            if (which == folders.size) {
                showPdfNewFolderDialog { name -> finishAddBook(pending, name) }
            } else {
                finishAddBook(pending, folders[which])
            }
        }
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        .show()
}

private fun MainActivity.finishAddBook(pending: PendingPdf, folder: String) {
    PdfBooks.add(this, pending.title, pending.fileName, folder, pending.pageCount)
    toast(L.t("Book added", "বই যোগ হয়েছে"))
    pdfLibraryRefresh?.invoke()
}

/**
 * Built-in PDF reader (PdfRenderer, no other app needed). Renders the page
 * as a sharp image (~2x screen width). Full-screen overlay, like reading
 * on the phone: tap the left third for the previous page, the right third
 * for the next, or swipe left/right. Back closes it; the page is saved
 * silently, so reopening the book continues where you stopped. Works
 * offline and during a lock.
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
    var curBitmap: Bitmap? = null
    var closed = false
    val renderLock = Any()

    val pageView = ImageView(this)
    pageView.adjustViewBounds = true
    pageView.scaleType = ImageView.ScaleType.FIT_CENTER
    pageView.isClickable = true
    val status = tv("", 13f, C.muted)
    status.gravity = Gravity.CENTER
    val sv = ScrollView(this)
    sv.addView(pageView)

    val body = LinearLayout(this)
    body.orientation = LinearLayout.VERTICAL
    body.setPadding(dp(16), dp(8), dp(16), dp(8))
    // Full-screen reader (build 131): the body must be opaque —
    // a transparent body would show the library tab behind it.
    body.setBackgroundColor(C.bg)
    // Top bar: back + title — the reader is full-screen, so it carries
    // its own chrome instead of a dialog title.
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
    body.addView(sv, lp(MATCH, 0, weight = 1f))

    fun updateStatus() {
        status.text = L.t("Page ", "পৃষ্ঠা ") + L.num((page + 1).toString()) +
            " / " + L.num(totalPages.toString())
    }

    fun render(r: PdfRenderer) {
        val pg = page
        status.text = L.t("Loading…", "লোড হচ্ছে…")
        Thread {
            var bmp: Bitmap? = null
            synchronized(renderLock) {
                if (closed) return@Thread
                try {
                    val p = r.openPage(pg)
                    val w = (resources.displayMetrics.widthPixels * 0.92f * 2f)
                        .toInt().coerceIn(400, 2800)
                    val h = (w * p.height.toFloat() / p.width.toFloat())
                        .toInt().coerceAtLeast(100)
                    val created = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    p.render(created, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    p.close()
                    bmp = created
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

    fun prevPage() {
        if (page > 0) {
            page--
            PdfBooks.setLastPage(this, book.id, page)
            renderer?.let { render(it) }
        }
    }

    fun nextPage() {
        if (page < totalPages - 1) {
            page++
            PdfBooks.setLastPage(this, book.id, page)
            renderer?.let { render(it) }
        }
    }

    // Tap zones + swipe: left third = previous, right third = next,
    // horizontal fling = turn the page. Vertical drags still scroll,
    // because the ScrollView intercepts them before the tap is recognised.
    val detector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            val w = pageView.width
            if (w <= 0) return false
            when {
                e.x < w / 3f -> prevPage()
                e.x > w * 2f / 3f -> nextPage()
            }
            return true
        }

        override fun onFling(
            e1: MotionEvent?,
            e2: MotionEvent,
            velocityX: Float,
            velocityY: Float
        ): Boolean {
            val dx = e2.x - (e1?.x ?: e2.x)
            val dy = e2.y - (e1?.y ?: e2.y)
            if (kotlin.math.abs(dx) > 80 && kotlin.math.abs(dx) > kotlin.math.abs(dy)) {
                if (dx < 0) nextPage() else prevPage()
                return true
            }
            return false
        }
    })
    pageView.setOnTouchListener { _, ev -> detector.onTouchEvent(ev) }

    /** Closes the reader: saves the page, frees the renderer, drops the overlay. */
    fun closeReader() {
        if (closed) return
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

    updateStatus()
    // Full-screen overlay (build 131) instead of a dialog: back closes it.
    showOverlay(body)
    overlayBack = { closeReader() }
    renderer?.let { render(it) }
}
