package io.github.jackwener.dsh.feature.worddrill

import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.jackwener.dsh.R
import io.github.jackwener.dsh.core.designsystem.BtnSize
import io.github.jackwener.dsh.core.designsystem.BtnVariant
import io.github.jackwener.dsh.core.designsystem.DButton
import io.github.jackwener.dsh.core.designsystem.DInput
import io.github.jackwener.dsh.core.designsystem.DTopBar
import io.github.jackwener.dsh.core.designsystem.Dsh
import io.github.jackwener.dsh.core.designsystem.DshType
import io.github.jackwener.dsh.core.designsystem.EmptyNote
import io.github.jackwener.dsh.core.designsystem.FilterPill
import io.github.jackwener.dsh.core.designsystem.Hairline
import io.github.jackwener.dsh.core.designsystem.Radius
import io.github.jackwener.dsh.core.designsystem.Segmented
import io.github.jackwener.dsh.core.designsystem.Tag
import io.github.jackwener.dsh.core.designsystem.Tone
import io.github.jackwener.dsh.core.designsystem.pressable
import io.github.jackwener.dsh.feature.settings.isZh
import kotlinx.coroutines.delay
import org.json.JSONArray
import org.json.JSONObject
import java.time.LocalDate
import java.time.ZoneId
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min

/**
 * 背单词：Text A 的 177 个核心词，认词卡 / 四选一 / 词表三种模式，进度存在 SharedPreferences。
 *
 * 词库在 assets/word_drill_deck.json（由 _build/vocab.json 生成）。一个会话就是
 * [WordDrillState.queue] 里的单词列表，不依赖 ViewModel 或数据库。
 */

private const val DAY = 86_400_000L
private const val NEW_LIMIT = 15
private const val MAX_RETRY = 2
private const val MASTERED = 4

private const val MODE_LEARN = 0
private const val MODE_QUIZ = 1
private const val MODE_LIST = 2

private const val RATING_AGAIN = 0
private const val RATING_HARD = 1
private const val RATING_GOOD = 2

// ---------------------------------------------------------------- 词库

internal data class DrillWord(
    val w: String,
    val p: String,
    val f: String,
    val d: String,
    val c: List<String>,
    val e: String,
    val t: String,
    val phrase: Boolean,
)

internal data class DrillLesson(val id: String, val zh: String, val en: String, val unit: String)

internal object DrillDeck {
    private var words: List<DrillWord>? = null
    private var lessons: List<DrillLesson>? = null

    fun words(context: Context): List<DrillWord> = load(context).first

    fun lessons(context: Context): List<DrillLesson> = load(context).second

    private fun load(context: Context): Pair<List<DrillWord>, List<DrillLesson>> {
        words?.let { w -> lessons?.let { l -> return w to l } }
        val text = context.assets.open("word_drill_deck.json").bufferedReader().use { it.readText() }
        val root = JSONObject(text)
        val lessonArray = root.optJSONArray("lessons") ?: JSONArray()
        val wordArray = root.getJSONArray("words")
        val parsedLessons = List(lessonArray.length()) { i ->
            val o = lessonArray.getJSONObject(i)
            DrillLesson(o.getString("id"), o.optString("zh"), o.optString("en"), o.optString("unit"))
        }
        val parsedWords = List(wordArray.length()) { i ->
            val o = wordArray.getJSONObject(i)
            val collocs = o.optJSONArray("c")
            DrillWord(
                w = o.getString("w"),
                p = o.optString("p"),
                f = o.optString("f"),
                d = o.getString("d"),
                c = if (collocs == null) emptyList() else List(collocs.length()) { collocs.getString(it) },
                e = o.optString("e"),
                t = o.getString("t"),
                phrase = o.optString("k") == "phrase",
            )
        }
        words = parsedWords
        lessons = parsedLessons
        return parsedWords to parsedLessons
    }
}

// ---------------------------------------------------------------- 状态

internal data class WordState(val lv: Int, val seen: Int, val due: Long, val last: Long, val born: Long)

/** 一个候选干扰项：中文重合度 [ov] 与长度差 [dr]（越小越像）。 */
private data class ScoredOption(val d: String, val ov: Double, val dr: Double)

internal class WordDrillState(private val context: Context) {
    private val prefs = context.getSharedPreferences("word_drill", Context.MODE_PRIVATE)
    val allWords: List<DrillWord> = DrillDeck.words(context)
    val lessons: List<DrillLesson> = DrillDeck.lessons(context)

