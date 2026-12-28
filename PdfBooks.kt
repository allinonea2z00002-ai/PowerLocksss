package com.powerlock.app

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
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
import android.view.ViewTreeObserver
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
import kotlin.math.roundToInt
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
    // Build 213 (audit B): why the last copy failed, for an honest toast.
    @Volatile var lastCopyError: String? = null
    private const val MAX_PDF_BYTES = 200L * 1024 * 1024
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

    // ---- Build 225: a picked PDF survives rotation / process death ----
    // Before, the copy thread and the folder dialog were tied to the
    // activity that picked the file: rotating during the copy (or the
    // process dying) lost the book and left the copied file orphaned in
    // books/ with no library entry. Now the picked URI is persisted
    // (with a persistable read grant) before copying starts, the copy
    // goes to a ".part" file, the finished book is persisted as
    // "pending" before the .part is renamed into place, and the next
    // activity instance resumes from whichever step was reached:
    // pending book -> folder dialog again; pending URI -> copy again
    // (the stale .part is deleted first, so no orphan is left).
    private const val PENDING_URI_KEY = "pdf_pending_copy_uri"
    private const val PENDING_BOOK_KEY = "pdf_pending_book_v1"
    private const val COPY_ERROR_KEY = "pdf_copy_error"

    @Volatile
    private var copying = false
    private val copyLock = Any()

    fun isCopying(): Boolean = copying

    /** Persists the picked URI before the copy starts. False when a
     * copy or a folder choice is already pending (that book first). */
    fun rememberPendingCopy(ctx: Context, uri: Uri): Boolean {
        if (copying || pendingBook(ctx) != null) return false
        Store.settings(ctx).edit()
            .putString(PENDING_URI_KEY, uri.toString())
            .remove(COPY_ERROR_KEY)
            .commit()
        return true
    }

    fun pendingCopyUri(ctx: Context): String? =
        Store.settings(ctx).getString(PENDING_URI_KEY, null)

    /** The persisted copy-failure reason, cleared as it is taken, so a
     * failure during rotation/process death is still reported once. */
    fun takeCopyError(ctx: Context): String? {
        val err = Store.settings(ctx).getString(COPY_ERROR_KEY, null) ?: return null
        Store.settings(ctx).edit().remove(COPY_ERROR_KEY).commit()
        return err
    }

    private fun savePendingBook(ctx: Context, pending: PendingPdf) {
        try {
            val o = JSONObject()
            o.put("title", pending.title)
            o.put("file", pending.fileName)
            o.put("pages", pending.pageCount)
            Store.settings(ctx).edit()
                .putString(PENDING_BOOK_KEY, o.toString())
                .remove(PENDING_URI_KEY)
                .remove(COPY_ERROR_KEY)
                .commit()
        } catch (e: Exception) {
            Log.e(TAG, "pdf pending save failed", e)
        }
    }

    /** A copied book still waiting for its folder, if any. If the
     * process died between persisting it and renaming the .part file
     * into place, the rename is finished here. If both files are gone
     * the pending record is cleared with an honest error instead of
     * leaving a dead entry. */
    fun pendingBook(ctx: Context): PendingPdf? {
        val raw = try { Store.settings(ctx).getString(PENDING_BOOK_KEY, null) } catch (e: Exception) {
            backupCorruptJson(Store.settings(ctx), PENDING_BOOK_KEY,
                rawPrefValue(Store.settings(ctx), PENDING_BOOK_KEY))
            Store.settings(ctx).edit().remove(PENDING_BOOK_KEY).commit()
            return null
        } ?: return null
        val pending = try {
            val o = JSONObject(raw)
            PendingPdf(o.optString("title"), o.optString("file"), o.optInt("pages", 0))
        } catch (e: Exception) {
            backupCorruptJson(Store.settings(ctx), PENDING_BOOK_KEY, raw)
            Log.e(TAG, "pdf pending read failed", e)
            null
        }
        if (pending == null || pending.fileName.isEmpty()) {
            if (pending != null) backupCorruptJson(Store.settings(ctx), PENDING_BOOK_KEY, raw)
            Store.settings(ctx).edit().remove(PENDING_BOOK_KEY).commit()
            return null
        }
        val dir = booksDir(ctx)
        val finalFile = File(dir, pending.fileName)
        if (finalFile.exists()) return pending
        val part = File(dir, pending.fileName + ".part")
        if (part.exists() && part.renameTo(finalFile)) return pending
        Store.settings(ctx).edit()
            .remove(PENDING_BOOK_KEY)
            .putString(
                COPY_ERROR_KEY,
                L.t(
                    "That book could not be added — please add it again",
                    "বইটি যোগ করা যায়নি — আবার যোগ করুন"
                )
            )
            .commit()
        return null
    }

    fun clearPendingBook(ctx: Context, fileName: String) {
        val raw = try { Store.settings(ctx).getString(PENDING_BOOK_KEY, null) } catch (_: Exception) {
            backupCorruptJson(Store.settings(ctx), PENDING_BOOK_KEY,
                rawPrefValue(Store.settings(ctx), PENDING_BOOK_KEY)); null
        } ?: return
        val stored = try {
            JSONObject(raw).optString("file")
        } catch (_: Exception) {
            backupCorruptJson(Store.settings(ctx), PENDING_BOOK_KEY, raw)
            ""
        }
        if (stored == fileName) {
            Store.settings(ctx).edit().remove(PENDING_BOOK_KEY).commit()
        }
    }

    /** The user cancelled the folder choice: the copied file and its
     * pending record go together, leaving no orphan. */
    fun discardPendingBook(ctx: Context, pending: PendingPdf) {
        try {
            File(booksDir(ctx), pending.fileName).delete()
            File(booksDir(ctx), pending.fileName + ".part").delete()
        } catch (_: Exception) {
        }
        clearPendingBook(ctx, pending.fileName)
    }

    /** Deletes leftover ".part" files from a copy the process died in
     * the middle of. Never runs while a copy is in flight in this
     * process (rotation keeps the copy thread alive). */
    fun cleanupStaleParts(ctx: Context) {
        if (copying) return
        try {
            booksDir(ctx).listFiles()?.forEach { f ->
                if (f.name.endsWith(".part")) f.delete()
            }
        } catch (_: Exception) {
        }
    }

    /** All books, newest first. A corrupt entry list reads as empty.
     * Books saved before folders (with a category) land in "সব বই". */
    fun all(ctx: Context): List<PdfBook> {
        val out = ArrayList<PdfBook>()
        var raw: String? = null
        try {
            raw = Store.settings(ctx).getString(KEY, "[]")
            val arr = JSONArray(raw ?: "[]")
            var droppedEntry = false
            for (i in 0 until arr.length()) {
                // Build 176: one corrupt entry must not drop the rest
                try {
                val o = arr.getJSONObject(i)
                val book = PdfBook(
                    id = o.optString("id"),
                    title = o.optString("title"),
                    fileName = o.optString("file"),
                    folder = o.optString("folder").ifBlank { ALL_FOLDER },
                    addedAt = o.optLong("added", 0),
                    pageCount = o.optInt("pages", 0)
                )
                // Entries filtered out below (no id/file) would be
                // erased by the next save: keep the raw recoverable.
                if (book.id.isEmpty() || book.fileName.isEmpty()) droppedEntry = true
                out.add(book)
                } catch (_: Exception) { droppedEntry = true; continue }
            }
            if (droppedEntry) backupCorruptJson(Store.settings(ctx), KEY, raw)
        } catch (e: Exception) {
            // raw stays null when the stored value has the wrong type
            // (getString itself throws, previously escaping all()):
            // back up its string form instead of crashing/losing it.
            backupCorruptJson(Store.settings(ctx), KEY,
                raw ?: Store.settings(ctx).all[KEY]?.toString())
            Log.e(TAG, "pdf books load failed", e)
        }
        return out.filter { it.id.isNotEmpty() && it.fileName.isNotEmpty() }
            .sortedByDescending { it.addedAt }
    }

    private fun save(ctx: Context, list: List<PdfBook>): Boolean {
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
            // Build 225: commit, not apply - the list is tiny, and a
            // process death right after adding a book must not lose it.
            // Build 238: report commit failure instead of a
            // false "saved" toast in the UI.
            return Store.settings(ctx).edit()
                .putString(KEY, arr.toString()).commit()
        } catch (e: Exception) {
            Log.e(TAG, "pdf books save failed", e)
            return false
        }
    }

    /** Folders: "সব বই" first, then the user's folders in creation order. */
    fun folders(ctx: Context): List<String> {
        val out = ArrayList<String>()
        out.add(ALL_FOLDER)
        var raw: String? = null
        try {
            raw = Store.settings(ctx).getString(FOLDERS_KEY, "[]")
            val arr = JSONArray(raw ?: "[]")
            var droppedEntry = false
            for (i in 0 until arr.length()) {
                // A non-string/blank entry would be erased by the
                // next folder save; duplicates/"সব বই" are normal
                // normalization, not corruption.
                if (arr.opt(i) !is String) { droppedEntry = true; continue }
                val f = arr.optString(i).trim()
                if (f.isEmpty()) { droppedEntry = true; continue }
                if (f != ALL_FOLDER && f !in out) out.add(f)
            }
            if (droppedEntry) backupCorruptJson(Store.settings(ctx), FOLDERS_KEY, raw)
        } catch (e: Exception) {
            // Re-reading with getString here used to throw again on a
            // wrong-type value, crashing out of the catch block.
            backupCorruptJson(Store.settings(ctx), FOLDERS_KEY,
                raw ?: Store.settings(ctx).all[FOLDERS_KEY]?.toString())
            Log.e(TAG, "pdf folders load failed", e)
        }
        // Build 238: self-healing - a book whose folder name is
        // missing from the folder list (corrupt JSON, rename
        // interrupted) used to be invisible everywhere. Union
        // the books' folder names back into the list.
        try {
            for (b in all(ctx)) {
                val f = b.folder.trim()
                if (f.isNotEmpty() && f != ALL_FOLDER && f !in out) {
                    out.add(f)
                }
            }
        } catch (_: Exception) {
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
            return Store.settings(ctx).edit()
                .putString(FOLDERS_KEY, arr.toString()).commit()
        } catch (e: Exception) {
            Log.e(TAG, "pdf folder save failed", e)
            return false
        }
    }

    private fun saveFolders(ctx: Context, list: List<String>): Boolean {
        return try {
            val arr = JSONArray()
            for (f in list) if (f != ALL_FOLDER) arr.put(f)
            Store.settings(ctx).edit()
                .putString(FOLDERS_KEY, arr.toString()).commit()
        } catch (e: Exception) {
            Log.e(TAG, "pdf folders save failed", e)
            false
        }
    }

    /** Build 216 (audit C): rename a user folder; its books move with
     * it. False when blank/"সব বই"/already used, or renaming "সব বই". */
    fun renameFolder(ctx: Context, old: String, newName: String): Boolean {
        val n = newName.trim()
        if (old == ALL_FOLDER || n.isEmpty() || n == ALL_FOLDER) return false
        val list = folders(ctx)
        if (old !in list || (n != old && n in list)) return false
        if (n == old) return true
        val booksOk = save(ctx, all(ctx).map {
            if (it.folder == old) it.copy(folder = n) else it
        })
        val foldersOk = saveFolders(ctx, list.map { if (it == old) n else it })
        return booksOk && foldersOk
    }

    /** Build 216 (audit C): delete a user folder. With [deleteBooks]
     * its books (files + bookmarks + progress) go too; without it they
     * move to "সব বই". "সব বই" itself can never be deleted. */
    fun deleteFolder(ctx: Context, name: String, deleteBooks: Boolean): Boolean {
        if (name == ALL_FOLDER) return false
        val list = folders(ctx)
        if (name !in list) return false
        val inside = all(ctx).filter { it.folder == name }
        if (deleteBooks) {
            for (b in inside) remove(ctx, b.id)
        } else if (inside.isNotEmpty()) {
            save(ctx, all(ctx).map { if (it.folder == name) it.copy(folder = ALL_FOLDER) else it })
        }
        return saveFolders(ctx, list.filter { it != name })
    }

    /** Build 238: move one book to another folder (ALL_FOLDER =
     *  no folder). Bookmarks/progress are kept - only the folder
     *  name on the entry changes. */
    fun moveBook(ctx: Context, id: String, folder: String): Boolean {
        val list = all(ctx)
        if (list.none { it.id == id }) return false
        return save(ctx, list.map {
            if (it.id == id) {
                it.copy(folder = folder.ifBlank { ALL_FOLDER })
            } else it
        })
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

    /** Build 216 (audit C): drop a deleted book's bookmarks and
     * reading progress too, so they do not linger (or resurrect)
     * in the per-book JSON maps. */
    private fun clearBookData(ctx: Context, ids: Collection<String>) {
        if (ids.isEmpty()) return
        val prefs = Store.settings(ctx)
        for (key in listOf("pdf_bookmarks_v1", "pdf_lastpage_v1")) {
            try {
                val raw = prefs.getString(key, null) ?: continue
                val o = JSONObject(raw)
                var changed = false
                for (id in ids) if (o.has(id)) { o.remove(id); changed = true }
                if (changed) prefs.edit().putString(key, o.toString()).commit()
            } catch (_: Exception) {
                // Corrupt map: this path never overwrites it, but a
                // later bookmark/progress save would - back it up now.
                backupCorruptJson(prefs, key, prefs.all[key]?.toString())
            }
        }
    }

    /** Removes the entry, its file, bookmarks and progress. */
    fun remove(ctx: Context, id: String) {
        val list = all(ctx)
        val book = list.firstOrNull { it.id == id } ?: return
        try {
            File(booksDir(ctx), book.fileName).delete()
        } catch (_: Exception) {
        }
        clearBookData(ctx, listOf(id))
        save(ctx, list.filter { it.id != id })
    }

    /**
     * Page count of a PDF file, or 0 when it cannot be told. No renderer
     * is used: the page-tree root's /Count is the largest /Count value in
     * the file (every nested node's count is part of its parent's), so the
     * maximum over all "/Count N" occurrences is the total page count.
     * Only the first 256 KB are scanned — the page tree sits near the top.
     */
    /** Build 213 (audit B): drop library entries whose file is gone
     *  (dead entries used to sit in the list forever). Returns count.
     *  Build 225: never prune while a lock is running/armed or location
     *  protection is on - opening the library during a lock used to
     *  delete books and their bookmarks/progress through this path,
     *  bypassing the build-216 no-delete-during-lock guard. Pruning
     *  simply waits until the lock is over. */
    fun pruneMissing(ctx: Context): Int {
        if (Store.isActive(ctx) || Store.isLocProtecting(ctx)) return 0
        val list = all(ctx)
        val alive = list.filter { File(booksDir(ctx), it.fileName).exists() }
        val removed = list.size - alive.size
        if (removed > 0) {
            // build 216: pruned books lose bookmarks/progress too
            clearBookData(ctx, list.filter { it !in alive }.map { it.id })
            save(ctx, alive)
        }
        return removed
    }

    fun pageCountOf(file: File): Int {
        // Build 213: exact count from the renderer first; the /Count
        // scan below is only a fallback (it could over/under-count).
        try {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { r -> if (r.pageCount > 0) return r.pageCount }
            }
        } catch (e: Exception) {
            Log.e(TAG, "pdf renderer count failed, falling back", e)
        }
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
     * Build 225: one copy at a time (process-wide, so rotation cannot
     * start a second one); a failure persists its reason and clears the
     * pending URI, a success has already persisted the pending book
     * (see doCopyFromUri) - either way nothing is lost or orphaned if
     * the activity or process dies around the copy.
     */
    fun copyFromUri(ctx: Context, uri: Uri): PendingPdf? {
        synchronized(copyLock) {
            if (copying) return null
            // No copy is running in this process, so any .part file is
            // a leftover from a process death - remove it before the
            // (re-)copy starts, leaving no orphan behind.
            cleanupStaleParts(ctx)
            copying = true
        }
        try {
            val result = doCopyFromUri(ctx, uri)
            if (result == null) {
                Store.settings(ctx).edit()
                    .remove(PENDING_URI_KEY)
                    .putString(
                        COPY_ERROR_KEY,
                        lastCopyError ?: L.t(
                            "Could not add this PDF",
                            "এই পিডিএফটি যোগ করা যায়নি"
                        )
                    )
                    .commit()
            }
            // The book is copied (or refused): the persistable grant on
            // the source is no longer needed. Keep it only if the same
            // URI is the Home wallpaper.
            try {
                if (Wallpaper.uriString(ctx) != uri.toString()) {
                    ctx.contentResolver.releasePersistableUriPermission(
                        uri, Intent.FLAG_GRANT_READ_URI_PERMISSION
                    )
                }
            } catch (_: Exception) {
            }
            return result
        } finally {
            synchronized(copyLock) { copying = false }
        }
    }

    private fun doCopyFromUri(ctx: Context, uri: Uri): PendingPdf? {
        var outFile: File? = null
        lastCopyError = null
        return try {
            var name = "book.pdf"
            var declaredSize = -1L
            ctx.contentResolver.query(uri, null, null, null, null)?.use { cur ->
                val idx = cur.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val sizeIdx = cur.getColumnIndex(OpenableColumns.SIZE)
                if (cur.moveToFirst()) {
                    if (idx >= 0) cur.getString(idx)?.let { if (it.isNotBlank()) name = it }
                    if (sizeIdx >= 0 && !cur.isNull(sizeIdx)) declaredSize = cur.getLong(sizeIdx)
                }
            }
            // Build 213 (audit B): size limit with a clear reason.
            if (declaredSize > MAX_PDF_BYTES) {
                lastCopyError = L.t(
                    "This PDF is over 200 MB — too large to add",
                    "এই PDF ২০০ MB-এর বেশি — যোগ করার জন্য খুব বড়"
                )
                return null
            }
            val title = name.removeSuffix(".pdf").removeSuffix(".PDF").ifBlank { "বই" }
            val fileName = UUID.randomUUID().toString() + ".pdf"
            // Build 225: copy into a ".part" file first. A process
            // death mid-copy leaves only a .part, which the next copy
            // (resumed from the persisted URI) cleans up - never a
            // half-written ".pdf" with no library entry.
            val out = File(booksDir(ctx), fileName + ".part")
            outFile = out
            val input = ctx.contentResolver.openInputStream(uri)
            if (input == null) {
                out.delete()
                lastCopyError = L.t("Could not read this file", "এই ফাইলটা পড়া যায়নি")
                return null
            }
            // capped copy: never fill the phone with an endless stream
            var copied = 0L
            var tooBig = false
            input.use { inp ->
                FileOutputStream(out).use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf)
                        if (n < 0) break
                        copied += n
                        if (copied > MAX_PDF_BYTES) { tooBig = true; break }
                        o.write(buf, 0, n)
                    }
                }
            }
            if (tooBig) {
                out.delete()
                lastCopyError = L.t(
                    "This PDF is over 200 MB — too large to add",
                    "এই PDF ২০০ MB-এর বেশি — যোগ করার জন্য খুব বড়"
                )
                return null
            }
            // A real PDF starts with "%PDF" — that is the validity check
            // now (the page count is only a display number and may be
            // unknown for some files, so it never rejects a book).
            val head = ByteArray(5)
            val read = FileInputStream(out).use { it.read(head) }
            if (read < 4 || String(head, 0, 4, Charsets.ISO_8859_1) != "%PDF") {
                out.delete()
                lastCopyError = L.t("This is not a PDF file", "এটা PDF ফাইল নয়")
                return null
            }
            // Build 213 (audit B): a corrupt or password-locked PDF is
            // refused now with a reason, instead of becoming a dead
            // library entry that never opens.
            val pages = try {
                ParcelFileDescriptor.open(out, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                    PdfRenderer(pfd).use { r -> r.pageCount }
                }
            } catch (e: Exception) {
                Log.e(TAG, "pdf validation failed", e)
                out.delete()
                lastCopyError = L.t(
                    "This PDF cannot be opened — it may be damaged or password-locked",
                    "এই PDF খোলা যাচ্ছে না — নষ্ট বা পাসওয়ার্ড-দেওয়া হতে পারে"
                )
                return null
            }
            if (pages <= 0) {
                out.delete()
                lastCopyError = L.t(
                    "This PDF cannot be opened — it may be damaged or password-locked",
                    "এই PDF খোলা যাচ্ছে না — নষ্ট বা পাসওয়ার্ড-দেওয়া হতে পারে"
                )
                return null
            }
            // Build 225: persist the pending book BEFORE renaming the
            // .part into place. If the process dies in between,
            // pendingBook() finishes the rename on the next start; if
            // it dies after, the folder dialog is simply shown again.
            val pending = PendingPdf(title, fileName, pages)
            savePendingBook(ctx, pending)
            val finalFile = File(booksDir(ctx), fileName)
            if (!out.renameTo(finalFile)) {
                out.delete()
                clearPendingBook(ctx, fileName)
                lastCopyError = L.t("Could not add this PDF", "এই পিডিএফটি যোগ করা যায়নি")
                return null
            }
            outFile = null
            pending
        } catch (e: Exception) {
            Log.e(TAG, "pdf copy failed", e)
            try { outFile?.delete() } catch (_: Exception) { }
            null
        }
    }
}

