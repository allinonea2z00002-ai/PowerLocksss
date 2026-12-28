package com.powerlock.app

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import org.json.JSONArray
import org.json.JSONObject

// =====================================================================
// FOCUS TREE — one tree that grows with total focus minutes.
// The stage is DERIVED from Store.focusStats(), so nothing extra has to
// be recorded when a lock completes and old history counts at once.
// =====================================================================

/** One growth stage: reached when total focus minutes reach [minMinutes]. */
data class TreeStage(
    val index: Int,
    val minMinutes: Long,
    val nameEn: String,
    val nameBn: String,
    val descEn: String,
    val descBn: String
)

object FocusTree {
    val STAGES = listOf(
        TreeStage(0, 0, "Seed", "বীজ", "A seed waiting in the soil.", "মাটিতে অপেক্ষারত একটা বীজ।"),
        TreeStage(1, 30, "Sprout", "অঙ্কুর", "The first green shoot breaks through.", "প্রথম সবুজ অঙ্কুর বেরিয়ে এসেছে।"),
        TreeStage(2, 120, "Sapling", "চারা", "A young stem, growing stronger every day.", "তরুণ কাণ্ড, প্রতিদিন আরও শক্ত হচ্ছে।"),
        TreeStage(3, 300, "Young tree", "তরুণ গাছ", "Branches reach out — your focus is taking shape.", "ডালপালা ছড়িয়ে পড়ছে — তোমার ফোকাস আকার নিচ্ছে।"),
        TreeStage(4, 600, "Tree", "গাছ", "A real tree, tall and steady.", "একটা আসল গাছ, উঁচু আর স্থির।"),
        TreeStage(5, 1200, "Blooming tree", "ফুলে ভরা গাছ", "Flowers open — your patience is showing.", "ফুল ফুটেছে — তোমার ধৈর্য দেখা যাচ্ছে।"),
        TreeStage(6, 3000, "Ancient tree", "প্রাচীন গাছ", "Fifty hours of focus. A tree others will sit under.", "পঞ্চাশ ঘণ্টা ফোকাস। এমন গাছ যার ছায়ায় অন্যরা বসবে।")
    )

    fun stageFor(totalMin: Long): TreeStage {
        var cur = STAGES[0]
        for (s in STAGES) if (totalMin >= s.minMinutes) cur = s
        return cur
    }

    fun nextAfter(stage: TreeStage): TreeStage? =
        STAGES.firstOrNull { it.index == stage.index + 1 }

    /** Progress (0..1) from this stage toward the next; 1 when fully grown. */
    fun progress(totalMin: Long): Float {
        val cur = stageFor(totalMin)
        val next = nextAfter(cur) ?: return 1f
        val span = (next.minMinutes - cur.minMinutes).toFloat()
        if (span <= 0f) return 1f
        return ((totalMin - cur.minMinutes).toFloat() / span).coerceIn(0f, 1f)
    }
}

// =====================================================================
// GARDEN — one plant per completed lock, kept in settings prefs.
// sync() is idempotent: it tops the garden up to one plant per completed
// lock, so old history backfills itself the first time it runs.
// =====================================================================

/** One garden plant: kind "flower" | "bush" | "tree", variant picks the look. */
data class GardenPlant(val kind: String, val variant: Int, val earnedAt: Long)

object Garden {
    // Build 226 (batch 4): one lock for every read-modify-write.
    // sync() runs on the UI thread (card build) and from
    // Store.addSession (lock completion, any thread), and addBonus()
    // from the wheel - unsynchronized, two of them could read the
    // same list, each append, and the later save silently dropped
    // the other's plant (or planted a lock plant twice).
    private val lock = Any()
    private const val KEY = "garden_plants"
    // Build 217 (audit C): lock plants planted so far, counted apart from
    // the garden list — a wheel bonus plant used to occupy a slot and
    // silently skip the next lock plant (e.g. the 5th-lock bush).
    private const val KEY_LOCK_COUNT = "garden_lock_count"
    const val MAX = 200