    var lesson by mutableStateOf(prefs.getString("lesson", "all") ?: "all")
    var mode by mutableStateOf(prefs.getInt("mode", MODE_LEARN))
    var progress by mutableStateOf(loadProgress())
    var queue by mutableStateOf<List<String>>(emptyList())
    var index by mutableStateOf(0)
    var revealed by mutableStateOf(false)
    var chosen by mutableStateOf(-1)
    var correct by mutableStateOf(-1)
    var options by mutableStateOf<List<String>>(emptyList())
    var size by mutableStateOf(0)
    var countGood by mutableStateOf(0)
    var countHard by mutableStateOf(0)
    var countAgain by mutableStateOf(0)
    var flash by mutableStateOf<String?>(null)
    var query by mutableStateOf("")
    var resetArmed by mutableStateOf(false)
    var resetDone by mutableStateOf(false)
    private var retries: Map<String, Int> = emptyMap()

    // ---- 派生

    fun lessonWords(): List<DrillWord> = if (lesson == "all") allWords else allWords.filter { it.t == lesson }

    fun lessonName(zh: Boolean): String {
        val row = lessons.firstOrNull { it.id == lesson } ?: return lesson
        // 卡片头用短名（Unit 6），完整标题留给开始/统计
        if (row.unit.isNotBlank()) return row.unit
        return if (zh) row.zh else row.en.ifBlank { row.zh }
    }

    fun current(): DrillWord? {
        val id = queue.getOrNull(index) ?: return null
        return allWords.firstOrNull { it.w == id }
    }

    val finished: Boolean get() = index >= queue.size

    val playing: Boolean get() = mode != MODE_LIST

    fun studiedToday(): Int {
        val start = startOfToday()
        return lessonWords().count { (progress[it.w]?.last ?: 0L) >= start }
    }

    fun dueCount(): Int {
        val now = System.currentTimeMillis()
        return lessonWords().count { s -> progress[s.w]?.let { it.seen > 0 && it.due <= now } == true }
    }

    fun masteredCount(): Int = lessonWords().count { (progress[it.w]?.lv ?: 0) >= MASTERED }

    fun newToday(): Int = prefs.getInt("new_" + LocalDate.now(), 0)

    // ---- 操作

    fun setLesson(id: String) {
        if (lesson == id) return
        lesson = id
        prefs.edit().putString("lesson", id).apply()
        if (playing) start()
    }

    fun setMode(next: Int) {
        if (mode == next) return
        mode = next
        prefs.edit().putInt("mode", next).apply()
        flash = null
        if (next == MODE_LIST) {
            queue = emptyList()
            index = 0
            size = 0
        } else {
            start()
        }
    }

    fun start(more: Boolean = false) {
        val words = lessonWords()
        val now = System.currentTimeMillis()
        val due = words.filter { s -> progress[s.w]?.let { it.seen > 0 && it.due <= now } == true }
            .sortedBy { progress[it.w]?.due ?: 0L }
        val fresh = words.filter { (progress[it.w]?.seen ?: 0) == 0 }
        val allowance = if (more) 10 else max(0, NEW_LIMIT - newToday())
        queue = (due + fresh.take(allowance)).map { it.w }
        size = queue.size
        index = 0
        revealed = false
        chosen = -1
        flash = null
        resetDone = false
        retries = emptyMap()
        countGood = 0
        countHard = 0
        countAgain = 0
        refreshOptions()
    }

    fun repeatBatch() {
        if (queue.isEmpty()) return
        queue = queue.distinct()
        size = queue.size
        index = 0
        revealed = false
        chosen = -1
        flash = null
        retries = emptyMap()
        countGood = 0
        countHard = 0
        countAgain = 0
        refreshOptions()
    }

    fun reveal() {
        if (mode == MODE_LEARN) revealed = true
    }

