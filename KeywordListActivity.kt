package com.powerlock.app

import android.animation.ValueAnimator
import android.app.Activity
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.AbsListView
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import java.util.Locale

/**
 * Keyword viewer: shows every word in the built-in keyword blocklist
 * (assets/keyword_blocklist.txt — Bengali + English bad words), one per
 * row, sorted A to Z, with live search. Same pattern as BlocklistActivity.
 *
 * The list loads on a background thread and the rows recycle through a
 * ListView adapter, so opening it never freezes the UI. Search filters
 * with a plain substring match on a worker thread and posts the result
 * back; only the newest filter request is ever applied. Build 215: the
 * user's own keywords are merged into the display too (display only).
 *
 * An A-Z fast-scroll index sits beside the list (same pattern as the app
 * picker in Features.kt): touch or drag a letter to jump to that section,
 * with a letter bubble while dragging; 'অ' jumps to the first Bengali
 * keyword. The index hides while searching. As the list scrolls, the
 * letter for the current section glows green in the index strip, with a
 * smooth pulsing glow. Entries are cleaned with
 * [KeywordBlock.cleanKeyword], so the viewer shows exactly the list the
 * matcher blocks with — no quote/asterisk artifacts, no duplicates.
 */
class KeywordListActivity : Activity() {

    private lateinit var countTv: TextView
    private lateinit var searchEt: EditText
    private lateinit var listView: ListView
    private lateinit var emptyTv: TextView
    private lateinit var adapter: KeywordAdapter
    private lateinit var lettersCol: LinearLayout

    /** All keywords, sorted A to Z; empty until the background load finishes. */
    @Volatile
    private var allKeywords: List<String> = emptyList()

    /** First index for each side-index letter, built once when the list loads. */
    @Volatile
    private var sectionStarts: Map<Char, Int> = emptyMap()

    /** The side-index letters ('A'..'Z' + 'অ'), in strip order. */
    private var letters: List<Char> = emptyList()

    /** The side-index letter views, in the same order as [letters]. */
    private var letterViews: List<TextView> = emptyList()

    /** Index of the letter currently under the finger (-1 when not dragging). */
    private var enlargedIdx = -1

    /** Index of the letter for the list's current scroll position (-1 when unset). */
    private var activeLetterIdx = -1

    /** The pulsing glow on the active letter; cancelled when it changes. */
    private var glowAnimator: ValueAnimator? = null

    /** Fixed green for the active letter — the accent (C.primary) can be
     * re-themed by the user, but the active letter is always green. */
    private val GREEN_GLOW = 0xFF4CAF50.toInt()

    /** Current search query (trimmed, lowercase); the index hides while searching. */
    private var currentQuery = ""

    @Volatile
    private var destroyed = false

    private var searchWatcher: TextWatcher? = null
    private var bubbleView: TextView? = null

    companion object {
        /** Build 215 (audit C): the built-in asset list, parsed once per
         * process instead of on every viewer open. The user's own keywords
         * are merged in fresh on each open (display only). */
        @Volatile
        private var cachedAssetKeywords: List<String>? = null
    }

    /** Filter requests are serialised: only the newest query is applied. */
    @Volatile
    private var filterSeq = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        L.load(this)
        C.load(this)

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.fitsSystemWindows = true
        root.setBackgroundColor(C.bg)
        window.statusBarColor = C.bg
        window.navigationBarColor = C.bg

        val header = LinearLayout(this)
        header.orientation = LinearLayout.HORIZONTAL
        header.gravity = Gravity.CENTER_VERTICAL
        val back = tv("‹", 30f, C.primary, 1)
        back.setPadding(dp(16), dp(6), dp(10), dp(6))
        back.pressFeedback()
        back.setOnClickListener { finish() }
        header.addView(back)
        header.addView(heading(L.t("Keywords", "কিওয়ার্ড")))
        root.addView(header, lp(MATCH, WRAP, t = dp(8)))

