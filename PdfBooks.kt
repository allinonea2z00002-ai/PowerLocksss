package com.powerlock.app

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.text.TextUtils
import android.util.Log
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

// =====================================================================
// PDF BOOK LIBRARY — "আমার বই" (build 134: tapping a book opens the
// NEW in-app full-screen PDF reader — PdfRenderer only, pinch zoom,
// themes, bookmarks, silent resume, minutes left, auto page-turn and a
// focus timer. The build-133 default-viewer opening is gone. The user
// adds their own PDF books from the phone BEFORE a lock starts, then
// reads them DURING the lock, whenever they want — no other app needed,
// no internet needed. Books are copied into the app's private storage
// (filesDir/books/). Adding is disabled during a lock: the system file
// picker would be blocked then anyway, so the button says so instead of
// failing. Folders replace the old grouping: the user creates named
// folders and chooses where each PDF goes. Build 132's simplified design
// is kept: one screen, one "PDF যোগ করো" option, folders, and nothing else.
// =====================================================================

/** One PDF book in the library. */
data class PdfBook(
    val id: String,
    val title: String,
    val fileName: String,
    val folder: String,
    val addedAt: Long,
    val pageCount: Int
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
                // Build 176: one corrupt entry must not drop the rest
                try {
                val o = arr.getJSONObject(i)
                out.add(
                    PdfBook(
                        id = o.optString("id"),
                        title = o.optString("title"),
                        fileName = o.optString("file"),
                        folder = o.optString("folder").ifBlank { ALL_FOLDER },
                        addedAt = o.optLong("added", 0),
                        pageCount = o.optInt("pages", 0)
                    )
                )
                } catch (_: Exception) { continue }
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
            System.currentTimeMillis(), pageCount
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

    /**
     * Page count of a PDF file, or 0 when it cannot be told. No renderer
     * is used: the page-tree root's /Count is the largest /Count value in
     * the file (every nested node's count is part of its parent's), so the
     * maximum over all "/Count N" occurrences is the total page count.
     * Only the first 256 KB are scanned — the page tree sits near the top.
     */
    fun pageCountOf(file: File): Int {
        return try {
            val buf = ByteArray(262_144)
            val n = FileInputStream(file).use { it.read(buf) }
            if (n <= 0) return 0
            val text = String(buf, 0, n, Charsets.ISO_8859_1)
            var best = 0
            var i = 0
            while (true) {
                val at = text.indexOf("/Count", i)
                if (at < 0) break
                var j = at + 6
                while (j < n && (text[j] == ' ' || text[j] == '\t' || text[j] == '\r' || text[j] == '\n')) j++
                var v = 0
                var digits = 0
                while (j < n && text[j] in '0'..'9') {
                    v = v * 10 + (text[j] - '0')
                    j++
                    digits++
                }
                if (digits > 0 && v > best) best = v
                i = at + 6
            }
            best
        } catch (e: Exception) {
            Log.e(TAG, "pdf count failed", e)
            0
        }
    }

    /**
     * Copies a picked PDF (Storage Access Framework URI) into the app's
     * private books folder. Returns null when the file is not a readable PDF.
     */
    fun copyFromUri(ctx: Context, uri: Uri): PendingPdf? {
        var outFile: File? = null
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
            outFile = out
            val input = ctx.contentResolver.openInputStream(uri)
            if (input == null) { out.delete(); return null }
            input.use { inp -> FileOutputStream(out).use { o -> inp.copyTo(o) } }
            // A real PDF starts with "%PDF" — that is the validity check
            // now (the page count is only a display number and may be
            // unknown for some files, so it never rejects a book).
            val head = ByteArray(5)
            val read = FileInputStream(out).use { it.read(head) }
            if (read < 4 || String(head, 0, 4, Charsets.ISO_8859_1) != "%PDF") {
                out.delete()
                return null
            }
            PendingPdf(title, fileName, pageCountOf(out))
        } catch (e: Exception) {
            Log.e(TAG, "pdf copy failed", e)
            try { outFile?.delete() } catch (_: Exception) { }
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

/** "PDF যোগ করো" button: only a running timer session blocks adding.
 * The lock state is read fresh on every tap (never captured at build
 * time), and being at a saved place (location protection) does NOT block
 * adding — it lasts all day at home, and adding a book cannot bypass
 * any protection; reading during a lock is allowed anyway. */
private fun MainActivity.buildPdfAddButton(): View {
    val addBtn = primaryBtn(L.t("Add book", "PDF যোগ করো"))
    addBtn.setOnClickListener {
        if (Store.isActive(this)) {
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
    if (Store.isActive(this)) {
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

/** One plain book row: PDF badge, title, page count, delete. */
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
    if (book.pageCount > 0) {
        col.addView(
            tv(
                L.num(book.pageCount.toString()) + L.t(" pages", " পৃষ্ঠা"),
                12f, C.muted
            )
        )
    }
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
fun MainActivity.showPdfNewFolderDialog(
    onCreated: ((String) -> Unit)? = null,
    onCancel: (() -> Unit)? = null
) {
    var created = false
    val et = edit(L.t("Folder name", "ফোল্ডারের নাম"), false)
    et.gravity = Gravity.START or Gravity.CENTER_VERTICAL
    val wrap = LinearLayout(this)
    wrap.setPadding(dp(20), dp(8), dp(20), dp(8))
    wrap.addView(et, lp(MATCH, WRAP))
    val d = dlg().setTitle(L.t("Create folder", "ফোল্ডার বানাও"))
        .setView(wrap)
        .setPositiveButton(L.t("Create", "বানাও"), null)
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        .setOnDismissListener { if (!created) onCancel?.invoke() }
        .create()
    d.show()
    // invalid name keeps the dialog (and any pending book) for retry
    d.getButton(android.app.AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val name = et.text.toString().trim()
        if (name.isEmpty()) {
            et.error = L.t("Write a folder name first", "আগে ফোল্ডারের নাম লিখুন")
        } else if (PdfBooks.addFolder(this, name)) {
            created = true
            toast(L.t("Folder created", "ফোল্ডার বানানো হয়েছে"))
            d.dismiss()
            onCreated?.invoke(name)
        } else {
            et.error = L.t("A folder with this name already exists", "এই নামে ফোল্ডার আছেই")
        }
    }
}

/** After picking a PDF, ask which folder it goes into (or make a new one). */
fun MainActivity.showPdfFolderDialog(pending: PendingPdf) {
    val folders = PdfBooks.folders(this)
    // NB: setItems needs Array<CharSequence> — a plain toTypedArray() gives
    // Array<String>, which Kotlin will not pass (arrays are invariant).
    val items: Array<CharSequence> = (folders + L.t("New folder…", "নতুন ফোল্ডার…"))
        .map { it as CharSequence }.toTypedArray()
    var chosen = false
    fun deletePending() {
        try { java.io.File(PdfBooks.booksDir(this), pending.fileName).delete() } catch (_: Exception) { }
    }
    dlg().setTitle(L.t("Choose a folder", "ফোল্ডার বাছুন"))
        .setItems(items) { _, which ->
            chosen = true
            if (which == folders.size) {
                showPdfNewFolderDialog(
                    onCreated = { name -> finishAddBook(pending, name) },
                    onCancel = { deletePending() }
                )
            } else {
                finishAddBook(pending, folders[which])
            }
        }
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        // Back/dismiss without choosing also deletes the copied file
        .setOnDismissListener { if (!chosen) deletePending() }
        .show()
}

private fun MainActivity.finishAddBook(pending: PendingPdf, folder: String) {
    PdfBooks.add(this, pending.title, pending.fileName, folder, pending.pageCount)
    toast(L.t("Book added", "বই যোগ হয়েছে"))
    pdfLibraryRefresh?.invoke()
}

/**
 * Opens a book in the NEW in-app full-screen PDF reader (build 134):
 * the phone's default viewer is gone — the book now opens inside
 * PowerLock, full screen, with pinch zoom, themes, bookmarks, resume,
 * minutes left, auto page-turn and a focus timer. PdfRenderer only,
 * no new dependencies. A corrupt PDF toasts instead of crashing.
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
    try {
        PdfReader(this, book).show()
    } catch (e: Exception) {
        Log.e(TAG, "pdf reader failed", e)
        toast(L.t("Could not open this PDF", "এই পিডিএফটি খোলা যায়নি"))
    }
}

/** One page, drawn with a Matrix: fit-width base scale x zoom, centred,
 * pan offsets clamped. The page number is drawn at the bottom of the
 * page itself, so it is part of the page, not chrome. */
private class PdfPageView(ctx: Context) : View(ctx) {
    var bitmap: Bitmap? = null
    var zoom = 1f
    var panX = 0f
    var panY = 0f
    var pageNumText = ""
    var onTapThird: ((Int) -> Unit)? = null
    var onDoubleTapPage: (() -> Unit)? = null
    var onFlingPage: ((Boolean) -> Unit)? = null
    var onZoomChanged: ((Float) -> Unit)? = null
    var onZoomEnded: (() -> Unit)? = null
    var onUserInteract: (() -> Unit)? = null
    // Scroll-mode items reuse this view for drawing only: their tap /
    // fling / pinch gestures must not fire — the RecyclerView owns the
    // touch stream there. True in page mode, false in scroll items.
    var gesturesEnabled = true

    private val bmpPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    // Night mode: invert the rendered page (white bg -> black, black text
    // -> white) instead of dimming it with a black overlay, which darkened
    // the background AND the text together and left the text unreadable.
    private val invertPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        colorFilter = ColorMatrixColorFilter(
            floatArrayOf(
                -1f, 0f, 0f, 0f, 255f,
                0f, -1f, 0f, 0f, 255f,
                0f, 0f, -1f, 0f, 255f,
                0f, 0f, 0f, 1f, 0f
            )
        )
    }
    var night = false
        private set
    private val numPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        color = Color.parseColor("#555555")
        textSize = ctx.dp(15).toFloat()
    }
    private val matrix = Matrix()

    private val gesture = GestureDetector(ctx, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean = true
        override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
            val third = when {
                e.x < width / 3f -> 0
                e.x > width * 2f / 3f -> 2
                else -> 1
            }
            onUserInteract?.invoke()
            onTapThird?.invoke(third)
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            onUserInteract?.invoke()
            onDoubleTapPage?.invoke()
            return true
        }

        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (zoom > 1.01f) {
                panX -= dx
                panY -= dy
                clampPan()
                invalidate()
                onUserInteract?.invoke()
                return true
            }
            return false
        }

        override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
            if (zoom <= 1.01f && abs(vx) > abs(vy) && abs(vx) > 400f) {
                onUserInteract?.invoke()
                onFlingPage?.invoke(vx < 0)
                return true
            }
            return false
        }
    })

    private val scaler = ScaleGestureDetector(ctx, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(det: ScaleGestureDetector): Boolean {
            zoom = (zoom * det.scaleFactor).coerceIn(1f, 3f)
            clampPan()
            onZoomChanged?.invoke(zoom)
            onUserInteract?.invoke()
            invalidate()
            return true
        }

        override fun onScaleEnd(det: ScaleGestureDetector) {
            onZoomEnded?.invoke()
        }
    })

    init {
        isClickable = true
    }

    fun contentW(): Float = width * zoom

    fun contentH(): Float {
        val b = bitmap ?: return height.toFloat()
        return width * zoom * b.height / b.width
    }

    private fun offsetX(): Float = (width - contentW()) / 2f + panX

    private fun offsetY(): Float = (height - contentH()) / 2f + panY

    fun clampPan() {
        panX = if (contentW() <= width) 0f
        else panX.coerceIn(-(contentW() - width) / 2f, (contentW() - width) / 2f)
        panY = if (contentH() <= height) 0f
        else panY.coerceIn(-(contentH() - height) / 2f, (contentH() - height) / 2f)
    }

    fun setPageBitmap(b: Bitmap?, zoomV: Float, resetPan: Boolean) {
        bitmap = b
        zoom = zoomV.coerceIn(1f, 3f)
        if (resetPan) {
            panX = 0f
            panY = 0f
        }
        clampPan()
        invalidate()
    }

    fun setNight(n: Boolean) {
        night = n
        numPaint.color =
            if (n) Color.parseColor("#BBBBBB") else Color.parseColor("#555555")
        invalidate()
    }

    fun updateZoom(z: Float) {
        zoom = z.coerceIn(1f, 3f)
        clampPan()
        invalidate()
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!gesturesEnabled) return false
        scaler.onTouchEvent(ev)
        gesture.onTouchEvent(ev)
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap
        if (b != null && !b.isRecycled) {
            val s = width.toFloat() / b.width * zoom
            matrix.reset()
            matrix.setScale(s, s)
            matrix.postTranslate(offsetX(), offsetY())
            canvas.drawBitmap(b, matrix, if (night) invertPaint else bmpPaint)
            if (pageNumText.isNotEmpty()) {
                canvas.drawText(
                    pageNumText, width / 2f,
                    offsetY() + contentH() - context.dp(14).toFloat(), numPaint
                )
            }
        }
    }
}

