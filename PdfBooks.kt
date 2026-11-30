package com.powerlock.app

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Log
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import androidx.core.content.FileProvider
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.util.UUID

// =====================================================================
// PDF BOOK LIBRARY — "আমার বই" (build 133: the reader is the phone's
// own default PDF viewer — the in-app reader was hard to read, so a tap
// now opens the book in the system PDF app, exactly like opening any PDF
// on the phone. The user adds their own PDF books from the phone BEFORE
// a lock starts, then reads them DURING the lock, whenever they want — no
// other app needed, no internet needed. Books are copied into the app's
// private storage (filesDir/books/) and shared with the viewer through a
// FileProvider. Adding is disabled during a lock: the system file picker
// would be blocked then anyway, so the button says so instead of failing.
// The viewer package is remembered, so the lock never blocks it while
// reading (same always-allowed treatment as the dialer). Folders replace
// the old grouping: the user creates named folders and chooses where each
// PDF goes. Build 132's simplified design is kept: one screen, one
// "PDF যোগ করো" option, folders, and nothing else.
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
            // A real PDF starts with "%PDF" — that is the validity check
            // now (the page count is only a display number and may be
            // unknown for some files, so it never rejects a book).
            val head = ByteArray(5)
            val read = FileInputStream(out).use { it.read(head) }
            if (read < 5 || String(head, Charsets.ISO_8859_1) != "%PDF") {
                out.delete()
                return null
            }
            PendingPdf(title, fileName, pageCountOf(out))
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
    r.setOnClickListener { openPdfExternally(book) }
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
 * Opens a book in the phone's own default PDF viewer (build 133): the
 * in-app reader was hard to read, so a tap now opens the PDF exactly
 * like opening any PDF on the phone — the system viewer, with its own
 * zoom, search and reading position. No chooser: the default viewer
 * opens directly. The viewer package is remembered so the lock never
 * blocks it while reading (same always-allowed treatment as the dialer).
 * If no app on the phone can open PDFs, a short message says so instead
 * of crashing or silently doing nothing.
 */
fun MainActivity.openPdfExternally(book: PdfBook) {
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
    val uri = try {
        FileProvider.getUriForFile(this, packageName + ".fileprovider", file)
    } catch (e: Exception) {
        Log.e(TAG, "pdf share uri failed", e)
        toast(L.t("Could not open this PDF", "এই পিডিএফটি খোলা যায়নি"))
        return
    }
    val intent = Intent(Intent.ACTION_VIEW).apply {
        setDataAndType(uri, "application/pdf")
        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
    }
    // Which apps can open it (needs the application/pdf <queries> entry
    // in the manifest, or package visibility hides every viewer).
    val viewers = try {
        packageManager.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
    } catch (e: Exception) {
        null
    }
    if (viewers.isNullOrEmpty()) {
        toast(
            L.t(
                "No PDF viewer on this phone — install one from Play Store to read PDF books",
                "ফোনে পিডিএফ পড়ার কোনো অ্যাপ নেই — Play Store থেকে একটি PDF ভিউয়ার ইনস্টল করুন"
            )
        )
        return
    }
    // Remember the viewer so the lock never blocks it while reading.
    try {
        val viewerPkg = viewers.firstOrNull()?.activityInfo?.packageName
        if (!viewerPkg.isNullOrEmpty()) {
            Store.settings(this).edit().putString("pdf_viewer_pkg", viewerPkg).apply()
        }
    } catch (_: Exception) {
    }
    try {
        startActivity(intent)
    } catch (e: Exception) {
        Log.e(TAG, "pdf viewer launch failed", e)
        toast(L.t("Could not open the PDF viewer", "পিডিএফ ভিউয়ার খোলা যায়নি"))
    }
}