        countTv = tv(L.t("Loading…", "লোড হচ্ছে…"), 13f, C.muted)
        root.addView(countTv, lp(MATCH, WRAP, l = dp(16), r = dp(16), t = dp(4)))

        searchEt = edit(L.t("Search keywords…", "কিওয়ার্ড সার্চ করুন…"), false)
        searchEt.gravity = Gravity.CENTER_VERTICAL or Gravity.START
        val watcher = object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                filter(s?.toString() ?: "")
            }
        }
        searchWatcher = watcher
        searchEt.addTextChangedListener(watcher)
        // build 215 (audit C): search text survives rotation/rebuild
        savedInstanceState?.getString("search_q")?.let { if (it.isNotEmpty()) searchEt.setText(it) }
        root.addView(searchEt, lp(MATCH, WRAP, l = dp(16), r = dp(16), t = dp(12)))

        adapter = KeywordAdapter()
        listView = ListView(this)
        listView.adapter = adapter
        listView.divider = null
        listView.dividerHeight = 0

        // A-Z fast-scroll index beside the list: touch or drag a letter to
        // jump to the first keyword starting with it (same pattern as the
        // app picker in Features.kt; hidden while searching). 'অ' jumps to
        // the first Bengali keyword — Bengali sorts after Latin in Unicode
        // order, so it sits at the end of the list.
        letters = ('A'..'Z').toList() + 'অ'
        lettersCol = LinearLayout(this)
        lettersCol.orientation = LinearLayout.VERTICAL
        lettersCol.gravity = Gravity.CENTER
        lettersCol.visibility = View.GONE
        val views = ArrayList<TextView>()
        for (ch in letters) {
            val lt = tv(ch.toString(), 10f, C.muted)
            lt.gravity = Gravity.CENTER
            lt.setPadding(0, dp(1), 0, dp(1))
            lettersCol.addView(lt, lp(MATCH, WRAP))
            views.add(lt)
        }
        letterViews = views
        // big letter bubble in the middle while dragging the index (like Contacts)
        val bubble = tv("", 30f, C.onPrimary)
        bubbleView = bubble
        bubble.gravity = Gravity.CENTER
        bubble.background = rounded(C.primary, dp(32).toFloat())
        bubble.visibility = View.GONE
        bubble.alpha = 0f
        fun showBubble(ch: Char) {
            bubble.text = ch.toString()
            if (bubble.visibility != View.VISIBLE) {
                bubble.animate().cancel()
                bubble.visibility = View.VISIBLE
                bubble.alpha = 0f
                bubble.scaleX = 0.6f
                bubble.scaleY = 0.6f
                bubble.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(150).start()
            }
        }
        fun hideBubble() {
            if (bubble.visibility != View.VISIBLE) return
            bubble.animate().alpha(0f).scaleX(0.6f).scaleY(0.6f).setDuration(150).withEndAction {
                bubble.visibility = View.GONE
            }.start()
        }
        lettersCol.setOnTouchListener { _, ev ->
            when (ev.action) {
                MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                    val h = lettersCol.height
                    if (h > 0) {
                        val idx = ((ev.y / h) * letters.size).toInt().coerceIn(0, letters.size - 1)
                        if (idx != enlargedIdx) {
                            if (enlargedIdx >= 0) setLetterPop(enlargedIdx, false)
                            setLetterPop(idx, true)
                            enlargedIdx = idx
                        }
                        showBubble(letters[idx])
                        jumpToLetter(letters[idx])
                    }
                    true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (enlargedIdx >= 0) {
                        setLetterPop(enlargedIdx, false)
                        enlargedIdx = -1
                    }
                    hideBubble()
                    true
                }
                else -> false
            }
        }
        val contentRow = LinearLayout(this)
        contentRow.orientation = LinearLayout.HORIZONTAL
        contentRow.addView(listView, lp(0, MATCH, weight = 1f))
        contentRow.addView(lettersCol, lp(dp(22), MATCH, l = dp(4)))
        // active letter: as the list scrolls, the letter for the current
        // section glows green in the index strip (see setActiveLetter)
        listView.setOnScrollListener(object : AbsListView.OnScrollListener {
            override fun onScrollStateChanged(view: AbsListView?, scrollState: Int) {}
            override fun onScroll(
                view: AbsListView?, firstVisibleItem: Int,
                visibleItemCount: Int, totalItemCount: Int
            ) {
                refreshActiveLetter()
            }
        })
        val contentFrame = FrameLayout(this)
        contentFrame.addView(contentRow, FrameLayout.LayoutParams(MATCH, MATCH))
        val bubbleSize = dp(64)
        val bubbleParams = FrameLayout.LayoutParams(bubbleSize, bubbleSize)
        bubbleParams.gravity = Gravity.CENTER
        contentFrame.addView(bubble, bubbleParams)
        root.addView(contentFrame, lp(MATCH, 0, t = dp(8), weight = 1f))

        emptyTv = tv(L.t("No keywords found", "কোনো কিওয়ার্ড পাওয়া যায়নি"), 14f, C.muted)
        emptyTv.gravity = Gravity.CENTER
        emptyTv.visibility = View.GONE
        root.addView(emptyTv, lp(MATCH, WRAP, t = dp(24)))

        setContentView(root)
        loadList()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        if (::searchEt.isInitialized) outState.putString("search_q", searchEt.text.toString())
    }

    override fun onDestroy() {
        // build 215 (audit C): cancel animators, drop listeners
        glowAnimator?.cancel()
        glowAnimator = null
        bubbleView?.animate()?.cancel()
        bubbleView = null
        for (v in letterViews) v.animate().cancel()
        if (::listView.isInitialized) listView.setOnScrollListener(null)
        if (::lettersCol.isInitialized) lettersCol.setOnTouchListener(null)
        if (::searchEt.isInitialized) searchWatcher?.let { searchEt.removeTextChangedListener(it) }
        searchWatcher = null
        destroyed = true
        super.onDestroy()
    }

    /** Reads the asset on a worker thread, cleans and sorts it A to Z, then shows it (filtered if the user already typed). */
    private fun loadList() {
        val t = Thread({
            try {
                // build 215: asset parsed once (companion cache); the
                // user's own keywords are merged in sorted, display only -
                // detection lists are untouched.
                val base: List<String> = cachedAssetKeywords ?: run {
                    val seen = LinkedHashSet<String>()
                    assets.open("keyword_blocklist.txt").bufferedReader().useLines { lines ->
                        for (raw in lines) {
                            val k = KeywordBlock.cleanKeyword(raw)
                            if (k.isNotEmpty()) seen.add(k)
                        }
                    }
                    val parsed = ArrayList(seen)
                    parsed.sort()
                    cachedAssetKeywords = parsed
                    parsed
                }
                // Build 225: never assume the user's list arrives sorted
                // (the starter defaults did not) - sort + dedupe it here,
                // and dedupe the merged result, so the order, the count
                // and the A-Z / Bengali sections are all correct. The
                // user's own keywords still show (even short or Bengali
                // ones the built-in cleaner would drop); display only,
                // detection untouched.
                val own = Extra.siteKeywords(this@KeywordListActivity)
                    .map { it.trim().lowercase() }.filter { it.isNotEmpty() }
                    .distinct().sorted()
                val list = ArrayList<String>(base.size + own.size)
                fun addOnce(s: String) {
                    if (list.isEmpty() || list.last() != s) list.add(s)
                }
                var bi = 0
                var oi = 0
                while (bi < base.size && oi < own.size) {
                    when {
                        base[bi] < own[oi] -> addOnce(base[bi++])
                        base[bi] > own[oi] -> addOnce(own[oi++])
                        else -> { addOnce(base[bi]); bi++; oi++ }
                    }
                }
                while (bi < base.size) addOnce(base[bi++])
                while (oi < own.size) addOnce(own[oi++])
                if (destroyed) return@Thread
                allKeywords = list
                sectionStarts = buildSections(list)
                runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    filter(searchEt.text.toString())
                }
            } catch (e: Exception) {
                Log.e(TAG, "keyword viewer load failed", e)
                if (!destroyed) runOnUiThread {
                    if (destroyed) return@runOnUiThread
                    countTv.text = L.t("Could not load the keywords", "কিওয়ার্ড লোড করা যায়নি")
                }
            }
        }, "keyword-viewer-load")
        t.isDaemon = true
        t.start()
    }

    /** Filters the list for [queryRaw] (empty = show everything). Runs the scan off the UI thread. */
    private fun filter(queryRaw: String) {
        val query = queryRaw.trim().lowercase()
        currentQuery = query
        val seq = ++filterSeq
        val all = allKeywords
        if (query.isEmpty()) {
            applyFilter(all, seq)
            return
        }
        val t = Thread({
            val out = ArrayList<String>()
            for (k in all) {
                if (k.contains(query)) out.add(k)
            }
            if (destroyed) return@Thread
            runOnUiThread { applyFilter(out, seq) }
        }, "keyword-viewer-filter")
        t.isDaemon = true
        t.start()
    }

    /** Applies a filter result, but only if it is still the newest request. */
    private fun applyFilter(items: List<String>, seq: Int) {
        if (seq != filterSeq || destroyed) return
        adapter.items = items
        adapter.notifyDataSetChanged()
        updateCount(items.size, allKeywords.size)
        val noMatch = items.isEmpty() && allKeywords.isNotEmpty()
        emptyTv.visibility = if (noMatch) View.VISIBLE else View.GONE
        listView.visibility = if (noMatch) View.GONE else View.VISIBLE
        // the A-Z index only makes sense on the full list, not on a search result
        lettersCol.visibility = if (allKeywords.isNotEmpty() && currentQuery.isEmpty()) View.VISIBLE else View.GONE
        // the list re-laid-out: re-derive the glowing letter for the new position
        if (lettersCol.visibility == View.VISIBLE) listView.post { refreshActiveLetter() }
    }

    /**
     * First index for each side-index letter: the first keyword whose
     * first letter is that letter (or the next letter that has keywords).
     * 'অ' maps to the first Bengali keyword. Built on the worker thread
     * when the list loads, so jumps are then O(1).
     */
    private fun buildSections(list: List<String>): Map<Char, Int> {
        val map = LinkedHashMap<Char, Int>()
        for (ch in ('A'..'Z')) {
            val target = ch.lowercaseChar()
            val idx = list.indexOfFirst { (it.firstOrNull() ?: ' ') >= target }
            if (idx >= 0) map[ch] = idx
        }
        val bnIdx = list.indexOfFirst { (it.firstOrNull() ?: ' ') in '\u0980'..'\u09FF' }
        if (bnIdx >= 0) map['অ'] = bnIdx
        return map
    }

    /**
     * Jumps the list to [ch]'s section. Instant, not animated: ListView
     * has no bounded-time smooth scroll, and a smooth scroll over
     * thousands of rows would lag behind the finger while dragging.
     */
    private fun jumpToLetter(ch: Char) {
        val pos = sectionStarts[ch] ?: return
        listView.setSelection(pos)
    }

    /**
     * The letter for list position [pos]: the last side-index letter
     * whose section starts at or before it. -1 when the list has not
     * loaded yet. Section starts are non-decreasing (a letter with no
     * entries points at the next letter's start), so the last match is
     * the section the position actually sits in.
     */
    private fun letterForPosition(pos: Int): Int {
        val starts = sectionStarts
        if (starts.isEmpty() || letters.isEmpty()) return -1
        var found = -1
        for (i in letters.indices) {
            val start = starts[letters[i]] ?: continue
            if (start <= pos) found = i else break
        }
        return found
    }

    /** Re-derives the glowing letter from the list's current scroll position. */
    private fun refreshActiveLetter() {
        if (lettersCol.visibility != View.VISIBLE) return
        if (listView.count == 0) return
        setActiveLetter(letterForPosition(listView.firstVisiblePosition))
    }

    /**
     * The letter for the current scroll position glows green: green text,
     * a green shadow glow, and a slow scale pulse. The previous letter
     * goes back to muted. A letter under the finger is left alone — the
     * pop owns its scale until the finger lifts (see [setLetterPop]).
     */
    private fun setActiveLetter(idx: Int) {
        if (idx == activeLetterIdx) return
        val old = activeLetterIdx
        activeLetterIdx = idx
        if (old >= 0 && old != enlargedIdx) {
            val ov = letterViews.getOrNull(old)
            if (ov != null) {
                glowAnimator?.cancel()
                glowAnimator = null
                ov.setTextColor(C.muted)
                ov.setShadowLayer(0f, 0f, 0f, 0)
                ov.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
        }
        if (idx < 0) return
        val nv = letterViews.getOrNull(idx) ?: return
        nv.setTextColor(GREEN_GLOW)
        nv.setShadowLayer(dp(6).toFloat(), 0f, 0f, GREEN_GLOW)
        if (idx != enlargedIdx) startGlowPulse(idx)
    }

    /** Slow scale pulse on the active letter: 1.0 → 1.22 → 1.0, forever. */
    private fun startGlowPulse(idx: Int) {
        val v = letterViews.getOrNull(idx) ?: return
        glowAnimator?.cancel()
        val anim = ValueAnimator.ofFloat(1f, 1.22f, 1f)
        anim.duration = 900
        anim.repeatCount = ValueAnimator.INFINITE
        anim.addUpdateListener { a ->
            val s = a.animatedValue as Float
            v.scaleX = s
            v.scaleY = s
        }
        anim.start()
        glowAnimator = anim
    }

    /**
     * The letter under the finger pops a bit bigger (animated) while
     * touched. Popping cancels the glow pulse on that letter (the pop
     * owns its scale now); releasing restores the green glow if the
     * letter is still the active one, muted otherwise.
     */
    private fun setLetterPop(idx: Int, popped: Boolean) {
        val v = letterViews.getOrNull(idx) ?: return
        if (popped) {
            if (idx == activeLetterIdx) {
                glowAnimator?.cancel()
                glowAnimator = null
            }
            v.setTextColor(C.primary)
            v.setShadowLayer(0f, 0f, 0f, 0)
            v.animate().scaleX(1.5f).scaleY(1.5f).setDuration(120).start()
        } else {
            val active = idx == activeLetterIdx
            v.setTextColor(if (active) GREEN_GLOW else C.muted)
            if (active) {
                v.setShadowLayer(dp(6).toFloat(), 0f, 0f, GREEN_GLOW)
                v.animate().scaleX(1f).scaleY(1f).setDuration(120).withEndAction {
                    if (idx == activeLetterIdx && enlargedIdx != idx) startGlowPulse(idx)
                }.start()
            } else {
                v.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
            }
        }
    }

    private fun updateCount(shown: Int, total: Int) {
        countTv.text = if (shown == total) {
            L.t(
                "${L.num(String.format(Locale.US, "%,d", total))} keywords blocked",
                "${L.num(String.format(Locale.US, "%,d", total))}টি কিওয়ার্ড ব্লক করা আছে"
            )
        } else {
            L.t(
                "${L.num(String.format(Locale.US, "%,d", shown))} of ${L.num(String.format(Locale.US, "%,d", total))} keywords",
                "মোট ${L.num(String.format(Locale.US, "%,d", total))}টির মধ্যে ${L.num(String.format(Locale.US, "%,d", shown))}টি পাওয়া গেছে"
            )
        }
    }

    /** One recycled TextView per row: 5,000+ rows stay smooth. */
    private inner class KeywordAdapter : BaseAdapter() {
        var items: List<String> = emptyList()

        override fun getCount(): Int = items.size
        override fun getItem(position: Int): Any = items[position]
        override fun getItemId(position: Int): Long = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val v = (convertView as? TextView) ?: TextView(this@KeywordListActivity).apply {
                textSize = 15f
                setTextColor(C.text)
                setPadding(dp(16), dp(10), dp(16), dp(10))
            }
            v.text = items[position]
            return v
        }
    }
}