/** The full-screen reader session: rendering, chrome, themes, zoom,
 * brightness, bookmarks, resume, auto-turn and the focus timer. Build
 * 140 adds a scroll mode: one continuous vertical list of pages
 * (RecyclerView, lazy rendering, page tracking + resume), toggled
 * against the default page-by-page mode. */
private class PdfReader(private val act: MainActivity, private val book: PdfBook) {
    private val uiHandler = Handler(Looper.getMainLooper())
    private val screenW = act.resources.displayMetrics.widthPixels
    private val prefs = Store.settings(act)

    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var pageCount = 0
    private var pageIndex = 0
    private var closed = false

    private var zoomPct = prefs.getInt("pdf_zoom_v1", 100).coerceIn(100, 300)
    private var bright = prefs.getInt("pdf_bright_v1", 0).coerceIn(0, 70)
    private var theme = prefs.getString("pdf_theme", "white") ?: "white"
    private var autoTurnSec = prefs.getInt("pdf_autoturn_v1", 0)
    private var focusMin = 0
    private var focusLeftSec = 0

    // Scroll mode (build 140): "page" (default, one page at a time) or
    // "scroll" (one continuous vertical list of pages). The mode is saved
    // in pdf_read_mode_v1 and remembered next time the reader opens.
    private var readMode = prefs.getString("pdf_read_mode_v1", "page") ?: "page"
    // Height/width of a page, read from page 0 (books are uniform-size).
    // Scroll-mode item heights follow it; A5 (1.414) when it cannot be read.
    private var pageAspect = 1.414f
    private var scrollRv: RecyclerView? = null
    private var scrollHsv: HorizontalScrollView? = null
    private var scrollAdapter: PdfScrollAdapter? = null
    private var scrollLm: LinearLayoutManager? = null
    private var scrollFirstVisible = 0
    private var scrollLastVisible = 0
    // Scroll renders use their own generation: page-mode renders bump the
    // shared `generation` per call, which would discard in-flight scroll
    // renders during a fast fling. A scroll render is only stale when the
    // mode changes or the zoom changes (both bump scrollGen).
    private var scrollGen = 0