    /** What the n-th completed lock (1-based) plants. */
    fun plantFor(n: Int): GardenPlant {
        return when {
            n % 10 == 0 -> GardenPlant("tree", (n / 10) % 3, 0L)
            n % 5 == 0 -> GardenPlant("bush", (n / 5) % 3, 0L)
            // (n - 1) so variant 0 occurs too (n % 5 never gave it for
            // flowers: n = 5, 10, ... are bush/tree, never flower)
            else -> GardenPlant("flower", (n - 1) % 5, 0L)
        }
    }

    fun list(ctx: Context): List<GardenPlant> = synchronized(lock) { listLocked(ctx) }

    private fun listLocked(ctx: Context): List<GardenPlant> {
        val out = ArrayList<GardenPlant>()
        var raw: String? = null
        try {
            raw = Store.settings(ctx).getString(KEY, "[]")
            val arr = JSONArray(raw ?: "[]")
            var droppedEntry = false
            for (i in 0 until arr.length()) {
                try {
                    val o = arr.getJSONObject(i)
                    out.add(GardenPlant(o.getString("k"), o.optInt("v", 0), o.optLong("t", 0L)))
                } catch (_: Exception) { droppedEntry = true; continue }
            }
            // A single corrupt entry must not vanish silently on the
            // next save - keep the raw list as backup first.
            if (droppedEntry) backupCorruptJson(Store.settings(ctx), KEY, raw)
        } catch (e: Exception) {
            backupCorruptJson(Store.settings(ctx), KEY, raw ?: rawPrefValue(Store.settings(ctx), KEY))
        }
        return out
    }

    /** Build 226: plants and the lock-plant count are written in ONE
     * editor with commit(). Before, save() apply()ed the list and
     * sync() apply()ed the count separately - a process death between
     * them (or the async apply never landing) left count and list
     * disagreeing, so the next sync skipped or duplicated a plant. */
    private fun save(ctx: Context, list: List<GardenPlant>, lockCount: Int? = null) {
        try {
            val arr = JSONArray()
            for (p in list) {
                val o = JSONObject()
                o.put("k", p.kind)
                o.put("v", p.variant)
                o.put("t", p.earnedAt)
                arr.put(o)
            }
            val ed = Store.settings(ctx).edit().putString(KEY, arr.toString())
            if (lockCount != null) ed.putInt(KEY_LOCK_COUNT, lockCount)
            ed.commit()
        } catch (e: Exception) {
        }
    }

    /** Top the garden up to one plant per completed lock (capped at MAX).
     * Safe to call on every card build — it writes only when plants are missing. */
    fun sync(ctx: Context): List<GardenPlant> = synchronized(lock) { syncLocked(ctx) }

    private fun syncLocked(ctx: Context): List<GardenPlant> {
        val have = listLocked(ctx).toMutableList()
        val want = Store.focusStats(ctx).completed.coerceAtMost(MAX)
        val prefs = Store.settings(ctx)
        var lockCount = prefs.getInt(KEY_LOCK_COUNT, -1)
        if (lockCount < 0) {
            // Migration (build 217): no separate count yet — infer it the
            // old way (garden size, capped at completed locks). From now
            // on bonus plants never consume a lock plant's turn.
            lockCount = minOf(have.size, want)
            // build 226: migration count lands together with the list
            save(ctx, have, lockCount)
        }
        if (lockCount >= want) return have
        val now = System.currentTimeMillis()
        var changed = false
        while (lockCount < want && have.size < MAX) {
            lockCount++
            have.add(plantFor(lockCount).copy(earnedAt = now))
            changed = true
        }
        if (changed) {
            save(ctx, have, lockCount) // build 226: one atomic write
        }
        return have
    }

    /** Called when a lock completes (from Store.addSession). */
    fun onLockCompleted(ctx: Context) {
        try {
            sync(ctx)
        } catch (e: Exception) {
        }
    }

    /**
     * A bonus plant (lucky wheel reward). Only appends — it never removes
     * or replaces a lock plant, and it stays in the garden forever. It
     * does not consume a lock plant's turn (sync counts lock plants
     * separately). Returns false when the garden is already full, so the
     * caller can say so instead of claiming a plant was added.
     */
    fun addBonus(ctx: Context, kind: String): Boolean = synchronized(lock) {
        try {
            val have = listLocked(ctx).toMutableList()
            if (have.size >= MAX) return@synchronized false
            val variant = (System.currentTimeMillis() / 1000 % 5).toInt()
            have.add(GardenPlant(kind, variant, System.currentTimeMillis()))
            save(ctx, have)
            true
        } catch (e: Exception) {
            false
        }
    }
}