// Build 238: folder the add flow was started from (preselected
// in the choice dialog) and folder to open after a book is added.
private var pdfPreferredFolder: String? = null
private var pdfOpenFolderRequest: String? = null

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
        // Build 238: after adding, open the folder the book went to.
        pdfOpenFolderRequest?.let {
            openFolder = it
            pdfOpenFolderRequest = null
        }
        col.removeAllViews()
        // Build 213 (audit B): dead entries (file gone) are pruned.
        val pruned = PdfBooks.pruneMissing(this)
        if (pruned > 0) {
            toast(
                L.t(
                    "$pruned missing book(s) removed from the list",
                    "খুঁজে না পাওয়া " + L.num(pruned.toString()) + "টি বই তালিকা থেকে সরানো হয়েছে"
                )
            )
        }
        val books = PdfBooks.all(this)
        val folder = openFolder
        if (folder == null) {
            col.addView(buildPdfLibraryHome(books) { name ->
                openFolder = name
                rebuild()
            }, lp(MATCH, WRAP))
        } else {
            // Build 238: "সব বই" is a true all-books view now -
            // foldered books no longer vanish from it. (Books
            // with no folder still store ALL_FOLDER as before.)
            val shown = if (folder == PdfBooks.ALL_FOLDER) books
                else books.filter { it.folder == folder }
            col.addView(
                buildPdfFolderView(folder, shown) {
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
private fun MainActivity.buildPdfAddButton(
    preferredFolder: String? = null
): View {
    val addBtn = primaryBtn(L.t("Add book", "PDF যোগ করো"))
    addBtn.setOnClickListener {
        pdfPreferredFolder = preferredFolder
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

/** Build 216 (audit C): while a lock is protecting, books and folders
 * cannot be deleted or renamed. True (with a toast) when blocked.
 * Checked at tap time and again at confirm time. */
private fun MainActivity.pdfChangeBlocked(): Boolean {
    if (Store.isSessionProtecting(this) || Store.isLocProtecting(this)) {
        toast(
            L.t(
                "Books and folders cannot be deleted or renamed during a lock",
                "লক চলাকালীন বই বা ফোল্ডার মোছা বা নাম বদলানো যাবে না"
            )
        )
        return true
    }
    return false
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
    val allFolders = PdfBooks.folders(this)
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
        // Build 225: do not return here when the user has made folders.
        // An empty folder (no books anywhere yet) used to be invisible,
        // so it could not be opened, renamed or deleted. It now lists
        // below with its count of 0 and its rename/delete menu. With no
        // user folder at all, the old plain empty screen stays.
        if (allFolders.size <= 1) return c
    }
    for (folder in allFolders) {
        val count = if (folder == PdfBooks.ALL_FOLDER) books.size
            else books.count { it.folder == folder }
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
        if (folder != PdfBooks.ALL_FOLDER) {
            // build 216: rename/delete this folder
            val opts = tv("⋮", 20f, C.muted, 1)
            opts.setPadding(dp(10), dp(6), dp(10), dp(6))
            opts.setOnClickListener { showPdfFolderOptions(folder, count) }
            r.addView(opts, lp(WRAP, WRAP))
        }
        r.addView(tv("›", 20f, C.mint, 1), lp(WRAP, WRAP))
        r.pressFeedback()
        r.setOnClickListener { onOpenFolder(folder) }
        if (folder != PdfBooks.ALL_FOLDER) {
            r.setOnLongClickListener { showPdfFolderOptions(folder, count); true }
        }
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
    c.addView(buildPdfAddButton(folder), lp(MATCH, dp(48), t = dp(8)))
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
    // Build 238: ⋮ menu - move to another folder, or delete.
    // (Before, a book in the wrong folder could only be deleted
    // and re-added, losing bookmarks/progress.)
    val opts = tv("⋮", 20f, C.muted, 1)
    opts.setPadding(dp(10), dp(6), dp(10), dp(6))
    opts.setOnClickListener { showPdfBookOptions(book) }
    r.addView(opts)
    r.pressFeedback()
    r.setOnClickListener { openPdfReader(book) }
    r.setOnLongClickListener { showPdfBookOptions(book); true }
    return r
}

/** Build 238: move/delete options for one book. */
private fun MainActivity.showPdfBookOptions(book: PdfBook) {
    if (pdfChangeBlocked()) return
    val items: Array<CharSequence> = arrayOf(
        L.t("Move to folder", "ফোল্ডারে সরাও"),
        L.t("Delete book", "বই মুছো")
    )
    dlg().setTitle(book.title)
        .setItems(items) { _, which ->
            if (pdfChangeBlocked()) return@setItems
            if (which == 0) {
                showPdfMoveBookDialog(book)
            } else {
                dlg().setTitle(book.title)
                    .setMessage(L.t("Delete this book?", "এই বইটি মুছবেন?"))
                    .setPositiveButton(L.t("Delete", "মুছুন")) { _, _ ->
                        if (pdfChangeBlocked()) {
                            return@setPositiveButton
                        }
                        PdfBooks.remove(this, book.id)
                        toast(L.t("Book deleted", "বইটি মোছা হয়েছে"))
                        pdfLibraryRefresh?.invoke()
                    }
                    .setNegativeButton(L.t("Cancel", "বাতিল"), null)
                    .show()
            }
        }
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        .show()
}

/** Build 238: pick the destination folder for [book]. */
private fun MainActivity.showPdfMoveBookDialog(book: PdfBook) {
    val folders = PdfBooks.folders(this)
    val items: Array<CharSequence> = folders.map {
        (if (it == book.folder) "✓ " else "") + it
    }.map { it as CharSequence }.toTypedArray()
    dlg().setTitle(L.t("Move to folder", "ফোল্ডারে সরাও"))
        .setItems(items) { _, which ->
            if (pdfChangeBlocked()) return@setItems
            val dest = folders[which]
            if (dest == book.folder) return@setItems
            if (PdfBooks.moveBook(this, book.id, dest)) {
                toast(L.t(
                    "Book moved to $dest",
                    "বইটি \"$dest\"-তে সরানো হয়েছে"))
                pdfOpenFolderRequest = dest
            } else {
                toast(L.t(
                    "Could not move the book - try again",
                    "বইটি সরানো যায়নি — আবার চেষ্টা করুন"))
            }
            pdfLibraryRefresh?.invoke()
        }
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        .show()
}

/** Build 216 (audit C): rename or delete one user folder. */
private fun MainActivity.showPdfFolderOptions(folder: String, count: Int) {
    if (pdfChangeBlocked()) return
    val items: Array<CharSequence> = arrayOf(
        L.t("Rename folder", "ফোল্ডারের নাম বদলাও"),
        L.t("Delete folder", "ফোল্ডার মুছো")
    )
    dlg().setTitle(folder)
        .setItems(items) { _, which ->
            if (pdfChangeBlocked()) return@setItems
            if (which == 0) showPdfRenameFolderDialog(folder)
            else showPdfDeleteFolderDialog(folder, count)
        }
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        .show()
}

private fun MainActivity.showPdfRenameFolderDialog(folder: String) {
    val et = edit(L.t("Folder name", "ফোল্ডারের নাম"), false)
    et.setText(folder)
    et.setSelection(folder.length)
    et.gravity = Gravity.START or Gravity.CENTER_VERTICAL
    val wrap = LinearLayout(this)
    wrap.setPadding(dp(20), dp(8), dp(20), dp(8))
    wrap.addView(et, lp(MATCH, WRAP))
    val d = dlg().setTitle(L.t("Rename folder", "ফোল্ডারের নাম বদলাও"))
        .setView(wrap)
        .setPositiveButton(L.t("Save", "সংরক্ষণ"), null)
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        .show()
    d.positiveButton()?.setOnClickListener {
        if (pdfChangeBlocked()) { d.dismiss(); return@setOnClickListener }
        val name = et.text.toString().trim()
        when {
            name.isEmpty() ->
                et.error = L.t("Write a folder name first", "আগে ফোল্ডারের নাম লিখুন")
            PdfBooks.renameFolder(this, folder, name) -> {
                toast(L.t("Folder renamed", "ফোল্ডারের নাম বদলানো হয়েছে"))
                d.dismiss()
                pdfLibraryRefresh?.invoke()
            }
            else ->
                et.error = L.t("A folder with this name already exists", "এই নামে ফোল্ডার আছেই")
        }
    }
}

private fun MainActivity.showPdfDeleteFolderDialog(folder: String, count: Int) {
    val msg = if (count > 0) {
        L.t(
            "This folder has $count book(s). Delete the folder with its books, or move the books to \"সব বই\" and delete only the folder?",
            "এই ফোল্ডারে " + L.num(count.toString()) + "টি বই আছে। ফোল্ডারসহ বইগুলোও মুছবেন, নাকি বইগুলো \"সব বই\"-তে সরিয়ে শুধু ফোল্ডার মুছবেন?"
        )
    } else {
        L.t("Delete this empty folder?", "এই খালি ফোল্ডারটি মুছবেন?")
    }
    val b = dlg().setTitle(folder)
        .setMessage(msg)
        .setPositiveButton(
            if (count > 0) L.t("Delete folder + books", "ফোল্ডার + বই মুছুন")
            else L.t("Delete folder", "ফোল্ডার মুছুন")
        ) { _, _ ->
            if (pdfChangeBlocked()) return@setPositiveButton
            if (PdfBooks.deleteFolder(this, folder, deleteBooks = true)) {
                toast(L.t("Folder deleted", "ফোল্ডার মোছা হয়েছে"))
                pdfLibraryRefresh?.invoke()
            }
        }
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
    if (count > 0) {
        b.setNeutralButton(L.t("Move books, delete folder", "বই সরিয়ে ফোল্ডার মুছুন")) { _, _ ->
            if (pdfChangeBlocked()) return@setNeutralButton
            if (PdfBooks.deleteFolder(this, folder, deleteBooks = false)) {
                toast(L.t("Folder deleted, books moved to সব বই", "ফোল্ডার মোছা হয়েছে, বই \"সব বই\"-তে সরানো হয়েছে"))
                pdfLibraryRefresh?.invoke()
            }
        }
    }
    b.show()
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
        .show()
    // invalid name keeps the dialog (and any pending book) for retry
    d.positiveButton()?.setOnClickListener {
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
    // Build 238: the folder the add started from comes first.
    val pref = pdfPreferredFolder
    val folders = PdfBooks.folders(this).let { list ->
        if (pref != null && pref in list) {
            listOf(pref) + list.filter { it != pref }
        } else list
    }
    // NB: setItems needs Array<CharSequence> — a plain toTypedArray() gives
    // Array<String>, which Kotlin will not pass (arrays are invariant).
    val items: Array<CharSequence> = (folders + L.t("New folder…", "নতুন ফোল্ডার…"))
        .map { it as CharSequence }.toTypedArray()
    var chosen = false
    fun deletePending() {
        // Build 225: a dismiss caused by rotation/recreation is not a
        // cancel - the pending book stays persisted and the new
        // activity instance shows this dialog again. Only a real
        // cancel (activity alive, not changing configuration) deletes
        // the copied file, together with its pending record.
        if (isChangingConfigurations || isDestroyed) return
        PdfBooks.discardPendingBook(this, pending)
    }
    pdfPendingDialogOpen = true
    dlg().setTitle(L.t("Choose a folder", "ফোল্ডার বাছুন"))
        .setItems(items) { _, which ->
            chosen = true
            if (which == folders.size) {
                showPdfNewFolderDialog(
                    onCreated = { name -> finishAddBook(pending, name) },
                    // Build 238: Cancel returns to the folder
                    // choice instead of discarding the book.
                    onCancel = { showPdfFolderDialog(pending) }
                )
            } else {
                finishAddBook(pending, folders[which])
            }
        }
        .setNegativeButton(L.t("Cancel", "বাতিল"), null)
        // Back/dismiss without choosing also deletes the copied file
        // (but not on rotation - see deletePending above).
        .setOnDismissListener {
            pdfPendingDialogOpen = false
            if (!chosen) deletePending()
        }
        .show()
}

private fun MainActivity.finishAddBook(pending: PendingPdf, folder: String) {
    // Build 225: never add the same copied file twice (the dialog can
    // be shown again after rotation/process death), and clear the
    // pending record once the book is safely in the library.
    if (PdfBooks.all(this).none { it.fileName == pending.fileName }) {
        PdfBooks.add(this, pending.title, pending.fileName, folder, pending.pageCount)
    }
    if (PdfBooks.all(this).none { it.fileName == pending.fileName }) {
        // Build 238: save failed - say so, keep the pending
        // book so the choice dialog can retry.
        toast(L.t(
            "Could not add this PDF - try again",
            "এই পিডিএফটি যোগ করা যায়নি — আবার চেষ্টা করুন"))
        return
    }
    PdfBooks.clearPendingBook(this, pending.fileName)
    pdfPreferredFolder = null
    // Build 238: land in the folder the book went into, so it
    // is visible at once instead of "added but nowhere to see".
    pdfOpenFolderRequest = folder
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
                if (pdfChangeBlocked()) return@setPositiveButton // build 216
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
    } catch (e: OutOfMemoryError) {
        Log.e(TAG, "pdf reader OOM", e)
        toast(L.t("Not enough memory to open this PDF", "মেমরি কম থাকায় এই পিডিএফটি খোলা যায়নি"))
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
    // Build 244: the page bitmap is ALWAYS drawn in its natural colours.
    // Night theme used to invert the whole page, which turned photos
    // washed blue/cyan (user screenshot). Theme now changes only the
    // background around the page plus a mild dim overlay in night mode.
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
        override fun onScaleBegin(det: ScaleGestureDetector): Boolean = true

        override fun onScale(det: ScaleGestureDetector): Boolean {
            // Float zoom: slow pinch increments accumulate here instead
            // of being truncated to whole percents on every event.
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
        // A second finger mid-drag must reach the scale detector:
        // feed it first, stop any parent stealing the stream, and
        // cancel the pan/tap detector so it cannot fight the pinch
        // or fire a tap/fling when the fingers lift.
        if (ev.pointerCount > 1) parent?.requestDisallowInterceptTouchEvent(true)
        scaler.onTouchEvent(ev)
        if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN) {
            val cancel = MotionEvent.obtain(ev)
            cancel.action = MotionEvent.ACTION_CANCEL
            gesture.onTouchEvent(cancel)
            cancel.recycle()
        } else if (ev.pointerCount == 1) {
            gesture.onTouchEvent(ev)
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val b = bitmap
        if (b != null && !b.isRecycled) {
            val s = width.toFloat() / b.width * zoom
            matrix.reset()
            matrix.setScale(s, s)
            matrix.postTranslate(offsetX(), offsetY())
            canvas.drawBitmap(b, matrix, bmpPaint)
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
    companion object {
        private var currentReader: java.lang.ref.WeakReference<Dialog>? = null
    }
    private val uiHandler = Handler(Looper.getMainLooper())
    private val screenW = act.resources.displayMetrics.widthPixels
    private val prefs = Store.settings(act)

    private var pfd: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var pageCount = 0
    @Volatile private var pageIndex = 0
    @Volatile private var closed = false

    @Volatile private var zoomPct = prefs.getInt("pdf_zoom_v1", 100).coerceIn(100, 300)
    // Float zoom percent: pinch scale factors multiply this, so a slow
    // pinch (factor ~1.004/event) accumulates instead of truncating
    // back to the same whole percent on every event. zoomPct is its
    // rounded whole-percent view; setZoomPct() keeps the two in sync
    // whenever zoom is set from buttons/slider instead of a pinch.
    private var zoomFloat = zoomPct.toFloat()
    private var bright = prefs.getInt("pdf_bright_v1", 0).coerceIn(0, 70)
    private var theme = prefs.getString("pdf_theme", "white") ?: "white"
    private var autoTurnSec = prefs.getInt("pdf_autoturn_v1", 0)
    // Build 244 auto-scroll: 0=off, 1=slow, 2=medium, 3=fast. Saved in
    // pdf_autoscroll_v1, so speed (and on/off) is remembered next open.
    private var autoScrollSpeed = prefs.getInt("pdf_autoscroll_v1", 0).coerceIn(0, 3)
    private var autoScrollDriving = false
    private var autoScrollFrac = 0f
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
    @Volatile private var scrollFirstVisible = 0
    @Volatile private var scrollLastVisible = 0
    // Scroll renders use their own generation: page-mode renders bump the
    // shared `generation` per call, which would discard in-flight scroll
    // renders during a fast fling. A scroll render is only stale when the
    // mode changes or the zoom changes (both bump scrollGen).
    @Volatile private var scrollGen = 0
    // True while an auto-turn smooth scroll is running, so its own
    // onScrolled events do not reset the auto-turn timer. Cleared on
    // scroll-state IDLE (finished) or DRAGGING (user grabbed the list),
    // with a timed fallback in goToPage if no scroll ever starts.
    private var autoScrolling = false
    // One-shot after-layout anchor restore (see restoreScrollAnchor).
    private var scrollLayoutGen = 0
    private var scrollLayoutListener: ViewTreeObserver.OnGlobalLayoutListener? = null

    /** Where the scroll list was: first visible page, how far the
     * viewport top sits into that page (fraction of its height), the
     * page's own height/width aspect, and the horizontal pan. Captured
     * before a zoom/notify and restored after, so the reader stays at
     * the same point in the same page. */
    private class ScrollAnchor(
        val pos: Int, val fraction: Float, val aspect: Float, val hsvX: Int
    )

    private val lastPage = loadIntMap("pdf_lastpage_v1")
    private val bookmarks = loadBookmarks()

    private val cache = HashMap<Int, Bitmap>()
    // Per-page aspect surviving cache eviction (mixed-size PDFs):
    // scroll item heights/anchors must not fall back to page 0 aspect.
    private val pageAspects = HashMap<Int, Float>()
    // Guards every cache read/write (UI thread puts/evicts, background
    // render threads probe containsKey). Lock order: cacheLock is a
    // leaf — never acquire renderLock (or start a render) while holding
    // it, and renderBitmap/cleanup never take cacheLock while holding
    // renderLock, so the two cannot deadlock.
    private val cacheLock = Any()
    // Replaced/cleared bitmaps that were still on screen when they left
    // the cache: recycling is deferred until they are no longer shown
    // (flushed from cachePut/scroll), never done while displayed.
    // Guarded by cacheLock; entries are (page, bitmap).
    private val pendingRecycle = ArrayList<Pair<Int, Bitmap>>()
    private val renderLock = Any()
    @Volatile private var generation = 0
    // Build 234 (item 23): one render thread + in-flight dedup. Fast
    // flings used to spawn hundreds of threads queued on renderLock,
    // each rendering an obsolete 32MB page; Thread.start() OOM on
    // the UI thread crashed outright.
    private val renderExec = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "pdf-render").apply { isDaemon = true }
    }
    private val inFlight = java.util.Collections.synchronizedSet(HashSet<String>())
    private fun submitRender(key: String, task: () -> Unit) {
        if (closed || !inFlight.add(key)) return
        try {
            renderExec.execute {
                try { if (!closed) task() } finally { inFlight.remove(key) }
            }
        } catch (_: OutOfMemoryError) {
            inFlight.remove(key)
        } catch (_: Exception) {
            inFlight.remove(key)
        }
    }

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
    private val autoScrollChips = ArrayList<TextView>()
    private var sheetWrap: ScrollView? = null
    private val focusChips = ArrayList<TextView>()
    private val modeChips = ArrayList<TextView>()

    private var barsVisible = true
    private var sheetOpen = false

    // ---------- prefs: per-book JSON maps ----------

    private fun loadIntMap(key: String): MutableMap<String, Int> {
        val m = HashMap<String, Int>()
        var raw: String? = null
        try {
            raw = prefs.getString(key, "{}")
            val o = JSONObject(raw ?: "{}")
            val keys = o.keys()
            var droppedEntry = false
            while (keys.hasNext()) {
                val k = keys.next()
                // optInt silently turned a corrupt value into 0,
                // which the next saveIntMap then made permanent.
                try { m[k] = o.getInt(k) } catch (_: Exception) { droppedEntry = true }
            }
            if (droppedEntry) backupCorruptJson(prefs, key, raw)
        } catch (_: Exception) {
            // Re-reading with getString here used to throw again on a
            // wrong-type value, crashing out of the catch block.
            backupCorruptJson(prefs, key, raw ?: prefs.all[key]?.toString())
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
        var raw: String? = null
        try {
            raw = prefs.getString("pdf_bookmarks_v1", "{}")
            val o = JSONObject(raw ?: "{}")
            val keys = o.keys()
            var droppedEntry = false
            while (keys.hasNext()) {
                val k = keys.next()
                val set = HashSet<Int>()
                // A non-array value (or non-number page, which optInt
                // turned into page 0) would be erased/rewritten by
                // the next saveBookmarks: flag it for backup.
                val arr = o.optJSONArray(k)
                if (arr == null) { droppedEntry = true; continue }
                for (i in 0 until arr.length()) {
                    try { set.add(arr.getInt(i)) } catch (_: Exception) { droppedEntry = true }
                }
                m[k] = set
            }
            if (droppedEntry) backupCorruptJson(prefs, "pdf_bookmarks_v1", raw)
        } catch (_: Exception) {
            // Re-reading with getString here used to throw again on a
            // wrong-type value, crashing out of the catch block.
            backupCorruptJson(prefs, "pdf_bookmarks_v1",
                raw ?: prefs.all["pdf_bookmarks_v1"]?.toString())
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

    private fun recycleQuietly(b: Bitmap) {
        try {
            if (!b.isRecycled) b.recycle()
        } catch (_: Exception) {
        }
    }

    /** Pages whose bitmap is on screen right now and must never be
     * recycled: page mode the current page; scroll mode the visible
     * range (the layout manager's actual range unioned with the last
     * listener range, plus the current page, so a stale range during
     * a jump/zoom can never expose a shown page to eviction).
     * UI thread only (layout manager state). */
    private fun displayedPages(): Set<Int> {
        if (readMode != "scroll" || scrollLm == null) return setOf(pageIndex)
        val out = HashSet<Int>()
        val lo = minOf(scrollFirstVisible, scrollLastVisible)
        val hi = maxOf(scrollFirstVisible, scrollLastVisible)
        for (pg in lo..hi) out.add(pg)
        val lm = scrollLm
        if (lm != null) {
            val first = lm.findFirstVisibleItemPosition()
            val last = lm.findLastVisibleItemPosition()
            if (first != RecyclerView.NO_POSITION) {
                for (pg in first..last.coerceAtLeast(first)) out.add(pg)
            }
        }
        out.add(pageIndex)
        return out
    }

    /** True while [b] is the bitmap actually shown for [page]: held by
     * the page view, held by that page's scroll holder, or still the
     * cached bitmap of a displayed page. Caller holds cacheLock. */
    private fun isBitmapShown(page: Int, b: Bitmap, displayed: Set<Int>): Boolean {
        if (pageView.bitmap === b) return true
        val holder = scrollRv?.findViewHolderForAdapterPosition(page)
            as? PdfScrollAdapter.Holder
        if (holder?.pv?.bitmap === b) return true
        return page in displayed && cache[page] === b
    }

    /** Recycle deferred bitmaps that are no longer shown. Caller holds
     * cacheLock; UI thread only (holder/page-view identity checks). */
    private fun flushPendingRecycleLocked() {
        if (pendingRecycle.isEmpty()) return
        val displayed = displayedPages()
        val it = pendingRecycle.iterator()
        while (it.hasNext()) {
            val (page, b) = it.next()
            if (!isBitmapShown(page, b, displayed)) {
                recycleQuietly(b)
                it.remove()
            }
        }
    }

    private fun flushPendingRecycle() {
        synchronized(cacheLock) { flushPendingRecycleLocked() }
    }

    private fun cacheGet(i: Int): Bitmap? = synchronized(cacheLock) { cache[i] }

    private fun cacheContains(i: Int): Boolean =
        synchronized(cacheLock) { cache.containsKey(i) }

    /** UI thread only. Eviction (size cap and keep-set) never removes
     * or recycles a displayed page; if the displayed pages alone bust
     * the cap, the cap stays exceeded until they scroll away. An old
     * bitmap replaced for a displayed page is deferred to
     * pendingRecycle, not recycled while shown. */
    private fun cachePut(i: Int, b: Bitmap) {
        if (b.width > 0) pageAspects[i] = b.height.toFloat() / b.width
        synchronized(cacheLock) {
            flushPendingRecycleLocked()
            val displayed = displayedPages()
            val old = cache.put(i, b)
            if (old != null && old !== b) {
                if (i in displayed || old === pageView.bitmap) {
                    pendingRecycle.add(i to old)
                } else {
                    recycleQuietly(old)
                }
            }
            // total cache cap ~32MB (build 198, audit A11: was 48MB,
            // too much beside a 32MB page on low-RAM phones): evict
            // farthest-from-current first, but never a page on screen
            fun bytes(b: Bitmap) = if (b.isRecycled) 0L else b.width.toLong() * b.height * 4
            var total = cache.values.sumOf { bytes(it) } + pendingRecycle.sumOf { bytes(it.second) }
            if (total > 32_000_000L) {
                val sorted = cache.entries.sortedByDescending { kotlin.math.abs(it.key - pageIndex) }
                for (e in sorted) {
                    if (total <= 32_000_000L) break
                    if (e.key == i || e.key in displayed) continue
                    if (isBitmapShown(e.key, e.value, displayed)) continue
                    total -= bytes(e.value)
                    recycleQuietly(e.value)
                    cache.remove(e.key)
                }
            }
            val keep = cacheKeepSet()
            val it = cache.entries.iterator()
            while (it.hasNext()) {
                val e = it.next()
                if (e.key !in keep && e.key !in displayed &&
                    !isBitmapShown(e.key, e.value, displayed)
                ) {
                    recycleQuietly(e.value)
                    it.remove()
                }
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
            pv.setNight(false) // build 244: natural colours
            pv.pageNumText = L.num((pos + 1).toString())
            // Item height follows the zoom (set here, not only at create,
            // so a zoom change re-lays-out the visible items on rebind).
            pv.layoutParams = RecyclerView.LayoutParams(pageItemWidth(), pageItemHeight(pos)).apply {
                bottomMargin = act.dp(12)
            }
            val cached = cacheGet(pos)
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
        val b = cacheGet(pos)
        val aspect = if (b != null && !b.isRecycled && b.width > 0) {
            (b.height.toFloat() / b.width).also { pageAspects[pos] = it }
        } else pageAspects[pos] ?: pageAspect
        return (screenW * aspect.coerceIn(0.05f, 20f) * zoomPct / 100f).toInt().coerceIn(1, screenW * 60)
    }

    /** Renders one scroll page lazily on a background thread. The bitmap
     * is only shown when this position is still bound when the render
     * lands; a render that lands after a mode switch or a zoom change is
     * recycled, never shown. */
    private fun renderScrollPage(pos: Int) {
        if (pos !in 0 until pageCount) return
        val gen = scrollGen
        val z = zoomPct
        submitRender("s:$pos:$gen:$z") {
            if (closed || gen != scrollGen || z != zoomPct || cacheContains(pos)) return@submitRender
            if (pos < scrollFirstVisible - 2 || pos > scrollLastVisible + 2) return@submitRender
            val bmp = renderBitmap(pos) ?: return@submitRender
            uiHandler.post {
                if (closed || gen != scrollGen || z != zoomPct) {
                    try {
                        bmp.recycle()
                    } catch (_: Exception) {
                    }
                    return@post
                }
                // Set the holder first, then cache: cachePut defers
                // recycling the previous bitmap for this displayed page
                // until nothing shows it — a recycled bitmap can never
                // be left on screen.
                val holder = scrollRv?.findViewHolderForAdapterPosition(pos)
                    as? PdfScrollAdapter.Holder
                holder?.pv?.setPageBitmap(bmp, 1f, false)
                cachePut(pos, bmp)
                flushPendingRecycle()
            }
        }
    }

    /** Prefetch the pages just outside the visible scroll window. */
    private fun prefetchScroll() {
        for (n in listOf(scrollFirstVisible - 1, scrollLastVisible + 1)) {
            if (n !in 0 until pageCount || cacheContains(n)) continue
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
            // Manual scroll resets the auto-turn timer; auto-turn's
            // own smooth scroll must not reset itself. Build 244:
            // auto-scroll's own movement resets nothing either.
            if (dy != 0 && !autoScrolling && !autoScrollDriving) scheduleAutoTurn()
            if (!autoScrollDriving) scheduleHide()
            flushPendingRecycle()
        }

        override fun onScrollStateChanged(rv: RecyclerView, newState: Int) {
            // IDLE: auto scroll finished. DRAGGING: user grabbed the
            // list mid-auto-scroll, so later movement is manual again.
            if (newState == RecyclerView.SCROLL_STATE_IDLE ||
                newState == RecyclerView.SCROLL_STATE_DRAGGING
            ) {
                autoScrolling = false
            }
            // Build 244: user grabbed the list — pause auto-scroll,
            // resume a few seconds after they let go.
            if (newState == RecyclerView.SCROLL_STATE_DRAGGING) pauseAutoScroll()
        }
    }

    /** Capture the scroll anchor BEFORE a zoom change / notify: first
     * visible page plus how far into it the viewport top sits, as a
     * fraction of the item's current (old-zoom) height. The fraction
     * and the item's own aspect survive the zoom, so the same point
     * of the page can be put back at the new height even though the
     * cache (and its per-page aspects) is dropped. */
    private fun captureScrollAnchor(): ScrollAnchor {
        val lm = scrollLm
        val first = lm?.findFirstVisibleItemPosition() ?: RecyclerView.NO_POSITION
        val pos = if (first == RecyclerView.NO_POSITION) pageIndex else first
        val child = lm?.findViewByPosition(pos)
        val fraction = (if (child != null && child.height > 0) {
            (-child.top).toFloat() / child.height
        } else {
            0f
        }).coerceIn(-1f, 1f)
        val aspect = pageAspects[pos] ?: if (child != null && child.width > 0 && child.height > 0) {
            child.height.toFloat() / child.width
        } else {
            pageAspect
        }
        return ScrollAnchor(pos, fraction, aspect, scrollHsv?.scrollX ?: 0)
    }

    /** Restore [anchor] around/after a notifyDataSetChanged: applied
     * at once (layout manager pending position), then again after the
     * next layout at the new width — a plain post{} can run before
     * layout, when the horizontal centre would clamp to the old
     * content width. [centre] centres the zoomed page horizontally
     * after layout; otherwise the previous pan is restored. */
    private fun restoreScrollAnchor(anchor: ScrollAnchor, centre: Boolean) {
        val rv = scrollRv ?: return
        val lm = scrollLm ?: return
        fun apply() {
            val newH = pageItemWidth() * anchor.aspect
            val offsetPx = -(anchor.fraction * newH).toInt()
            lm.scrollToPositionWithOffset(anchor.pos, offsetPx)
            scrollFirstVisible = anchor.pos
            if (scrollLastVisible < anchor.pos) scrollLastVisible = anchor.pos
            val hsv = scrollHsv
            if (hsv != null) {
                val maxX = (rv.width - hsv.width).coerceAtLeast(0)
                hsv.scrollTo(if (centre) maxX / 2 else anchor.hsvX.coerceIn(0, maxX), 0)
            }
        }
        apply()
        val gen = ++scrollLayoutGen
        scrollLayoutListener?.let { old ->
            try {
                rv.viewTreeObserver.takeIf { it.isAlive }
                    ?.removeOnGlobalLayoutListener(old)
            } catch (_: Exception) {
            }
        }
        var settled = false
        lateinit var listener: ViewTreeObserver.OnGlobalLayoutListener
        fun settle() {
            if (settled || gen != scrollLayoutGen) return
            settled = true
            apply()
            try {
                rv.viewTreeObserver.takeIf { it.isAlive }
                    ?.removeOnGlobalLayoutListener(listener)
            } catch (_: Exception) {
            }
            if (scrollLayoutListener === listener) scrollLayoutListener = null
        }
        listener = object : ViewTreeObserver.OnGlobalLayoutListener {
            override fun onGlobalLayout() {
                if (gen != scrollLayoutGen) {
                    try {
                        rv.viewTreeObserver.takeIf { it.isAlive }
                            ?.removeOnGlobalLayoutListener(this)
                    } catch (_: Exception) {
                    }
                    return
                }
                // Wait until the list has actually been laid out at
                // the new zoom width before centring on it.
                if (rv.width > 0 && rv.width != pageItemWidth()) return
                settle()
            }
        }
        scrollLayoutListener = listener
        rv.viewTreeObserver.addOnGlobalLayoutListener(listener)
        // Fallbacks if no layout change follows (same width): post runs
        // after the pending layout in that case; the delayed one only
        // fires if the width never matched (e.g. capped by parent).
        rv.post { if (rv.width == pageItemWidth()) settle() }
        // Bounded retry until laid out at the new width; never settle
        // (centre) on a wrong width. After ~2 s give up centring —
        // the vertical anchor from apply() already stands.
        var tries = 0
        lateinit var retry: Runnable
        retry = Runnable {
            if (settled || gen != scrollLayoutGen) return@Runnable
            if (rv.width == pageItemWidth()) settle()
            else if (++tries < 20) rv.postDelayed(retry, 100)
        }
        rv.postDelayed(retry, 100)
    }

    /** Zoom changed while scrolling: bitmaps were rendered at the old
     * width and item heights follow the zoom, so drop the cache and
     * rebind the list. The anchor (page + intra-page offset) is
     * captured before the drop/notify and restored after layout, and
     * the page is centred horizontally once its new width is laid
     * out. Displayed bitmaps leaving the cache are deferred, not
     * recycled while their holder still shows them. */
    private fun refreshScrollZoom() {
        val anchor = captureScrollAnchor()
        scrollGen++
        synchronized(cacheLock) {
            flushPendingRecycleLocked()
            val displayed = displayedPages()
            for ((k, b) in cache) {
                if (k in displayed || b === pageView.bitmap) {
                    pendingRecycle.add(k to b)
                } else {
                    recycleQuietly(b)
                }
            }
            cache.clear()
        }
        scrollRv?.layoutParams = FrameLayout.LayoutParams(pageItemWidth(), MATCH)
        scrollAdapter?.notifyDataSetChanged()
        restoreScrollAnchor(anchor, centre = true)
        scheduleAutoTurn() // zooming counts as interaction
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
            // width may be stale from page-mode zoom: reset, then
            // restore the current page and centre after layout
            scrollRv?.layoutParams = FrameLayout.LayoutParams(pageItemWidth(), MATCH)
            navRow.visibility = View.GONE
            scrollFirstVisible = pageIndex
            scrollLastVisible = pageIndex
            val anchor = ScrollAnchor(pageIndex, 0f, pageAspects[pageIndex] ?: pageAspect, 0)
            scrollAdapter?.notifyDataSetChanged()
            restoreScrollAnchor(anchor, centre = true)
            prefetchScroll()
            scheduleAutoTurn()
            startAutoScroll() // build 244: resume if it was on
        } else {
            stopAutoScrollDriving() // build 244: page mode does not drive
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
                    if (page.width <= 0 || page.height <= 0) return null
                    // Build 234 (item 23): 1.5x supersample and a 4MP
                    // (16MB) page cap; 2x/8MP made every zoomed page
                    // 32MB and peak bitmap memory 128-160MB.
                    var w = (screenW * 3 * zoomPct / 200).coerceIn(1, 2400)
                    var h = (w.toLong() * page.height / page.width).coerceAtLeast(1L).toInt()
                    if (h > 4800) {
                        w = (w.toLong() * 4800 / h).coerceAtLeast(1L).toInt()
                        h = 4800
                    }
                    val maxPixels = 4_000_000L
                    if (w.toLong() * h > maxPixels) {
                        val scale = kotlin.math.sqrt(maxPixels.toDouble() / (w.toLong() * h))
                        w = (w * scale).toInt().coerceAtLeast(1)
                        h = (h * scale).toInt().coerceAtLeast(1)
                    }
                    // Build 198 (audit A11): OutOfMemoryError is an
                    // Error, not an Exception — the catch below never
                    // saw it and a big page crashed the reader on
                    // low-RAM phones. On OOM, retry once at half size;
                    // still OOM = no page, not a crash.
                    // OOM: retry at half, then quarter size, recycling
                    // every failed bitmap; still OOM = no page, no crash.
                    var result: Bitmap? = null
                    var divisor = 1
                    while (divisor <= 4 && result == null) {
                        var bmp: Bitmap? = null
                        try {
                            bmp = Bitmap.createBitmap(
                                (w / divisor).coerceAtLeast(1),
                                (h / divisor).coerceAtLeast(1),
                                Bitmap.Config.ARGB_8888
                            )
                            page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            result = bmp
                        } catch (oom: OutOfMemoryError) {
                            Log.e(TAG, "pdf render OOM at 1/$divisor", oom)
                            try { bmp?.recycle() } catch (_: Exception) { }
                            divisor *= 2
                        } catch (e: Exception) {
                            try { bmp?.recycle() } catch (_: Exception) { }
                            throw e
                        }
                    }
                    result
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
        val cached = if (!force) cacheGet(i) else null
        if (cached != null && !cached.isRecycled) {
            pageView.setPageBitmap(cached, zoomPct / 100f, resetPan)
            prefetchNeighbours()
            return
        }
        generation++
        val gen = generation
        submitRender("p:$i:$gen") {
            if (gen != generation) return@submitRender
            val bmp = renderBitmap(i)
            if (bmp == null) {
                uiHandler.post {
                    if (!closed && gen == generation && i == pageIndex) {
                        pageView.setPageBitmap(null, zoomPct / 100f, false)
                        act.toast(L.t("This page could not be shown", "এই পৃষ্ঠাটি দেখানো যায়নি"))
                    }
                }
                return@submitRender
            }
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
                flushPendingRecycle()
                prefetchNeighbours()
            }
        }
    }

    private fun prefetchNeighbours() {
        for (n in listOf(pageIndex - 1, pageIndex + 1)) {
            if (n !in 0 until pageCount || cacheContains(n)) continue
            submitRender("n:$n") {
                if (kotlin.math.abs(n - pageIndex) > 1 || cacheContains(n)) return@submitRender
                val bmp = renderBitmap(n) ?: return@submitRender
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
            }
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
            if (manual) {
                autoScrolling = false
                scrollLm?.scrollToPosition(pageIndex)
            } else {
                // Auto-turn's own scroll: flagged so onScrolled does
                // not reset the timer it just scheduled. Cleared on
                // IDLE/DRAGGING, or here if no scroll ever starts
                // (already at the page) and the list is idle.
                autoScrolling = true
                scrollRv?.smoothScrollToPosition(pageIndex)
                uiHandler.postDelayed({
                    if (scrollRv?.scrollState == RecyclerView.SCROLL_STATE_IDLE) {
                        autoScrolling = false
                    }
                }, 1500)
            }
        } else {
            renderPage(pageIndex, force = false, resetPan = true)
        }
        if (manual) {
            scheduleAutoTurn()
            scheduleHide()
            pauseAutoScroll() // build 244: manual jump pauses, resumes in 4s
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
        sheetWrap?.visibility = if (open) View.VISIBLE else View.GONE
        // Build 244: don't scroll under the settings sheet; resume after.
        if (open) stopAutoScrollDriving() else startAutoScroll()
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

    // ---------- auto-scroll (build 244) ----------
    // Smooth continuous scrolling in scroll mode. Speeds in dp/sec:
    // slow 18 (~40s/page), medium 36 (~20s/page), fast 70 (~10s/page).
    // Touch/manual drag pauses it; it resumes 4s after the last touch.
    // At the end of the book it switches itself off.

    private val autoScrollRunnable = object : Runnable {
        override fun run() {
            if (closed || autoScrollSpeed <= 0 || readMode != "scroll" || sheetOpen) {
                autoScrollDriving = false
                return
            }
            val rv = scrollRv ?: run { autoScrollDriving = false; return }
            if (!rv.canScrollVertically(1)) {
                // End of the book: stop and switch off.
                autoScrollDriving = false
                if (pageIndex >= pageCount - 1) {
                    setAutoScrollSpeed(0)
                    act.toast(L.t("End of book — auto-scroll off", "বই শেষ — অটো স্ক্রল বন্ধ হলো"))
                } else {
                    uiHandler.postDelayed(this, 500)
                }
                return
            }
            val dpPerSec = when (autoScrollSpeed) { 1 -> 18f; 3 -> 70f; else -> 36f }
            autoScrollFrac += act.dp(100) / 100f * dpPerSec * 0.033f
            val px = autoScrollFrac.toInt()
            if (px > 0) {
                autoScrollFrac -= px
                autoScrollDriving = true
                rv.scrollBy(0, px)
            }
            uiHandler.postDelayed(this, 33)
        }
    }

    private val autoScrollResume = Runnable { startAutoScroll() }

    private fun startAutoScroll() {
        uiHandler.removeCallbacks(autoScrollRunnable)
        uiHandler.removeCallbacks(autoScrollResume)
        if (closed || autoScrollSpeed <= 0 || readMode != "scroll" || sheetOpen) return
        autoScrollFrac = 0f
        uiHandler.postDelayed(autoScrollRunnable, 300)
    }

    private fun stopAutoScrollDriving() {
        uiHandler.removeCallbacks(autoScrollRunnable)
        autoScrollDriving = false
    }

    /** Finger on the page / manual drag: pause, resume after 4s. */
    private fun pauseAutoScroll() {
        if (autoScrollSpeed <= 0) return
        stopAutoScrollDriving()
        uiHandler.removeCallbacks(autoScrollResume)
        uiHandler.postDelayed(autoScrollResume, 4000)
    }

    private fun setAutoScrollSpeed(speed: Int) {
        autoScrollSpeed = speed.coerceIn(0, 3)
        try {
            prefs.edit().putInt("pdf_autoscroll_v1", autoScrollSpeed).apply()
        } catch (_: Exception) {
        }
        restyleChips(autoScrollChips, autoScrollSpeed)
        if (autoScrollSpeed > 0) {
            // Smooth scrolling needs the continuous list: switch to
            // scroll mode automatically when turned on in page mode.
            if (readMode != "scroll") setReadMode("scroll") else startAutoScroll()
        } else {
            stopAutoScrollDriving()
            uiHandler.removeCallbacks(autoScrollResume)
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
        // Build 244: no colour filter/tint over the page in any theme —
        // photos keep natural colours. Sepia changes only the background
        // around the page; night adds a mild dim overlay (alpha 0.22)
        // over a dark background, never an invert/hue shift.
        tintOverlay.visibility = View.GONE
        nightOverlay.visibility = if (theme == "night") View.VISIBLE else View.GONE
        pageView.setNight(false)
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

    /** Set zoom from buttons/slider: whole percent, and the float
     * pinch accumulator restarts from exactly this value. */
    private fun setZoomPct(pct: Int) {
        zoomPct = pct.coerceIn(100, 300)
        zoomFloat = zoomPct.toFloat()
    }

    private fun applyZoom(pct: Int, rerender: Boolean) {
        setZoomPct(pct)
        pageView.updateZoom(zoomPct / 100f)
        updateZoomLabels()
        scheduleAutoTurn() // zooming counts as interaction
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
            .show()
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
            // Keep the float remainder; only the label/persisted
            // percent is rounded, never truncated per event.
            zoomFloat = (z * 100f).coerceIn(100f, 300f)
            zoomPct = zoomFloat.roundToInt().coerceIn(100, 300)
            updateZoomLabels()
        }
        pageView.onZoomEnded = {
            persistZoom()
            renderPage(pageIndex, force = true, resetPan = false)
        }
        // Pan, pinch, tap and fling all count as interaction: they
        // reset both the bars auto-hide and the auto-turn timer.
        pageView.onUserInteract = { scheduleHide(); scheduleAutoTurn() }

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
            override fun onScaleBegin(det: ScaleGestureDetector): Boolean {
                scheduleAutoTurn() // pinch counts as interaction
                return true
            }

            override fun onScale(det: ScaleGestureDetector): Boolean {
                // Float accumulator: a slow pinch's ~1.004 factors
                // compound instead of truncating to the same whole
                // percent on every event and never zooming.
                zoomFloat = (zoomFloat * det.scaleFactor).coerceIn(100f, 300f)
                zoomPct = zoomFloat.roundToInt().coerceIn(100, 300)
                updateZoomLabels()
                scheduleAutoTurn()
                return true
            }

            override fun onScaleEnd(det: ScaleGestureDetector) {
                persistZoom()
                refreshScrollZoom()
            }
        })
        // One touch feed for the pinch/double-tap detectors, called
        // from every point an event can pass through: the horizontal
        // scroller's intercept check, its own touch listener (after it
        // intercepts a horizontal pan or a pinch), and the list's
        // touch listener. Deduped per event so a detector never sees
        // the same event twice. This is what lets a second finger
        // landing mid-drag (vertical list scroll or horizontal pan)
        // still reach the scale detector: previously, once the
        // scroller intercepted the drag, the list stopped receiving
        // events and the pinch was lost.
        var lastTouchKey = ""
        var pinchActive = false
        val feedScrollTouch = { ev: MotionEvent ->
            val key = buildString {
                append(ev.eventTime).append(':').append(ev.actionMasked)
                    .append(':').append(ev.actionIndex).append(':').append(ev.pointerCount)
                for (i in 0 until ev.pointerCount) {
                    append(':').append(ev.getPointerId(i))
                        .append(',').append(ev.getX(i)).append(',').append(ev.getY(i))
                }
            }
            if (key != lastTouchKey) {
                lastTouchKey = key
                scrollScaler.onTouchEvent(ev)
                scrollGestures.onTouchEvent(ev)
                if (ev.actionMasked == MotionEvent.ACTION_DOWN) pauseAutoScroll()
                if (ev.actionMasked == MotionEvent.ACTION_MOVE) {
                    // Manual pan/scroll/pinch movement resets auto-turn
                    scheduleAutoTurn()
                    scheduleHide()
                }
                if (ev.actionMasked == MotionEvent.ACTION_POINTER_DOWN &&
                    ev.pointerCount > 1
                ) {
                    scrollRv?.stopScroll()
                }
            }
            if (ev.pointerCount > 1) pinchActive = true
            if (ev.actionMasked == MotionEvent.ACTION_UP ||
                ev.actionMasked == MotionEvent.ACTION_CANCEL
            ) {
                pinchActive = false
            }
            pinchActive
        }
        scrollRv?.setOnTouchListener { v, ev ->
            feedScrollTouch(ev)
            // two fingers = pinch: stop parents stealing the gesture
            if (ev.pointerCount > 1) v.parent?.requestDisallowInterceptTouchEvent(true)
            else if (ev.actionMasked == MotionEvent.ACTION_UP || ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                v.parent?.requestDisallowInterceptTouchEvent(false)
            }
            false
        }
        // horizontal scroller around the list: zoomed pages are wider
        // than the screen and pan sideways instead of cropping. Its
        // intercept check sees every event before the list does, so
        // it feeds the detectors and steals the stream the moment a
        // second finger lands; while pinching, its touch listener
        // consumes events so neither scroller moves under the pinch.
        val hsv = object : HorizontalScrollView(act) {
            override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
                feedScrollTouch(ev)
                if (ev.pointerCount > 1) {
                    scrollRv?.stopScroll()
                    return true
                }
                return super.onInterceptTouchEvent(ev)
            }
        }
        hsv.setOnTouchListener { _, ev -> feedScrollTouch(ev) }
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
        nightOverlay.alpha = 0.22f // build 244: mild dim only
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
        // Build 244: sheet scrolls if it is taller than the screen
        // (auto-scroll row added), capped at 85% of screen height.
        val wrap = ScrollView(act)
        wrap.isVerticalScrollBarEnabled = false
        wrap.visibility = View.GONE
        wrap.addView(sheet, FrameLayout.LayoutParams(MATCH, WRAP))
        sheetWrap = wrap
        val sheetParams = FrameLayout.LayoutParams(
            MATCH, (act.resources.displayMetrics.heightPixels * 0.85f).toInt(), Gravity.BOTTOM
        )
        sheetParams.setMargins(act.dp(12), 0, act.dp(12), act.dp(12))
        root.addView(wrap, sheetParams)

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
                setZoomPct(100 + p)
                pageView.updateZoom(zoomPct / 100f)
                updateZoomLabels()
                scheduleAutoTurn() // zooming counts as interaction
            }

            override fun onStartTrackingTouch(s: SeekBar?) {}
            override fun onStopTrackingTouch(s: SeekBar?) {
                persistZoom()
                scheduleAutoTurn()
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

        // Auto-scroll (build 244): Off / slow / medium / fast. Smooth
        // continuous scrolling; turning it on in page mode switches to
        // scroll mode. Touch pauses it, it resumes after 4 seconds.
        sheet.addView(act.tv(L.t("Auto-scroll", "অটো স্ক্রল"), 13f, C.muted), lp(WRAP, WRAP, t = act.dp(14)))
        val autoScrollRow = LinearLayout(act)
        autoScrollRow.orientation = LinearLayout.HORIZONTAL
        val autoScrollLabels = listOf(
            L.t("Off", "বন্ধ"),
            L.t("Slow", "ধীর"),
            L.t("Medium", "মাঝারি"),
            L.t("Fast", "দ্রুত")
        )
        for ((i, label) in autoScrollLabels.withIndex()) {
            val ch = act.chip(label, i == autoScrollSpeed)
            ch.setOnClickListener { setAutoScrollSpeed(i) }
            autoScrollChips.add(ch)
            autoScrollRow.addView(ch, lp(0, WRAP, r = if (i < 3) act.dp(6) else 0, t = act.dp(8), weight = 1f))
        }
        sheet.addView(autoScrollRow, lp(MATCH, WRAP))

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
        // Build 234 (items 23/45): no double reader, no show on a
        // dead activity.
        if (act.isFinishing || act.isDestroyed) return
        if (currentReader?.get()?.isShowing == true) return
        val file = PdfBooks.fileFor(act, book)
        try {
            pfd = ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY)
            renderer = PdfRenderer(pfd!!)
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "pdf open OOM", e)
            cleanup()
            act.toast(L.t("Not enough memory to open this PDF", "মেমরি কম থাকায় এই পিডিএফটি খোলা যায়নি"))
            return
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
            a.coerceIn(0.05f, 20f)
        } catch (_: Exception) {
            1.414f
        }
        try {
            buildUi()
        } catch (e: OutOfMemoryError) {
            Log.e(TAG, "pdf reader UI OOM", e)
            cleanup()
            act.toast(L.t("Not enough memory to open this PDF", "মেমরি কম থাকায় এই পিডিএফটি খোলা যায়নি"))
            return
        } catch (e: Exception) {
            Log.e(TAG, "pdf reader UI failed", e)
            cleanup()
            act.toast(L.t("Could not open this PDF", "এই পিডিএফটি খোলা যায়নি"))
            return
        }
        pageView.updateZoom(zoomPct / 100f)
        applyTheme()
        applyBrightness()
        updateZoomLabels()
        updateChrome()
        if (!act.showDialogSafe(dialog) { cleanup() }) {
            cleanup()
            return
        }
        currentReader = java.lang.ref.WeakReference(dialog)
        try {
            dialog.window?.setLayout(MATCH, MATCH)
        } catch (_: Exception) {
        }
        if (readMode == "scroll" || autoScrollSpeed > 0) {
            setReadMode("scroll")
        } else {
            renderPage(pageIndex, force = false, resetPan = true)
            scheduleAutoTurn()
        }
        scheduleHide()
    }

    private fun cleanup() {
        if (closed) return
        closed = true
        try { renderExec.shutdownNow() } catch (_: Exception) { }
        if (::dialog.isInitialized && currentReader?.get() === dialog) currentReader = null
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
        // Reader is closing: nothing stays displayed, so cached and
        // deferred bitmaps alike are recycled now, under cacheLock.
        // (renderLock above is released first — locks never nest.)
        scrollLayoutGen++
        scrollLayoutListener?.let { old ->
            try {
                scrollRv?.viewTreeObserver?.takeIf { it.isAlive }
                    ?.removeOnGlobalLayoutListener(old)
            } catch (_: Exception) {
            }
        }
        scrollLayoutListener = null
        synchronized(cacheLock) {
            for ((_, b) in cache) recycleQuietly(b)
            cache.clear()
            for ((_, b) in pendingRecycle) recycleQuietly(b)
            pendingRecycle.clear()
        }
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