    private val lastPage = loadIntMap("pdf_lastpage_v1")
    private val bookmarks = loadBookmarks()

    private val cache = HashMap<Int, Bitmap>()
    private val renderLock = Any()
    private var generation = 0

    private lateinit var dialog: Dialog
    private lateinit var root: FrameLayout
    private lateinit var pageView: PdfPageView
    private lateinit var tintOverlay: View
    private lateinit var nightOverlay: View
    private lateinit var brightOverlay: View
    private lateinit var topBar: LinearLayout
    private lateinit var bottomBar: LinearLayout
    private lateinit var navRow: LinearLayout
    private lateinit var modeBtn: TextView
    private lateinit var sheet: LinearLayout
    private lateinit var titleTv: TextView
    private lateinit var focusTv: TextView
    private lateinit var bookmarkTv: TextView
    private lateinit var zoomTopTv: TextView
    private lateinit var pageLabel: TextView
    private lateinit var remainTv: TextView
    private lateinit var progressBar: ProgressBar
    private lateinit var zoomSeek: SeekBar
    private lateinit var zoomSheetTv: TextView
    private lateinit var brightSeek: SeekBar
    private lateinit var brightTv: TextView
    private val themeChips = ArrayList<TextView>()
    private val autoChips = ArrayList<TextView>()
    private val focusChips = ArrayList<TextView>()
    private val modeChips = ArrayList<TextView>()

    private var barsVisible = true
    private var sheetOpen = false

    // ---------- prefs: per-book JSON maps ----------