    private fun refreshOptions() {
        val word = current()
        if (mode != MODE_QUIZ || word == null) {
            options = emptyList()
            correct = -1
            return
        }
        val seen = mutableSetOf(word.d)
        val scored = mutableListOf<ScoredOption>()
        for (cand in allWords.shuffled()) {
            if (cand.w == word.w || !seen.add(cand.d)) continue
            val ratio = max(0.05, cand.d.length.toDouble() / max(1, word.d.length))
            scored += ScoredOption(cand.d, overlapRatio(cand.d, word.d), abs(ln(ratio)))
        }
        // 先要「不像且长度接近」，不够就只要求「不像」，再不够就取剩下的不同释义：
        // 长释义（如 discipline 65 字）不会再凑不满 4 个选项。
        val tiers = listOf(
            scored.filter { it.ov <= 0.5 && it.dr <= ln(2.2) },
            scored.filter { it.ov <= 0.75 },
            scored,
        )
        val picks = mutableListOf<String>()
        for (tier in tiers) {
            for (item in tier) {
                if (picks.size >= 3) break
                if (!picks.contains(item.d)) picks += item.d
            }
            if (picks.size >= 3) break
        }
        val all = (picks + word.d).shuffled()
        options = all
        correct = all.indexOf(word.d)
    }

    /** 只比中文，标点、词性标记和序号不算「像」。 */
    private fun overlapRatio(a: String, b: String): Double {
        val left = (a.filter { it in '\u4e00'..'\u9fff' }.ifEmpty { a }).toSet()
        val right = (b.filter { it in '\u4e00'..'\u9fff' }.ifEmpty { b }).toSet()
        if (left.isEmpty() || right.isEmpty()) return 0.0
        return left.count { it in right }.toDouble() / left.size
    }

    /** 四选一作答；已判过或不在四选一模式时返回 null。 */
    fun pick(choice: Int): Boolean? {
        val word = current() ?: return null
        if (chosen >= 0 || mode != MODE_QUIZ) return null
        if (choice !in options.indices) return null
        chosen = choice
        val ok = choice == correct
        grade(word, if (ok) RATING_GOOD else RATING_AGAIN)
        return ok
    }

    /** 认词卡评分，评完直接下一张。 */
    fun rate(rating: Int) {
        val word = current() ?: return
        if (mode != MODE_LEARN) return
        grade(word, rating)
        advance()
    }

    fun next() = advance()

    fun skip() = advance()

    private fun advance() {
        if (index + 1 >= queue.size) {
            index = queue.size
            chosen = -1
            revealed = false
            options = emptyList()
        } else {
            index += 1
            chosen = -1
            revealed = false
            refreshOptions()
        }
    }

    private fun grade(word: DrillWord, rating: Int) {
        val now = System.currentTimeMillis()
        val st = progress[word.w] ?: WordState(0, 0, 0L, 0L, 0L)
        val lv = when (rating) {
            RATING_AGAIN -> max(0, st.lv - 1)
            RATING_HARD -> min(5, max(1, st.lv))
            else -> min(5, st.lv + 1)
        }
        val due = nextDue(rating, lv, now)
        progress = progress + (word.w to WordState(lv, st.seen + 1, due, now, if (st.born == 0L) now else st.born))
        when (rating) {
            RATING_AGAIN -> {
                countAgain += 1
                val used = retries[word.w] ?: 0
                if (used < MAX_RETRY) {
                    retries = retries + (word.w to (used + 1))
                    queue = queue + word.w
                }
            }
            RATING_HARD -> countHard += 1
            else -> countGood += 1
        }
        if (st.seen == 0) prefs.edit().putInt("new_" + LocalDate.now(), newToday() + 1).apply()
        saveProgress()
        val label = context.getString(
            when (rating) {
                RATING_AGAIN -> R.string.wd_again
                RATING_HARD -> R.string.wd_fuzzy
                else -> R.string.wd_good
            },
        )
        flash = context.getString(R.string.wd_flash, label, dueLabel(due))
    }

    fun toggleReset() {
        if (!resetArmed) {
            resetArmed = true
            return
        }
        resetArmed = false
        progress = emptyMap()
        prefs.edit().remove("progress").remove("new_" + LocalDate.now()).apply()
        queue = emptyList()
        index = 0
        size = 0
        countGood = 0
        countHard = 0
        countAgain = 0
        flash = null
        resetDone = true
    }

    fun dismissResetDone() {
        resetDone = false
    }

    // ---- 复习节奏

    private fun nextDue(rating: Int, level: Int, now: Long): Long = when (rating) {
        RATING_AGAIN -> now + 5 * 60_000L
        RATING_HARD -> now + if (level >= 2) DAY else 4 * 3_600_000L
        else -> now + listOf(DAY, DAY, 2 * DAY, 4 * DAY, 8 * DAY, 16 * DAY)[min(level, 5)]
    }