// =====================================================================
// GARDEN ANIMALS — unlock at garden-size milestones. Derived, no storage.
// =====================================================================

data class AnimalDef(
    val id: String,
    val need: Int,
    val nameEn: String,
    val nameBn: String,
    val descEn: String,
    val descBn: String
)

object GardenAnimals {
    val ALL = listOf(
        AnimalDef("butterfly", 5, "Butterfly", "প্রজাপতি", "Visits the first flowers.", "প্রথম ফুলগুলোতে ঘুরে বেড়ায়।"),
        AnimalDef("bee", 10, "Bee", "মৌমাছি", "Buzzes between the blooms.", "ফুলে ফুলে গুনগুন করে।"),
        AnimalDef("bird", 20, "Bird", "পাখি", "Sings from the young tree.", "তরুণ গাছ থেকে গান গায়।"),
        AnimalDef("rabbit", 35, "Rabbit", "খরগোশ", "Hops through the garden at dawn.", "ভোরে বাগানে লাফিয়ে বেড়ায়।"),
        AnimalDef("cat", 50, "Garden cat", "বাগানের বিড়াল", "Naps in the shade of your trees.", "তোমার গাছের ছায়ায় ঘুমায়।"),
        AnimalDef("fox", 75, "Fox", "শিয়াল", "A shy visitor at dusk.", "সন্ধ্যায় লাজুক অতিথি।"),
        AnimalDef("deer", 100, "Deer", "হরিণ", "Only the quietest gardens earn a deer.", "সবচেয়ে শান্ত বাগানেই হরিণ আসে।")
    )

    fun unlocked(ctx: Context): List<AnimalDef> {
        val n = Garden.list(ctx).size
        return ALL.filter { n >= it.need }
    }
}

// =====================================================================
// DRAWING — tree, plants and animals, all drawn with Canvas
// (no image assets). Every drawing is deterministic: same stage, same art.
// =====================================================================