    private fun loadIntMap(key: String): MutableMap<String, Int> {
        val m = HashMap<String, Int>()
        try {
            val o = JSONObject(prefs.getString(key, "{}") ?: "{}")
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                m[k] = o.optInt(k)
            }
        } catch (_: Exception) {
        }
        return m
    }

    private fun saveIntMap(key: String, m: Map<String, Int>) {
        try {
            val o = JSONObject()
            for ((k, v) in m) o.put(k, v)
            prefs.edit().putString(key, o.toString()).apply()
        } catch (_: Exception) {
        }
    }

    private fun loadBookmarks(): MutableMap<String, MutableSet<Int>> {
        val m = HashMap<String, MutableSet<Int>>()
        try {
            val o = JSONObject(prefs.getString("pdf_bookmarks_v1", "{}") ?: "{}")
            val keys = o.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                val set = HashSet<Int>()
                val arr = o.optJSONArray(k) ?: continue
                for (i in 0 until arr.length()) set.add(arr.optInt(i))
                m[k] = set
            }
        } catch (_: Exception) {
        }
        return m
    }

    private fun saveBookmarks() {
        try {
            val o = JSONObject()
            for ((k, set) in bookmarks) {
                val arr = JSONArray()
                for (p in set) arr.put(p)
                o.put(k, arr)
            }
            prefs.edit().putString("pdf_bookmarks_v1", o.toString()).apply()
        } catch (_: Exception) {
        }
    }

    // ---------- rendering (PdfRenderer only, background thread) ----------

    private fun cachePut(i: Int, b: Bitmap) {
        val old = cache.put(i, b)
        if (old != null && old !== b) {
            try {
                old.recycle()
            } catch (_: Exception) {
            }
        }
        // total cache cap ~48MB: evict farthest-from-current first
        fun bytes(b: Bitmap) = if (b.isRecycled) 0L else b.width.toLong() * b.height * 4
        var total = cache.values.sumOf { bytes(it) }
        if (total > 48_000_000L) {
            val sorted = cache.entries.sortedByDescending { kotlin.math.abs(it.key - pageIndex) }
            for (e in sorted) {
                if (total <= 48_000_000L) break
                if (e.key == i) continue
                total -= bytes(e.value)
                try { e.value.recycle() } catch (_: Exception) { }
                cache.remove(e.key)
            }
        }
        val keep = cacheKeepSet()
        val it = cache.entries.iterator()
        while (it.hasNext()) {
            val e = it.next()
            if (e.key !in keep) {
                try {
                    e.value.recycle()
                } catch (_: Exception) {
                }
                it.remove()
            }
        }
    }

    /** Bitmaps worth keeping: page mode keeps the current page ±1;
     * scroll mode keeps the visible pages ±1 (a 1,568-page book must
     * never be rendered whole — only the window around the screen). */
    private fun cacheKeepSet(): Set<Int> {
        return if (readMode == "scroll" && scrollLm != null) {
            val lo = (scrollFirstVisible - 1).coerceAtLeast(0)
            val hi = (scrollLastVisible + 1).coerceAtMost(pageCount - 1)
            (lo..hi).toSet()
        } else {
            setOf(pageIndex - 1, pageIndex, pageIndex + 1)
        }
    }

    // ---------- scroll mode (build 140) ----------

    /** One scroll item: a PdfPageView used for drawing only (its own
     * gestures are off — the list owns the touch stream). */
    private inner class PdfScrollAdapter : RecyclerView.Adapter<PdfScrollAdapter.Holder>() {
        inner class Holder(val pv: PdfPageView) : RecyclerView.ViewHolder(pv)

        override fun getItemCount(): Int = pageCount

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val pv = PdfPageView(act)
            pv.gesturesEnabled = false
            val lp = RecyclerView.LayoutParams(pageItemWidth(), pageItemHeight())
            lp.bottomMargin = act.dp(12)
            pv.layoutParams = lp
            return Holder(pv)
        }

        override fun onBindViewHolder(h: Holder, pos: Int) {
            val pv = h.pv
            pv.setNight(theme == "night")
            pv.pageNumText = L.num((pos + 1).toString())
            // Item height follows the zoom (set here, not only at create,
            // so a zoom change re-lays-out the visible items on rebind).
            pv.layoutParams = RecyclerView.LayoutParams(pageItemWidth(), pageItemHeight(pos)).apply {
                bottomMargin = act.dp(12)
            }
            val cached = cache[pos]
            // item width AND height scale with zoom inside a horizontal
            // scroller, so text really enlarges and sides are reachable
            // by panning; bitmap drawn at zoom 1 to fill the item
            if (cached != null && !cached.isRecycled) {
                pv.setPageBitmap(cached, 1f, false)
            } else {
                pv.setPageBitmap(null, 1f, false)
                renderScrollPage(pos)
            }
        }

        override fun onViewRecycled(h: Holder) {
            h.pv.setPageBitmap(null, 1f, false)
        }
    }

    /** Height of one scroll item at the current zoom. Build 176:
     * mixed-size PDFs use each rendered page's own aspect. */
    private fun pageItemWidth(): Int = (screenW * zoomPct / 100f).toInt().coerceAtLeast(1)

    private fun pageItemHeight(pos: Int = pageIndex): Int {
        val b = cache[pos]
        val aspect = if (b != null && !b.isRecycled && b.width > 0) b.height.toFloat() / b.width else pageAspect
        return (screenW * aspect * zoomPct / 100f).toInt().coerceAtLeast(1)
    }

    /** Renders one scroll page lazily on a background thread. The bitmap
     * is only shown when this position is still bound when the render
     * lands; a render that lands after a mode switch or a zoom change is
     * recycled, never shown. */
    private fun renderScrollPage(pos: Int) {
        if (pos !in 0 until pageCount) return
        val gen = scrollGen
        val z = zoomPct
        Thread {
            if (closed || cache.containsKey(pos)) return@Thread
            val bmp = renderBitmap(pos) ?: return@Thread
            uiHandler.post {
                if (closed || gen != scrollGen || z != zoomPct) {
                    try {
                        bmp.recycle()
                    } catch (_: Exception) {
                    }
                    return@post
                }
                // Set the holder first, then cache: cachePut recycles the
                // previous bitmap for this page, which the holder no longer
                // references — a recycled bitmap can never be left on screen.
                val holder = scrollRv?.findViewHolderForAdapterPosition(pos)
                    as? PdfScrollAdapter.Holder
                holder?.pv?.setPageBitmap(bmp, 1f, false)
                cachePut(pos, bmp)
            }
        }.start()
    }

    /** Prefetch the pages just outside the visible scroll window. */
    private fun prefetchScroll() {
        for (n in listOf(scrollFirstVisible - 1, scrollLastVisible + 1)) {
            if (n !in 0 until pageCount || cache.containsKey(n)) continue
            renderScrollPage(n)
        }
    }

    private val scrollListener = object : RecyclerView.OnScrollListener() {
        override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
            val lm = scrollLm ?: return
            val first = lm.findFirstVisibleItemPosition()
            val last = lm.findLastVisibleItemPosition()
            if (first == RecyclerView.NO_POSITION) return
            scrollFirstVisible = first
            scrollLastVisible = last.coerceAtLeast(first)
            if (first != pageIndex) {
                pageIndex = first
                lastPage[book.id] = pageIndex
                saveIntMap("pdf_lastpage_v1", lastPage)
                updateChrome()
                prefetchScroll()
            }
            if (dy != 0) scheduleAutoTurn() // manual scroll resets timer
            scheduleHide()
        }
    }

    /** Zoom changed while scrolling: bitmaps were rendered at the old
     * width and item heights follow the zoom, so drop the cache and
     * rebind the list at the current page. */
    private fun refreshScrollZoom() {
        scrollGen++
        for ((_, b) in cache) {
            try {
                b.recycle()
            } catch (_: Exception) {
            }
        }
        cache.clear()
        // resize the list to the new page width, keep centre roughly
        scrollRv?.layoutParams = FrameLayout.LayoutParams(pageItemWidth(), MATCH)
        scrollAdapter?.notifyDataSetChanged()
        scrollRv?.post { scrollLm?.scrollToPosition(pageIndex) }
        scrollHsv?.post {
            val extra = (pageItemWidth() - screenW).coerceAtLeast(0)
            scrollHsv?.scrollTo(extra / 2, 0)
        }
    }

    /** Switches page/scroll mode, saves the choice, and re-positions the
     * reader at the current page. Auto page-turn is page-mode only. */
    private fun setReadMode(mode: String) {
        if (mode != "page" && mode != "scroll") return
        scrollGen++
        readMode = mode
        try {
            prefs.edit().putString("pdf_read_mode_v1", mode).apply()
        } catch (_: Exception) {
        }
        restyleChips(modeChips, if (mode == "scroll") 1 else 0)
        modeBtn.text = if (mode == "scroll") L.t("Page", "পৃষ্ঠা") else L.t("Scroll", "স্ক্রল")
        if (mode == "scroll") {
            pageView.visibility = View.GONE
            scrollHsv?.visibility = View.VISIBLE
            // width may be stale from page-mode zoom: reset + centre
            scrollRv?.layoutParams = FrameLayout.LayoutParams(pageItemWidth(), MATCH)
            scrollHsv?.post {
                val extra = (pageItemWidth() - screenW).coerceAtLeast(0)
                scrollHsv?.scrollTo(extra / 2, 0)
            }
            navRow.visibility = View.GONE
            scrollFirstVisible = pageIndex
            scrollLastVisible = pageIndex
            scrollLm?.scrollToPosition(pageIndex)
            scrollAdapter?.notifyDataSetChanged()
            prefetchScroll()
            scheduleAutoTurn()
        } else {
            scrollHsv?.visibility = View.GONE
            pageView.visibility = View.VISIBLE
            navRow.visibility = View.VISIBLE
            renderPage(pageIndex, force = false, resetPan = true)
            scheduleAutoTurn()
        }
        updateChrome()
        scheduleHide()
    }

    private fun renderBitmap(i: Int): Bitmap? {
        synchronized(renderLock) {
            if (closed) return null
            return try {
                val r = renderer ?: return null
                val page = r.openPage(i)
                try {
                    var w = (screenW * 2 * zoomPct / 100).coerceIn(1, 3000)
                    var h = (w * page.height / page.width).coerceAtLeast(1)
                    // cap height AND total pixels (~8MP = 32MB max)
                    if (h > 6000) {
                        w = (w * 6000 / h).coerceAtLeast(1)
                        h = 6000
                    }
                    val maxPixels = 8_000_000L
                    if (w.toLong() * h > maxPixels) {
                        val scale = kotlin.math.sqrt(maxPixels.toDouble() / (w.toLong() * h))
                        w = (w * scale).toInt().coerceAtLeast(1)
                        h = (h * scale).toInt().coerceAtLeast(1)
                    }
                    val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                    page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    bmp
                } finally {
                    try {
                        page.close()
                    } catch (_: Exception) {
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "pdf render failed", e)
                null
            }
        }
    }

    private fun renderPage(i: Int, force: Boolean, resetPan: Boolean) {
        if (i !in 0 until pageCount) return
        val cached = if (!force) cache[i] else null
        if (cached != null && !cached.isRecycled) {
            pageView.setPageBitmap(cached, zoomPct / 100f, resetPan)
            prefetchNeighbours()
            return
        }
        generation++
        val gen = generation
        Thread {
            val bmp = renderBitmap(i) ?: return@Thread
            uiHandler.post {
                if (closed || gen != generation) {
                    try {
                        bmp.recycle()
                    } catch (_: Exception) {
                    }
                    return@post
                }
                cachePut(i, bmp)
                if (i == pageIndex) pageView.setPageBitmap(bmp, zoomPct / 100f, resetPan)
                prefetchNeighbours()
            }
        }.start()
    }

    private fun prefetchNeighbours() {
        for (n in listOf(pageIndex - 1, pageIndex + 1)) {
            if (n !in 0 until pageCount || cache.containsKey(n)) continue
            Thread {
                val bmp = renderBitmap(n) ?: return@Thread
                uiHandler.post {
                    if (closed) {
                        try {
                            bmp.recycle()
                        } catch (_: Exception) {
                        }
                    } else if (n == pageIndex) {
                        // This page has since become the current page: its
                        // bitmap is owned by renderPage. A late prefetch must
                        // never overwrite the cache entry and recycle the
                        // bitmap that is on screen — that left the page blank.
                        try {
                            bmp.recycle()
                        } catch (_: Exception) {
                        }
                    } else {
                        cachePut(n, bmp)
                    }
                }
            }.start()
        }
    }

    // ---------- chrome ----------

    private fun updateChrome() {
        pageView.pageNumText = L.num((pageIndex + 1).toString())
        pageLabel.text = L.t("Page", "পৃষ্ঠা") + " " +
            L.num((pageIndex + 1).toString()) + " / " + L.num(pageCount.toString())
        progressBar.max = (pageCount - 1).coerceAtLeast(1)
        progressBar.progress = pageIndex
        val left = pageCount - 1 - pageIndex
        remainTv.text = if (left <= 0) L.t("Last page", "শেষ পৃষ্ঠা")
        else L.t("About ", "আরও ") + L.num(left.toString()) +
            L.t(" min left", " মিনিট বাকি")
        val marked = bookmarks[book.id]?.contains(pageIndex) == true
        bookmarkTv.text = if (marked) "★" else "☆"
        bookmarkTv.setTextColor(if (marked) C.primary else ink)
        pageView.invalidate()
    }

    private fun updateZoomLabels() {
        zoomTopTv.text = L.num(zoomPct.toString()) + "%"
        zoomSheetTv.text = L.num(zoomPct.toString()) + "%"
        if (zoomSeek.progress != zoomPct - 100) zoomSeek.progress = zoomPct - 100
    }

    private fun goToPage(i: Int, manual: Boolean = true) {
        if (pageCount <= 0) return
        pageIndex = i.coerceIn(0, pageCount - 1)
        lastPage[book.id] = pageIndex
        saveIntMap("pdf_lastpage_v1", lastPage)
        updateChrome()
        if (readMode == "scroll") {
            scrollFirstVisible = pageIndex
            scrollLastVisible = pageIndex
            if (manual) scrollLm?.scrollToPosition(pageIndex)
            else scrollRv?.smoothScrollToPosition(pageIndex)
        } else {
            renderPage(pageIndex, force = false, resetPan = true)
        }
        if (manual) {
            scheduleAutoTurn()
            scheduleHide()
        }
    }

    // ---------- bars auto-hide ----------

    private val hideRunnable = Runnable {
        if (!sheetOpen) {
            topBar.visibility = View.GONE
            bottomBar.visibility = View.GONE
            barsVisible = false
        }
    }

    private fun scheduleHide() {
        uiHandler.removeCallbacks(hideRunnable)
        if (!sheetOpen) uiHandler.postDelayed(hideRunnable, 4000)
    }

    private fun showBars() {
        topBar.visibility = View.VISIBLE
        bottomBar.visibility = View.VISIBLE
        barsVisible = true
        scheduleHide()
    }

    private fun toggleBars() {
        if (barsVisible) {
            uiHandler.removeCallbacks(hideRunnable)
            topBar.visibility = View.GONE
            bottomBar.visibility = View.GONE
            barsVisible = false
        } else {
            showBars()
        }
    }

    private fun updateSheetOpen(open: Boolean) {
        sheetOpen = open
        sheet.visibility = if (open) View.VISIBLE else View.GONE
        if (open) {
            uiHandler.removeCallbacks(hideRunnable)
            topBar.visibility = View.VISIBLE
            bottomBar.visibility = View.VISIBLE
            barsVisible = true
        } else {
            scheduleHide()
        }
    }

    // ---------- auto page-turn ----------

    private val autoRunnable = Runnable {
        if (pageIndex < pageCount - 1) {
            goToPage(pageIndex + 1, manual = false)
            scheduleAutoTurn()
        }
    }

    private fun scheduleAutoTurn() {
        uiHandler.removeCallbacks(autoRunnable)
        if (autoTurnSec > 0 && pageIndex < pageCount - 1) {
            uiHandler.postDelayed(autoRunnable, autoTurnSec * 1000L)
        }
    }

    // ---------- focus timer (reminder only — locks nothing) ----------

    private val focusRunnable = object : Runnable {
        override fun run() {
            if (focusLeftSec <= 0) return
            focusLeftSec--
            if (focusLeftSec <= 0) {
                stopFocus()
                try {
                    act.dlg().setTitle(L.t("Focus timer", "ফোকাস টাইমার"))
                        .setMessage(L.t("Time's up! Take a short break.", "সময় শেষ! একটু বিরতি নাও"))
                        .setPositiveButton(L.t("OK", "ঠিক আছে"), null)
                        .show()
                } catch (_: Exception) {
                }
            } else {
                updateFocusLabel()
                uiHandler.postDelayed(this, 1000)
            }
        }
    }

    private fun updateFocusLabel() {
        val m = focusLeftSec / 60
        val s = focusLeftSec % 60
        focusTv.text = L.t("Focus ", "ফোকাস ") +
            L.num(String.format("%02d:%02d", m, s))
    }

    private fun startFocus(min: Int) {
        focusMin = min
        uiHandler.removeCallbacks(focusRunnable)
        if (min <= 0) {
            focusLeftSec = 0
            focusTv.visibility = View.GONE
            return
        }
        focusLeftSec = min * 60
        focusTv.visibility = View.VISIBLE
        updateFocusLabel()
        uiHandler.postDelayed(focusRunnable, 1000)
    }

    private fun stopFocus() {
        uiHandler.removeCallbacks(focusRunnable)
        focusLeftSec = 0
        focusTv.visibility = View.GONE
    }

    // ---------- theme / zoom / brightness ----------

    private fun applyTheme() {
        root.setBackgroundColor(
            when (theme) {
                "sepia" -> Color.parseColor("#F5EEDD")
                "night" -> Color.parseColor("#0B0B0B")
                else -> Color.WHITE
            }
        )
        tintOverlay.visibility = if (theme == "sepia") View.VISIBLE else View.GONE
        // Night mode no longer uses the black overlay: it darkened the white
        // page and the black text together, so the text vanished. The page
        // bitmap is inverted instead (see PdfPageView.setNight), so the text
        // stays light on a dark page at any brightness setting.
        nightOverlay.visibility = View.GONE
        pageView.setNight(theme == "night")
        // Scroll items draw their own night inversion per bind — rebind
        // the visible ones when the theme changes.
        if (readMode == "scroll") scrollAdapter?.notifyDataSetChanged()
        val names = listOf("white", "sepia", "night")
        for ((idx, v) in themeChips.withIndex()) act.styleChip(v, names[idx] == theme)
    }

    private fun applyBrightness() {
        // Build 171: the slider now runs the normal way - right is
        // brighter. [bright] keeps its stored meaning (dim amount
        // 0..70), so old saved values look exactly as before; only the
        // slider position and the % label are flipped.
        brightOverlay.alpha = bright / 100f
        brightTv.text = L.num((100 - bright).toString()) + "%"
        if (brightSeek.progress != 70 - bright) brightSeek.progress = 70 - bright
    }

    private fun applyZoom(pct: Int, rerender: Boolean) {
        zoomPct = pct.coerceIn(100, 300)
        pageView.updateZoom(zoomPct / 100f)
        updateZoomLabels()
        if (rerender) {
            if (readMode == "scroll") refreshScrollZoom()
            else renderPage(pageIndex, force = true, resetPan = false)
        }
    }

    private fun persistZoom() {
        try {
            prefs.edit().putInt("pdf_zoom_v1", zoomPct).apply()
        } catch (_: Exception) {
        }
    }

    /** Build 172: bookmark list for this book - tap a page to jump to it. */
    private fun showBookmarks() {
        val pages = (bookmarks[book.id] ?: emptySet()).sorted()
        if (pages.isEmpty()) {
            act.toast(L.t("No bookmarks in this book yet — tap ☆ to add one", "এই বইয়ে এখনো বুকমার্ক নেই — ☆ চেপে যোগ করুন"))
            return
        }
        val items = pages.map {
            L.t("Page ", "পৃষ্ঠা ") + L.num((it + 1).toString()) +
                if (it == pageIndex) L.t(" (current)", " (এখন এখানে)") else ""
        }.toTypedArray()
        // Build 176: long-press deletes a bookmark; jumping closes the
        // settings sheet so the page is actually visible
        val d = act.dlg()
            .setTitle(L.t("Bookmarks — long-press to delete", "বুকমার্ক — মুছতে চেপে ধরুন"))
            .setItems(items) { _, which ->
                updateSheetOpen(false)
                goToPage(pages[which])
            }
            .setNegativeButton(L.t("Close", "বন্ধ করুন"), null)
            .create()
        d.show()
        d.listView?.setOnItemLongClickListener { _, _, which, _ ->
            bookmarks[book.id]?.remove(pages[which])
            saveBookmarks()
            updateChrome()
            act.toast(L.t("Bookmark removed", "বুকমার্ক সরানো হয়েছে"))
            d.dismiss()
            true
        }
    }

    private fun toggleBookmark() {
        val set = bookmarks.getOrPut(book.id) { HashSet() }
        if (set.contains(pageIndex)) {
            set.remove(pageIndex)
            saveBookmarks()
            updateChrome()
            act.toast(L.t("Bookmark removed", "বুকমার্ক সরানো হয়েছে"))
        } else {
            set.add(pageIndex)
            saveBookmarks()
            updateChrome()
            act.toast(L.t("Bookmarked", "বুকমার্ক হয়েছে"))
        }
    }

    private fun restyleChips(list: List<TextView>, sel: Int) {
        for ((i, v) in list.withIndex()) act.styleChip(v, i == sel)
    }

    // ---------- UI ----------

    private fun barBg(): Int = Color.WHITE
    // Demo-style light chrome: dark ink on the white floating cards.
    private val ink = Color.parseColor("#22312A")
    private val inkMuted = Color.parseColor("#6E7F74")
    private val demoGreen = Color.parseColor("#177A5B")

    private fun buildUi() {
        dialog = Dialog(act, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.setCanceledOnTouchOutside(false)
        root = FrameLayout(act)
        root.setBackgroundColor(Color.WHITE)

        pageView = PdfPageView(act)
        root.addView(pageView, FrameLayout.LayoutParams(MATCH, MATCH))
        pageView.onTapThird = { third ->
            when (third) {
                0 -> goToPage(pageIndex - 1)
                2 -> goToPage(pageIndex + 1)
            }
        }
        pageView.onDoubleTapPage = { toggleBars() }
        pageView.onFlingPage = { next -> goToPage(if (next) pageIndex + 1 else pageIndex - 1) }
        pageView.onZoomChanged = { z ->
            zoomPct = (z * 100).toInt().coerceIn(100, 300)
            updateZoomLabels()
        }
        pageView.onZoomEnded = {
            persistZoom()
            renderPage(pageIndex, force = true, resetPan = false)
        }
        pageView.onUserInteract = { scheduleHide() }

        // Scroll mode (build 140): a vertical RecyclerView of pages under
        // the same overlays and bars. Only the visible pages +1 neighbour
        // are rendered (see PdfScrollAdapter); the list itself is hidden
        // until the user picks scroll mode.
        scrollRv = RecyclerView(act)
        scrollLm = LinearLayoutManager(act, LinearLayoutManager.VERTICAL, false)
        scrollRv?.layoutManager = scrollLm
        scrollAdapter = PdfScrollAdapter()
        scrollRv?.adapter = scrollAdapter
        scrollRv?.addOnScrollListener(scrollListener)
        // Double-tap toggles the bars and pinch zooms; every other touch
        // is left to the list (returning false keeps scrolling working).
        val scrollGestures = GestureDetector(act, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onDoubleTap(e: MotionEvent): Boolean {
                toggleBars()
                return true
            }
        })
        val scrollScaler = ScaleGestureDetector(act, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(det: ScaleGestureDetector): Boolean {
                zoomPct = (zoomPct * det.scaleFactor).toInt().coerceIn(100, 300)
                updateZoomLabels()
                return true
            }

            override fun onScaleEnd(det: ScaleGestureDetector) {
                persistZoom()
                refreshScrollZoom()
            }
        })
        scrollRv?.setOnTouchListener { v, ev ->
            scrollScaler.onTouchEvent(ev)
            scrollGestures.onTouchEvent(ev)
            // two fingers = pinch: stop parents stealing the gesture
            if (ev.pointerCount > 1) v.parent?.requestDisallowInterceptTouchEvent(true)
            else if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        // horizontal scroller around the list: zoomed pages are wider
        // than the screen and pan sideways instead of cropping
        val hsv = HorizontalScrollView(act)
        hsv.isHorizontalScrollBarEnabled = false
        hsv.visibility = View.GONE
        hsv.addView(scrollRv, FrameLayout.LayoutParams(pageItemWidth(), MATCH))
        scrollHsv = hsv
        root.addView(hsv, FrameLayout.LayoutParams(MATCH, MATCH))

        // Theme tint (sepia) and night dim sit above the page, below the bars.
        tintOverlay = View(act)
        tintOverlay.setBackgroundColor(Color.argb(28, 190, 150, 80))
        tintOverlay.isClickable = false
        tintOverlay.visibility = View.GONE
        root.addView(tintOverlay, FrameLayout.LayoutParams(MATCH, MATCH))
        nightOverlay = View(act)
        nightOverlay.setBackgroundColor(Color.BLACK)
        nightOverlay.alpha = 0.45f
        nightOverlay.isClickable = false
        nightOverlay.visibility = View.GONE
        root.addView(nightOverlay, FrameLayout.LayoutParams(MATCH, MATCH))
        // Brightness dim (separate overlay, page only).
        brightOverlay = View(act)
        brightOverlay.setBackgroundColor(Color.BLACK)
        brightOverlay.alpha = bright / 100f
        brightOverlay.isClickable = false
        root.addView(brightOverlay, FrameLayout.LayoutParams(MATCH, MATCH))

        // ----- top bar -----
        topBar = LinearLayout(act)
        topBar.orientation = LinearLayout.HORIZONTAL
        topBar.gravity = Gravity.CENTER_VERTICAL
        topBar.background = rounded(barBg(), act.dp(16).toFloat())
        topBar.setPadding(act.dp(12), act.dp(8), act.dp(12), act.dp(8))
        topBar.elevation = act.dp(6).toFloat()
        titleTv = act.tv(book.title, 15f, ink, 1)
        titleTv.ellipsize = TextUtils.TruncateAt.END
        titleTv.maxLines = 1
        topBar.addView(titleTv, lp(0, WRAP, weight = 1f))
        focusTv = act.tv("", 13f, C.primary, 1)
        focusTv.visibility = View.GONE
        topBar.addView(focusTv, lp(WRAP, WRAP, r = act.dp(8)))
        bookmarkTv = act.tv("☆", 20f, ink)
        bookmarkTv.setPadding(act.dp(6), act.dp(2), act.dp(6), act.dp(2))
        bookmarkTv.setOnClickListener { toggleBookmark(); scheduleHide() }
        // Build 172: long-press the star for the bookmark list
        bookmarkTv.setOnLongClickListener { showBookmarks(); true }
        topBar.addView(bookmarkTv, lp(WRAP, WRAP))
        val zoomMinus = act.tv("−", 18f, ink, 1)
        zoomMinus.setPadding(act.dp(8), act.dp(2), act.dp(8), act.dp(2))
        zoomMinus.setOnClickListener { applyZoom(zoomPct - 10, rerender = true); persistZoom(); scheduleHide() }
        topBar.addView(zoomMinus, lp(WRAP, WRAP))
        zoomTopTv = act.tv(L.num(zoomPct.toString()) + "%", 13f, ink, 1)
        zoomTopTv.setPadding(act.dp(2), act.dp(2), act.dp(2), act.dp(2))
        topBar.addView(zoomTopTv, lp(WRAP, WRAP))
        val zoomPlus = act.tv("+", 18f, ink, 1)
        zoomPlus.setPadding(act.dp(8), act.dp(2), act.dp(8), act.dp(2))
        zoomPlus.setOnClickListener { applyZoom(zoomPct + 10, rerender = true); persistZoom(); scheduleHide() }
        topBar.addView(zoomPlus, lp(WRAP, WRAP))
        // Reading-mode toggle (build 140): "স্ক্রল" in page mode, "পৃষ্ঠা"
        // in scroll mode. The same choice also lives in the settings sheet.
        modeBtn = act.tv(if (readMode == "scroll") L.t("Page", "পৃষ্ঠা") else L.t("Scroll", "স্ক্রল"), 13f, C.primary, 1)
        modeBtn.setPadding(act.dp(8), act.dp(2), act.dp(8), act.dp(2))
        modeBtn.setOnClickListener {
            setReadMode(if (readMode == "scroll") "page" else "scroll")
            scheduleHide()
        }
        topBar.addView(modeBtn, lp(WRAP, WRAP, l = act.dp(4)))
        val gear = IconView(act, Ic.GEAR, ink)
        gear.setPadding(act.dp(4), act.dp(4), act.dp(4), act.dp(4))
        gear.setOnClickListener { updateSheetOpen(!sheetOpen) }
        topBar.addView(gear, lp(act.dp(28), act.dp(28), l = act.dp(4)))
        val topParams = FrameLayout.LayoutParams(MATCH, WRAP, Gravity.TOP)
        topParams.setMargins(act.dp(16), act.dp(12), act.dp(16), 0)
        root.addView(topBar, topParams)

        // ----- bottom bar -----
        bottomBar = LinearLayout(act)
        bottomBar.orientation = LinearLayout.VERTICAL
        bottomBar.background = rounded(barBg(), act.dp(16).toFloat())
        bottomBar.setPadding(act.dp(14), act.dp(10), act.dp(14), act.dp(10))
        bottomBar.elevation = act.dp(6).toFloat()
        progressBar = ProgressBar(act, null, android.R.attr.progressBarStyleHorizontal)
        progressBar.max = (pageCount - 1).coerceAtLeast(1)
        progressBar.progress = pageIndex
        progressBar.progressTintList = ColorStateList.valueOf(C.primary)
        progressBar.progressBackgroundTintList = ColorStateList.valueOf(Color.parseColor("#DCE5E1"))
        bottomBar.addView(progressBar, LinearLayout.LayoutParams(MATCH, act.dp(6)))
        navRow = LinearLayout(act)
        navRow.orientation = LinearLayout.HORIZONTAL
        navRow.gravity = Gravity.CENTER_VERTICAL
        val prevTv = act.tv("‹ " + L.t("Prev", "আগের"), 14f, inkMuted, 1)
        prevTv.setPadding(act.dp(4), act.dp(8), act.dp(4), act.dp(8))
        prevTv.setOnClickListener { goToPage(pageIndex - 1) }
        navRow.addView(prevTv, lp(WRAP, WRAP))
        pageLabel = act.tv("", 14f, ink, 1)
        pageLabel.gravity = Gravity.CENTER
        navRow.addView(pageLabel, lp(0, WRAP, weight = 1f))
        val nextTv = act.tv(L.t("Next", "পরের") + " ›", 14f, Color.WHITE, 1)
        nextTv.background = rounded(demoGreen, act.dp(10).toFloat())
        nextTv.setPadding(act.dp(12), act.dp(8), act.dp(12), act.dp(8))
        nextTv.setOnClickListener { goToPage(pageIndex + 1) }
        navRow.addView(nextTv, lp(WRAP, WRAP))
        bottomBar.addView(navRow, lp(MATCH, WRAP, t = act.dp(4)))
        remainTv = act.tv("", 12f, inkMuted)
        remainTv.gravity = Gravity.CENTER
        bottomBar.addView(remainTv, lp(MATCH, WRAP, t = act.dp(2)))
        val bottomParams = FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM)
        bottomParams.setMargins(act.dp(16), 0, act.dp(16), act.dp(12))
        root.addView(bottomBar, bottomParams)

        buildSheet()
        val sheetParams = FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM)
        sheetParams.setMargins(act.dp(12), 0, act.dp(12), act.dp(12))
        root.addView(sheet, sheetParams)

        dialog.setContentView(root)
        dialog.setOnDismissListener { cleanup() }
    }

    private fun buildSheet() {
        sheet = LinearLayout(act)
        sheet.orientation = LinearLayout.VERTICAL
        sheet.background = rounded(C.card, act.dp(20).toFloat())
        sheet.setPadding(act.dp(16), act.dp(16), act.dp(16), act.dp(16))
        sheet.visibility = View.GONE

        sheet.addView(act.tv(L.t("Theme", "থিম"), 13f, C.muted), lp(WRAP, WRAP))
        val themeRow = LinearLayout(act)
        themeRow.orientation = LinearLayout.HORIZONTAL
        val themeNames = listOf("white", "sepia", "night")
        val themeLabels = listOf(L.t("White", "সাদা"), L.t("Sepia", "সেপিয়া"), L.t("Night", "রাত"))
        for ((i, label) in themeLabels.withIndex()) {
            val ch = act.chip(label, themeNames[i] == theme)
            ch.setOnClickListener {
                theme = themeNames[i]
                try {
                    prefs.edit().putString("pdf_theme", theme).apply()
                } catch (_: Exception) {
                }
                applyTheme()
                scheduleHide()
            }
            themeChips.add(ch)
            themeRow.addView(ch, lp(0, WRAP, r = if (i < 2) act.dp(8) else 0, t = act.dp(8), weight = 1f))
        }
        sheet.addView(themeRow, lp(MATCH, WRAP))

        // Reading mode (build 140): page by page, or one continuous
        // vertical scroll. Saved in pdf_read_mode_v1; the top bar has
        // the same toggle. Page mode stays the default.
        sheet.addView(act.tv(L.t("Reading mode", "পড়ার ধরন"), 13f, C.muted), lp(WRAP, WRAP, t = act.dp(14)))
        val modeRow = LinearLayout(act)
        modeRow.orientation = LinearLayout.HORIZONTAL
        val modeValues = listOf("page", "scroll")
        val modeLabels = listOf(L.t("Page", "পৃষ্ঠা"), L.t("Scroll", "স্ক্রল"))
        for ((i, label) in modeLabels.withIndex()) {
            val ch = act.chip(label, modeValues[i] == readMode)
            ch.setOnClickListener { setReadMode(modeValues[i]) }
            modeChips.add(ch)
            modeRow.addView(ch, lp(0, WRAP, r = if (i < 1) act.dp(8) else 0, t = act.dp(8), weight = 1f))
        }
        sheet.addView(modeRow, lp(MATCH, WRAP))

        // Build 172: bookmarks list/jump from the sheet too
        val bmBtn = act.outlineBtn(L.t("★ Bookmarks", "★ বুকমার্ক"), C.primary)
        bmBtn.setOnClickListener { showBookmarks() }
        sheet.addView(bmBtn, lp(MATCH, act.dp(48), t = act.dp(14)))

        // Zoom: − / SeekBar / + with % label.
        val zoomHead = LinearLayout(act)
        zoomHead.orientation = LinearLayout.HORIZONTAL
        zoomHead.gravity = Gravity.CENTER_VERTICAL
        zoomHead.addView(act.tv(L.t("Zoom", "জুম"), 13f, C.muted), lp(0, WRAP, weight = 1f))
        zoomSheetTv = act.tv(L.num(zoomPct.toString()) + "%", 14f, C.primary, 1)
        zoomHead.addView(zoomSheetTv, lp(WRAP, WRAP))
        sheet.addView(zoomHead, lp(MATCH, WRAP, t = act.dp(14)))
        val zoomRow = LinearLayout(act)
        zoomRow.orientation = LinearLayout.HORIZONTAL
        zoomRow.gravity = Gravity.CENTER_VERTICAL
        val zMinus = act.tv("−", 20f, C.mint, 1)
        zMinus.setPadding(act.dp(8), act.dp(2), act.dp(8), act.dp(2))
        zMinus.setOnClickListener { applyZoom(zoomPct - 10, rerender = true); persistZoom() }
        zoomRow.addView(zMinus, lp(WRAP, WRAP))
        zoomSeek = SeekBar(act)
        zoomSeek.max = 200
        zoomSeek.progress = zoomPct - 100
        zoomSeek.progressTintList = ColorStateList.valueOf(C.primary)
        zoomSeek.progressBackgroundTintList = ColorStateList.valueOf(C.card2)
        zoomSeek.thumbTintList = ColorStateList.valueOf(C.mint)
        zoomSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                if (!fromUser) return
                zoomPct = 100 + p
                pageView.updateZoom(zoomPct / 100f)
                updateZoomLabels()
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {
                persistZoom()
                if (readMode == "scroll") refreshScrollZoom()
                else renderPage(pageIndex, force = true, resetPan = false)
            }
        })
        zoomRow.addView(zoomSeek, lp(0, WRAP, weight = 1f))
        val zPlus = act.tv("+", 20f, C.mint, 1)
        zPlus.setPadding(act.dp(8), act.dp(2), act.dp(8), act.dp(2))
        zPlus.setOnClickListener { applyZoom(zoomPct + 10, rerender = true); persistZoom() }
        zoomRow.addView(zPlus, lp(WRAP, WRAP))
        sheet.addView(zoomRow, lp(MATCH, WRAP))

        // Brightness: SeekBar with % label.
        val brightHead = LinearLayout(act)
        brightHead.orientation = LinearLayout.HORIZONTAL
        brightHead.gravity = Gravity.CENTER_VERTICAL
        brightHead.addView(act.tv(L.t("Brightness", "উজ্জ্বলতা"), 13f, C.muted), lp(0, WRAP, weight = 1f))
        brightTv = act.tv(L.num((100 - bright).toString()) + "%", 14f, C.primary, 1)
        brightHead.addView(brightTv, lp(WRAP, WRAP))
        sheet.addView(brightHead, lp(MATCH, WRAP, t = act.dp(12)))
        brightSeek = SeekBar(act)
        brightSeek.max = 70
        brightSeek.progress = 70 - bright
        brightSeek.progressTintList = ColorStateList.valueOf(C.primary)
        brightSeek.progressBackgroundTintList = ColorStateList.valueOf(C.card2)
        brightSeek.thumbTintList = ColorStateList.valueOf(C.mint)
        brightSeek.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                bright = 70 - p
                applyBrightness()
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {
                try {
                    prefs.edit().putInt("pdf_bright_v1", bright).apply()
                } catch (_: Exception) {
                }
            }
        })
        sheet.addView(brightSeek, lp(MATCH, WRAP))

        // Auto page-turn: Off / 15 / 30 / 60 seconds.
        sheet.addView(act.tv(L.t("Auto page-turn", "অটো পৃষ্ঠা বদল"), 13f, C.muted), lp(WRAP, WRAP, t = act.dp(14)))
        val autoRow = LinearLayout(act)
        autoRow.orientation = LinearLayout.HORIZONTAL
        val autoValues = intArrayOf(0, 15, 30, 60)
        val autoLabels = listOf(
            L.t("Off", "বন্ধ"),
            L.num("15") + L.t(" sec", " সে."),
            L.num("30") + L.t(" sec", " সে."),
            L.num("60") + L.t(" sec", " সে.")
        )
        for ((i, label) in autoLabels.withIndex()) {
            val ch = act.chip(label, autoValues[i] == autoTurnSec)
            ch.setOnClickListener {
                autoTurnSec = autoValues[i]
                try {
                    prefs.edit().putInt("pdf_autoturn_v1", autoTurnSec).apply()
                } catch (_: Exception) {
                }
                restyleChips(autoChips, i)
                scheduleAutoTurn()
            }
            autoChips.add(ch)
            autoRow.addView(ch, lp(0, WRAP, r = if (i < 3) act.dp(6) else 0, t = act.dp(8), weight = 1f))
        }
        sheet.addView(autoRow, lp(MATCH, WRAP))

        // Focus timer: Off / 10 / 20 / 30 minutes (this session only).
        sheet.addView(act.tv(L.t("Focus timer", "ফোকাস টাইমার"), 13f, C.muted), lp(WRAP, WRAP, t = act.dp(14)))
        val focusRow = LinearLayout(act)
        focusRow.orientation = LinearLayout.HORIZONTAL
        val focusValues = intArrayOf(0, 10, 20, 30)
        val focusLabels = listOf(
            L.t("Off", "বন্ধ"),
            L.num("10") + L.t(" min", " মিনিট"),
            L.num("20") + L.t(" min", " মিনিট"),
            L.num("30") + L.t(" min", " মিনিট")
        )
        for ((i, label) in focusLabels.withIndex()) {
            val ch = act.chip(label, focusValues[i] == focusMin)
            ch.setOnClickListener {
                restyleChips(focusChips, i)
                startFocus(focusValues[i])
            }
            focusChips.add(ch)
            focusRow.addView(ch, lp(0, WRAP, r = if (i < 3) act.dp(6) else 0, t = act.dp(8), weight = 1f))
        }
        sheet.addView(focusRow, lp(MATCH, WRAP))
    }

    fun show() {
        val file = PdfBooks.fileFor(act, book)
        try {
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd!!)
        } catch (e: Exception) {
            Log.e(TAG, "pdf open failed", e)
            cleanup()
            act.toast(L.t("Could not open this PDF", "এই পিডিএফটি খোলা যায়নি"))
            return
        }
        pageCount = try {
            renderer?.pageCount ?: 0
        } catch (_: Exception) {
            0
        }
        if (pageCount <= 0) {
            cleanup()
            act.toast(L.t("Could not open this PDF", "এই পিডিএফটি খোলা যায়নি"))
            return
        }
        pageIndex = (lastPage[book.id] ?: 0).coerceIn(0, pageCount - 1)
        // Scroll-mode item heights come from the first page's aspect
        // (books are uniform-size); A5 when it cannot be read.
        pageAspect = try {
            val p0 = renderer?.openPage(0)
            val a = if (p0 != null) p0.height.toFloat() / p0.width.coerceAtLeast(1) else 1.414f
            try {
                p0?.close()
            } catch (_: Exception) {
            }
            a
        } catch (_: Exception) {
            1.414f
        }
        buildUi()
        pageView.updateZoom(zoomPct / 100f)
        applyTheme()
        applyBrightness()
        updateZoomLabels()
        updateChrome()
        dialog.show()
        try {
            dialog.window?.setLayout(MATCH, MATCH)
        } catch (_: Exception) {
        }
        if (readMode == "scroll") {
            setReadMode("scroll")
        } else {
            renderPage(pageIndex, force = false, resetPan = true)
            scheduleAutoTurn()
        }
        scheduleHide()
    }

    private fun cleanup() {
        closed = true
        try {
            uiHandler.removeCallbacksAndMessages(null)
        } catch (_: Exception) {
        }
        // Save the last-read page on dismiss. Build 174: only when the
        // book actually opened - a failed open must not erase it to 0
        if (pageCount > 0) {
            try {
                lastPage[book.id] = pageIndex
                saveIntMap("pdf_lastpage_v1", lastPage)
            } catch (_: Exception) {
            }
        }
        synchronized(renderLock) {
            try {
                renderer?.close()
            } catch (_: Exception) {
            }
            renderer = null
            try {
                pfd?.close()
            } catch (_: Exception) {
            }
            pfd = null
        }
        for ((_, b) in cache) {
            try {
                b.recycle()
            } catch (_: Exception) {
            }
        }
        cache.clear()
        try {
            pageView.bitmap = null
        } catch (_: Exception) {
        }
        try {
            scrollRv?.adapter = null
        } catch (_: Exception) {
        }
        scrollRv = null
        scrollAdapter = null
        scrollLm = null
    }
}