    fun dueLabel(ts: Long): String {
        val diff = ts - System.currentTimeMillis()
        if (diff <= 60_000L) return context.getString(R.string.wd_due_today)
        val mins = diff / 60_000L
        if (mins < 60) return context.getString(R.string.wd_due_minutes, mins.toInt())
        val hours = diff / 3_600_000L
        if (hours < 20) return context.getString(R.string.wd_due_hours, hours.toInt())
        val days = max(1.0, diff / DAY.toDouble()).toInt()
        if (days <= 1) return context.getString(R.string.wd_due_tomorrow)
        return context.getString(R.string.wd_due_days, days)
    }

    // ---- 存储

    private fun loadProgress(): Map<String, WordState> {
        val raw = prefs.getString("progress", null) ?: return emptyMap()
        return runCatching {
            val words = JSONObject(raw).getJSONObject("words")
            words.keys().asSequence().associateWith { key ->
                val o = words.getJSONObject(key)
                WordState(o.optInt("lv"), o.optInt("seen"), o.optLong("due"), o.optLong("last"), o.optLong("born"))
            }
        }.getOrDefault(emptyMap())
    }

    private fun saveProgress() {
        val words = JSONObject()
        progress.forEach { (key, s) ->
            words.put(key, JSONObject().put("lv", s.lv).put("seen", s.seen).put("due", s.due).put("last", s.last).put("born", s.born))
        }
        prefs.edit().putString("progress", JSONObject().put("v", 1).put("words", words).toString()).apply()
    }

    private fun startOfToday(): Long = LocalDate.now().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

}

// ---------------------------------------------------------------- 页面

@Composable
fun WordDrillScreen(onBack: () -> Unit) {
    val c = Dsh.colors
    val context = LocalContext.current
    val st = remember { WordDrillState(context) }

    LaunchedEffect(Unit) {
        if (st.playing && st.queue.isEmpty()) st.start()
    }
    LaunchedEffect(st.resetDone) {
        if (st.resetDone) {
            delay(2500)
            st.dismissResetDone()
        }
    }

    Column(Modifier.fillMaxSize().background(c.bgBase).statusBarsPadding().imePadding()) {
        DTopBar(stringResource(R.string.word_drill), onBack) {
            Text(
                stringResource(if (st.resetArmed) R.string.wd_reset_confirm else R.string.wd_reset),
                Modifier.clip(Radius.sm).pressable({ st.toggleReset() }, Radius.sm).padding(horizontal = 12.dp, vertical = 8.dp),
                style = DshType.xs13m,
                color = if (st.resetArmed) c.error else c.labelTertiary,
            )
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = PaddingValues(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            item { StatsBlock(st) }
            item { ModeRow(st) }
            item { LessonRow(st) }
            if (st.resetDone) item { Text(stringResource(R.string.wd_reset_done), style = DshType.xs13, color = c.success) }
            if (!st.playing) {
                listMode(st)
            } else if (st.finished) {
                item { DoneCard(st) }
            } else {
                item { FlashRow(st.flash) }
                item { CardBlock(st) }
            }
            item { Spacer(Modifier.navigationBarsPadding().height(12.dp)) }
        }
    }
}

@Composable
private fun StatsBlock(st: WordDrillState) {
    val c = Dsh.colors
    val total = st.lessonWords().size
    val mastered = st.masteredCount()
    val pct = if (total == 0) 0 else (mastered * 100f / total).toInt()
    Column(Modifier.fillMaxWidth().clip(Radius.lg).background(c.bgLayer1).border(Hairline, c.borderL2, Radius.lg).padding(16.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            StatCell(stringResource(R.string.wd_today), st.studiedToday().toString(), Modifier.weight(1f))
            StatCell(stringResource(R.string.wd_due), st.dueCount().toString(), Modifier.weight(1f))
            StatCell(stringResource(R.string.wd_known), mastered.toString(), Modifier.weight(1f))
            StatCell(stringResource(R.string.wd_mastery), "$pct%", Modifier.weight(1f))
        }
        Spacer(Modifier.height(12.dp))
        Box(Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)).background(c.bgLayer2)) {
            Box(Modifier.fillMaxWidth(pct / 100f).fillMaxHeight().clip(RoundedCornerShape(3.dp)).background(c.brandPrimary))
        }
        Spacer(Modifier.height(8.dp))
        Text(stringResource(R.string.wd_new_today, st.newToday(), NEW_LIMIT), style = DshType.xxs12, color = c.labelTertiary)
    }
}