/** The focus tree, drawn by growth stage (0..6). */
class TreeView(ctx: Context, private val stage: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(cv: Canvas) {
        super.onDraw(cv)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val groundY = h * 0.88f

        // sun
        p.style = Paint.Style.FILL
        p.color = Color.parseColor("#FFD66B")
        cv.drawCircle(w * 0.84f, h * 0.14f, w * 0.055f, p)

        // ground
        p.color = Color.parseColor("#1B3A2B")
        cv.drawRoundRect(RectF(w * 0.06f, groundY, w * 0.94f, groundY + h * 0.06f), h * 0.03f, h * 0.03f, p)
        p.color = Color.parseColor("#5B4636")
        cv.drawOval(RectF(cx - w * 0.16f, groundY - h * 0.02f, cx + w * 0.16f, groundY + h * 0.05f), p)

        val trunkC = Color.parseColor("#8B5E3C")
        val leaf1 = Color.parseColor("#2E9E5B")
        val leaf2 = Color.parseColor("#1FCB85")
        val leaf3 = Color.parseColor("#4CC38A")
        when (stage) {
            0 -> {
                // a seed resting in the soil
                p.color = Color.parseColor("#A9804E")
                cv.drawOval(RectF(cx - w * 0.03f, groundY - h * 0.055f, cx + w * 0.03f, groundY - h * 0.01f), p)
            }
            1 -> {
                // sprout: stem + two leaves
                p.color = leaf2
                p.strokeWidth = w * 0.012f
                p.style = Paint.Style.STROKE
                cv.drawLine(cx, groundY - h * 0.01f, cx, groundY - h * 0.22f, p)
                p.style = Paint.Style.FILL
                cv.drawOval(RectF(cx - w * 0.11f, groundY - h * 0.26f, cx - w * 0.01f, groundY - h * 0.16f), p)
                cv.drawOval(RectF(cx + w * 0.01f, groundY - h * 0.26f, cx + w * 0.11f, groundY - h * 0.16f), p)
            }
            else -> {
                // trunk grows with stage; canopy circles multiply
                val trunkH = h * (0.20f + 0.07f * (stage - 1).coerceAtMost(4))
                val trunkW = w * (0.035f + 0.008f * stage)
                val topY = groundY - trunkH
                p.color = trunkC
                p.style = Paint.Style.FILL
                cv.drawRect(RectF(cx - trunkW, topY, cx + trunkW, groundY), p)
                // two branches from stage 3
                if (stage >= 3) {
                    p.strokeWidth = trunkW * 1.2f
                    p.style = Paint.Style.STROKE
                    cv.drawLine(cx, topY + trunkH * 0.35f, cx - w * 0.12f, topY - h * 0.02f, p)
                    cv.drawLine(cx, topY + trunkH * 0.35f, cx + w * 0.12f, topY - h * 0.02f, p)
                    p.style = Paint.Style.FILL
                }
                val r = w * (0.11f + 0.02f * stage)
                val canopy = listOf(
                    Triple(cx, topY - r * 0.55f, r * 1.05f) to leaf2,
                    Triple(cx - r * 1.05f, topY + r * 0.25f, r * 0.8f) to leaf1,
                    Triple(cx + r * 1.05f, topY + r * 0.25f, r * 0.8f) to leaf3
                )
                val extra = if (stage >= 4) listOf(
                    Triple(cx - r * 0.5f, topY - r * 1.15f, r * 0.7f) to leaf3,
                    Triple(cx + r * 0.5f, topY - r * 1.15f, r * 0.7f) to leaf1
                ) else emptyList()
                for ((c, col) in canopy + extra) {
                    p.color = col
                    cv.drawCircle(c.first, c.second, c.third, p)
                }
                // blossoms from stage 5, fruit at stage 6
                if (stage >= 5) {
                    p.color = Color.parseColor("#F8BBD0")
                    val dots = listOf(
                        cx - r * 0.8f to topY - r * 0.4f, cx + r * 0.7f to topY - r * 0.7f,
                        cx to topY - r * 1.3f, cx + r * 1.1f to topY + r * 0.3f,
                        cx - r * 1.15f to topY + r * 0.15f
                    )
                    for ((dx, dy) in dots) cv.drawCircle(dx, dy, w * 0.018f, p)
                }
                if (stage >= 6) {
                    p.color = Color.parseColor("#FF9F43")
                    val fruit = listOf(
                        cx - r * 0.55f to topY - r * 0.1f, cx + r * 0.5f to topY - r * 0.35f,
                        cx + r * 0.9f to topY + r * 0.55f
                    )
                    for ((dx, dy) in fruit) cv.drawCircle(dx, dy, w * 0.022f, p)
                }
            }
        }
    }
}

/** One small garden plant: flower (5 colours), bush or mini tree. */
class PlantView(ctx: Context, private val kind: String, private val variant: Int) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(cv: Canvas) {
        super.onDraw(cv)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val gy = h * 0.86f
        p.style = Paint.Style.FILL
        when (kind) {
            "tree" -> {
                p.color = Color.parseColor("#8B5E3C")
                cv.drawRect(RectF(cx - w * 0.07f, gy - h * 0.30f, cx + w * 0.07f, gy), p)
                p.color = Color.parseColor("#2E9E5B")
                cv.drawCircle(cx, gy - h * 0.42f, w * 0.30f, p)
                p.color = Color.parseColor("#4CC38A")
                cv.drawCircle(cx - w * 0.18f, gy - h * 0.28f, w * 0.18f, p)
                cv.drawCircle(cx + w * 0.18f, gy - h * 0.28f, w * 0.18f, p)
            }
            "bush" -> {
                p.color = Color.parseColor("#2E9E5B")
                cv.drawCircle(cx - w * 0.20f, gy - h * 0.18f, w * 0.24f, p)
                cv.drawCircle(cx + w * 0.20f, gy - h * 0.18f, w * 0.24f, p)
                p.color = Color.parseColor("#1FCB85")
                cv.drawCircle(cx, gy - h * 0.34f, w * 0.28f, p)
            }
            else -> {
                // flower: stem, two leaves, five petals, centre
                val petal = listOf("#F472B6", "#FFD66B", "#FF6B6B", "#B388FF", "#F2FBF6")[variant % 5]
                p.color = Color.parseColor("#2E9E5B")
                p.strokeWidth = w * 0.05f
                p.style = Paint.Style.STROKE
                cv.drawLine(cx, gy, cx, gy - h * 0.45f, p)
                p.style = Paint.Style.FILL
                cv.drawOval(RectF(cx - w * 0.30f, gy - h * 0.38f, cx - w * 0.02f, gy - h * 0.22f), p)
                cv.drawOval(RectF(cx + w * 0.02f, gy - h * 0.38f, cx + w * 0.30f, gy - h * 0.22f), p)
                val fy = gy - h * 0.58f
                p.color = Color.parseColor(petal)
                for (i in 0 until 5) {
                    val a = Math.PI * 2 * i / 5 - Math.PI / 2
                    cv.drawCircle(
                        cx + (Math.cos(a) * w * 0.20f).toFloat(),
                        fy + (Math.sin(a) * w * 0.20f).toFloat(),
                        w * 0.14f, p
                    )
                }
                p.color = Color.parseColor("#FFD66B")
                cv.drawCircle(cx, fy, w * 0.12f, p)
            }
        }
    }
}