@Composable
private fun StatCell(label: String, value: String, modifier: Modifier = Modifier) {
    val c = Dsh.colors
    Column(modifier) {
        Text(value, style = DshType.base16m, color = c.labelPrimary)
        Text(label, style = DshType.xxs12, color = c.labelTertiary, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun ModeRow(st: WordDrillState) {
    Segmented(
        options = listOf(stringResource(R.string.wd_learn), stringResource(R.string.wd_quiz), stringResource(R.string.wd_list)),
        selected = st.mode,
        onSelect = { st.setMode(it) },
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun LessonRow(st: WordDrillState) {
    val zh = isZh()
    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        st.lessons.forEach { row ->
            FilterPill(if (zh) row.zh else row.en.ifBlank { row.zh }, st.lesson == row.id) { st.setLesson(row.id) }
        }
    }
}

@Composable
private fun FlashRow(text: String?) {
    if (text.isNullOrBlank()) Spacer(Modifier.height(2.dp)) else Text(text, style = DshType.xs13, color = Dsh.colors.success)
}

@Composable
private fun CardBlock(st: WordDrillState) {
    val c = Dsh.colors
    val word = st.current() ?: return
    Column(Modifier.fillMaxWidth().clip(Radius.xl).background(c.bgLayer1).border(Hairline, c.borderL2, Radius.xl).padding(18.dp)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.wd_card_meta, min(st.index + 1, st.size), st.size, st.lessonName(isZh())),
                Modifier.weight(1f),
                style = DshType.xxs12,
                color = c.labelTertiary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                stringResource(R.string.wd_skip),
                Modifier.clip(Radius.sm).pressable({ st.skip() }, Radius.sm).padding(horizontal = 8.dp, vertical = 6.dp),
                style = DshType.xxs12,
                color = c.labelTertiary,
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                word.w,
                style = if (word.phrase) DshType.l20 else DshType.xl24,
                color = c.labelPrimary,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (word.phrase) {
                Spacer(Modifier.width(8.dp))
                Tag(stringResource(R.string.wd_phrase), tone = Tone.Neutral)
            }
        }
        if (word.p.isNotBlank() || word.f.isNotBlank()) {
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (word.p.isNotBlank()) Text("[${word.p}]", style = DshType.xs13, color = c.labelTertiary)
                if (word.f.isNotBlank()) Text(word.f, style = DshType.xs13, color = c.amber)
            }
        }
        Spacer(Modifier.height(18.dp))
        if (st.mode == MODE_LEARN) {
            if (st.revealed) {
                AnswerBlock(word)
                Spacer(Modifier.height(16.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DButton(stringResource(R.string.wd_again), { st.rate(RATING_AGAIN) }, Modifier.weight(1f), variant = BtnVariant.Outline, size = BtnSize.Sm)
                    DButton(stringResource(R.string.wd_fuzzy), { st.rate(RATING_HARD) }, Modifier.weight(1f), variant = BtnVariant.Outline, size = BtnSize.Sm)
                    DButton(stringResource(R.string.wd_good), { st.rate(RATING_GOOD) }, Modifier.weight(1f), variant = BtnVariant.Primary, size = BtnSize.Sm)
                }
            } else {
                DButton(stringResource(R.string.wd_show), { st.reveal() }, Modifier.fillMaxWidth(), variant = BtnVariant.Primary, size = BtnSize.Md)
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                st.options.forEachIndexed { i, def ->
                    OptionRow(
                        index = i,
                        text = def,
                        chosen = st.chosen == i,
                        isCorrect = st.chosen >= 0 && i == st.correct,
                        revealed = st.chosen >= 0,
                        onClick = { st.pick(i) },
                    )
                }
            }
            if (st.chosen >= 0) {
                Spacer(Modifier.height(12.dp))
                if (st.chosen == st.correct) {
                    Text(stringResource(R.string.wd_right), style = DshType.xs13, color = c.success)
                } else {
                    Text(stringResource(R.string.wd_wrong, word.d), style = DshType.xs13, color = c.error)
                }
                Spacer(Modifier.height(12.dp))
                DButton(stringResource(R.string.wd_next), { st.next() }, Modifier.fillMaxWidth(), variant = BtnVariant.Primary, size = BtnSize.Md)
            } else {
                Spacer(Modifier.height(10.dp))
                Text(stringResource(R.string.wd_quiz_hint), style = DshType.xxs12, color = c.labelCaption)
            }
        }
    }
}

@Composable
private fun AnswerBlock(word: DrillWord) {
    val c = Dsh.colors
    Text(word.d, style = DshType.base16, color = c.labelPrimary)
    if (word.c.isNotEmpty()) {
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.wd_colloc), style = DshType.xxxs11m, color = c.labelTertiary)
        Spacer(Modifier.height(4.dp))
        word.c.forEach { line ->
            Row(Modifier.fillMaxWidth()) {
                Text("·", style = DshType.xs13, color = c.brandPrimary)
                Spacer(Modifier.width(6.dp))
                Text(line, Modifier.weight(1f), style = DshType.xs13, color = c.labelSecondary)
            }
        }
    }
    if (word.e.isNotBlank()) {
        Spacer(Modifier.height(12.dp))
        Text(stringResource(R.string.wd_example), style = DshType.xxxs11m, color = c.labelTertiary)
        Spacer(Modifier.height(4.dp))
        Text(word.e, style = DshType.xs13, color = c.labelSecondary)
    }
}

@Composable
private fun OptionRow(index: Int, text: String, chosen: Boolean, isCorrect: Boolean, revealed: Boolean, onClick: () -> Unit) {
    val c = Dsh.colors
    val stroke = when {
        revealed && isCorrect -> c.success
        revealed && chosen -> c.error
        else -> c.borderL2
    }
    Row(
        Modifier.fillMaxWidth().clip(Radius.md).background(c.bgLayer2).border(Hairline, stroke, Radius.md)
            .pressable(onClick, Radius.md, enabled = !revealed).padding(horizontal = 12.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(22.dp).clip(RoundedCornerShape(6.dp)).background(c.selector), contentAlignment = Alignment.Center) {
            Text("${index + 1}", style = DshType.xxxs11m, color = c.labelSecondary)
        }
        Spacer(Modifier.width(10.dp))
        Text(text, Modifier.weight(1f), style = DshType.s14, color = c.labelPrimary)
    }
}

@Composable
private fun DoneCard(st: WordDrillState) {
    val c = Dsh.colors
    Column(Modifier.fillMaxWidth().clip(Radius.xl).background(c.bgLayer1).border(Hairline, c.borderL2, Radius.xl).padding(18.dp)) {
        Text(
            stringResource(if (st.size > 0) R.string.wd_done_title else R.string.wd_done_none),
            style = DshType.base16m,
            color = c.labelPrimary,
        )
        if (st.size > 0) {
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.wd_done_summary, st.size, st.countGood, st.countHard, st.countAgain),
                style = DshType.xs13,
                color = c.labelSecondary,
            )
        }
        Spacer(Modifier.height(16.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            if (st.size > 0) {
                DButton(stringResource(R.string.wd_done_again), { st.repeatBatch() }, Modifier.weight(1f), variant = BtnVariant.Outline, size = BtnSize.Sm)
            }
            DButton(stringResource(R.string.wd_done_more), { st.start(more = true) }, Modifier.weight(1f), variant = BtnVariant.Primary, size = BtnSize.Sm)
        }
    }
}

private fun LazyListScope.listMode(st: WordDrillState) {
    val q = st.query.trim()
    val rows = st.lessonWords().filter { w -> q.isBlank() || w.w.contains(q, true) || w.d.contains(q, true) }
    item {
        DInput(st.query, { st.query = it }, placeholder = androidx.compose.ui.res.stringResource(R.string.wd_search), minHeight = 36.dp)
    }
    if (rows.isEmpty()) {
        item { EmptyNote(stringResource(R.string.wd_no_match)) }
    } else {
        items(rows, key = { it.w }) { w -> ListRow(st, w) }
    }
}

@Composable
private fun ListRow(st: WordDrillState, word: DrillWord) {
    val c = Dsh.colors
    val state = st.progress[word.w]
    Column(Modifier.fillMaxWidth().clip(Radius.md).background(c.bgLayer1).border(Hairline, c.borderL2, Radius.md).padding(12.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(word.w, Modifier.weight(1f), style = DshType.s14m, color = c.labelPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            when {
                state == null || state.seen == 0 -> Tag(stringResource(R.string.wd_state_new), tone = Tone.Neutral)
                state.lv >= MASTERED -> Tag(stringResource(R.string.wd_state_mastered), tone = Tone.Success)
                else -> Tag(st.dueLabel(state.due), tone = Tone.Info)
            }
        }
        Spacer(Modifier.height(2.dp))
        Text(word.d, style = DshType.xxs12, color = c.labelTertiary, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}