/** One garden animal, drawn small: butterfly, bee, bird, rabbit, cat, fox, deer. */
class AnimalView(ctx: Context, private val id: String) : View(ctx) {
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(cv: Canvas) {
        super.onDraw(cv)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val cx = w / 2f
        val cy = h / 2f
        p.style = Paint.Style.FILL
        fun eye(x: Float, y: Float, r: Float) {
            p.color = Color.parseColor("#1A1A1A")
            cv.drawCircle(x, y, r, p)
        }
        when (id) {
            "butterfly" -> {
                p.color = Color.parseColor("#B388FF")
                cv.drawOval(RectF(cx - w * 0.44f, cy - h * 0.34f, cx - w * 0.04f, cy + h * 0.30f), p)
                cv.drawOval(RectF(cx + w * 0.04f, cy - h * 0.34f, cx + w * 0.44f, cy + h * 0.30f), p)
                p.color = Color.parseColor("#3A2B4D")
                cv.drawOval(RectF(cx - w * 0.05f, cy - h * 0.36f, cx + w * 0.05f, cy + h * 0.36f), p)
            }
            "bee" -> {
                p.color = Color.parseColor("#FFFFFF")
                cv.drawOval(RectF(cx - w * 0.34f, cy - h * 0.48f, cx - w * 0.02f, cy - h * 0.14f), p)
                cv.drawOval(RectF(cx + w * 0.02f, cy - h * 0.48f, cx + w * 0.34f, cy - h * 0.14f), p)
                p.color = Color.parseColor("#FFD66B")
                cv.drawCircle(cx, cy + h * 0.06f, w * 0.32f, p)
                p.color = Color.parseColor("#1A1A1A")
                p.strokeWidth = w * 0.07f
                p.style = Paint.Style.STROKE
                cv.drawLine(cx - w * 0.24f, cy - h * 0.02f, cx + w * 0.24f, cy - h * 0.02f, p)
                cv.drawLine(cx - w * 0.28f, cy + h * 0.16f, cx + w * 0.28f, cy + h * 0.16f, p)
                p.style = Paint.Style.FILL
                eye(cx - w * 0.10f, cy - h * 0.10f, w * 0.045f)
                eye(cx + w * 0.10f, cy - h * 0.10f, w * 0.045f)
            }
            "bird" -> {
                p.color = Color.parseColor("#5BA8F5")
                cv.drawCircle(cx, cy, w * 0.36f, p)
                p.color = Color.parseColor("#3D7AC2")
                cv.drawOval(RectF(cx - w * 0.30f, cy + h * 0.02f, cx + w * 0.05f, cy + h * 0.28f), p)
                p.color = Color.parseColor("#FF9F43")
                val beak = Path()
                beak.moveTo(cx + w * 0.28f, cy - h * 0.04f)
                beak.lineTo(cx + w * 0.48f, cy + h * 0.04f)
                beak.lineTo(cx + w * 0.28f, cy + h * 0.10f)
                beak.close()
                cv.drawPath(beak, p)
                eye(cx + w * 0.12f, cy - h * 0.12f, w * 0.05f)
            }
            "rabbit" -> {
                p.color = Color.parseColor("#C9B8A3")
                cv.drawOval(RectF(cx - w * 0.24f, cy - h * 0.48f, cx - w * 0.04f, cy - h * 0.06f), p)
                cv.drawOval(RectF(cx + w * 0.04f, cy - h * 0.48f, cx + w * 0.24f, cy - h * 0.06f), p)
                p.color = Color.parseColor("#E8DCC8")
                cv.drawCircle(cx, cy + h * 0.10f, w * 0.32f, p)
                eye(cx - w * 0.12f, cy + h * 0.04f, w * 0.045f)
                eye(cx + w * 0.12f, cy + h * 0.04f, w * 0.045f)
            }
            "cat" -> {
                p.color = Color.parseColor("#F5A623")
                val earL = Path()
                earL.moveTo(cx - w * 0.30f, cy - h * 0.10f)
                earL.lineTo(cx - w * 0.34f, cy - h * 0.44f)
                earL.lineTo(cx - w * 0.06f, cy - h * 0.28f)
                earL.close()
                val earR = Path()
                earR.moveTo(cx + w * 0.30f, cy - h * 0.10f)
                earR.lineTo(cx + w * 0.34f, cy - h * 0.44f)
                earR.lineTo(cx + w * 0.06f, cy - h * 0.28f)
                earR.close()
                cv.drawPath(earL, p)
                cv.drawPath(earR, p)
                cv.drawCircle(cx, cy + h * 0.06f, w * 0.32f, p)
                eye(cx - w * 0.12f, cy, w * 0.045f)
                eye(cx + w * 0.12f, cy, w * 0.045f)
                p.color = Color.parseColor("#E88CA0")
                cv.drawCircle(cx, cy + h * 0.14f, w * 0.04f, p)
            }
            "fox" -> {
                p.color = Color.parseColor("#E8734A")
                val earL = Path()
                earL.moveTo(cx - w * 0.30f, cy - h * 0.10f)
                earL.lineTo(cx - w * 0.36f, cy - h * 0.46f)
                earL.lineTo(cx - w * 0.08f, cy - h * 0.28f)
                earL.close()
                val earR = Path()
                earR.moveTo(cx + w * 0.30f, cy - h * 0.10f)
                earR.lineTo(cx + w * 0.36f, cy - h * 0.46f)
                earR.lineTo(cx + w * 0.08f, cy - h * 0.28f)
                earR.close()
                cv.drawPath(earL, p)
                cv.drawPath(earR, p)
                cv.drawCircle(cx, cy + h * 0.06f, w * 0.32f, p)
                p.color = Color.parseColor("#FFF3E0")
                cv.drawOval(RectF(cx - w * 0.20f, cy + h * 0.08f, cx + w * 0.20f, cy + h * 0.34f), p)
                eye(cx - w * 0.12f, cy, w * 0.045f)
                eye(cx + w * 0.12f, cy, w * 0.045f)
                p.color = Color.parseColor("#1A1A1A")
                cv.drawCircle(cx, cy + h * 0.14f, w * 0.04f, p)
            }
            "deer" -> {
                p.color = Color.parseColor("#8B5E3C")
                p.strokeWidth = w * 0.05f
                p.style = Paint.Style.STROKE
                cv.drawLine(cx - w * 0.16f, cy - h * 0.22f, cx - w * 0.30f, cy - h * 0.46f, p)
                cv.drawLine(cx - w * 0.30f, cy - h * 0.46f, cx - w * 0.40f, cy - h * 0.38f, p)
                cv.drawLine(cx + w * 0.16f, cy - h * 0.22f, cx + w * 0.30f, cy - h * 0.46f, p)
                cv.drawLine(cx + w * 0.30f, cy - h * 0.46f, cx + w * 0.40f, cy - h * 0.38f, p)
                p.style = Paint.Style.FILL
                p.color = Color.parseColor("#C89B6D")
                cv.drawOval(RectF(cx - w * 0.30f, cy - h * 0.22f, cx + w * 0.30f, cy + h * 0.42f), p)
                eye(cx - w * 0.12f, cy + h * 0.02f, w * 0.045f)
                eye(cx + w * 0.12f, cy + h * 0.02f, w * 0.045f)
                p.color = Color.parseColor("#5B4636")
                cv.drawOval(RectF(cx - w * 0.10f, cy + h * 0.22f, cx + w * 0.10f, cy + h * 0.34f), p)
            }
        }
    }
}

