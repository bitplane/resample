package net.bitplane.android.resample.search

import java.text.Normalizer
import java.util.Locale

/** What something is called in one language: its name, words people might search for, and a line about it. */
class Terms(name: String, keywords: List<String>, about: String = "") {
    internal val name = Text(name)
    internal val keywords = keywords.map(::Text)
    internal val about = Text(about)
}

/**
 * Something findable: an effect, a setting, an action. [local] is in the user's language;
 * [fallback], if given, is English, searched too but ranked lower, since people often type
 * studio terms in English whatever their language.
 */
class Searchable<T>(val item: T, val local: Terms, val fallback: Terms? = null)

/** A string ready to match: folded, and split into words. */
internal class Text(original: String) {
    val folded = fold(original)
    val words = split(folded)
}

/**
 * Finds things by what they're called, in any language. Case and accents don't matter, hiragana
 * matches katakana, a word can be typed in part ("rev" for reverb), and one wrong letter is
 * forgiven in longer words. Scripts written without spaces (Chinese, Japanese, Thai) match
 * anywhere in a name or keyword. Every word typed has to match something.
 */
object Search {
    /** [items] matching [query], best first. [boost] nudges things up, like recent or starred ones. */
    fun <T> find(items: List<Searchable<T>>, query: String, boost: (T) -> Int = { 0 }): List<T> {
        val q = split(fold(query))
        if (q.isEmpty()) return emptyList()
        return items.mapNotNull { s ->
            val local = score(s.local, q)
            val fallback = s.fallback?.let { score(it, q) / 2 } ?: 0
            val best = maxOf(local, fallback)
            if (best > 0) s to best + boost(s.item) else null
        }
            .sortedWith(compareByDescending<Pair<Searchable<T>, Int>> { it.second }.thenBy { it.first.local.name.folded })
            .map { it.first.item }
    }

    /** How well [terms] match every word of the query, or 0 if any word doesn't. */
    private fun score(terms: Terms, query: List<String>): Int {
        var total = 0
        for (word in query) {
            val s = scoreWord(terms, word)
            if (s == 0) return 0
            total += s
        }
        // A query that is the whole name beats one that merely contains it.
        if (query.joinToString(" ") == terms.name.folded) total += 50
        return total
    }

    private fun scoreWord(terms: Terms, w: String): Int {
        val unspaced = w.any(::isUnspacedScript)
        var best = 0
        fun take(s: Int) {
            if (s > best) best = s
        }
        take(matchText(terms.name, w, unspaced, exact = 100, prefix = 80, inside = 50, near = 30))
        for (k in terms.keywords) take(matchText(k, w, unspaced, exact = 70, prefix = 60, inside = 40, near = 25))
        take(matchText(terms.about, w, unspaced, exact = 30, prefix = 20, inside = 0, near = 0))
        return best
    }

    private fun matchText(t: Text, w: String, unspaced: Boolean, exact: Int, prefix: Int, inside: Int, near: Int): Int {
        if (t.folded.isEmpty()) return 0
        if (unspaced) return if (t.folded == w) exact else if (t.folded.startsWith(w)) prefix else if (inside > 0 && w in t.folded) inside else 0
        var best = 0
        for (word in t.words) {
            val s = when {
                word == w -> exact
                word.startsWith(w) -> prefix
                near > 0 && w.length >= 4 && withinOne(word, w) -> near
                near > 0 && w.length >= 4 && word.length > w.length && withinOne(word.substring(0, w.length), w) -> near - 5
                else -> 0
            }
            if (s > best) best = s
        }
        return best
    }

    /** Whether [a] becomes [b] with at most one letter changed, added, removed, or two swapped. */
    internal fun withinOne(a: String, b: String): Boolean {
        if (a == b) return true
        if (kotlin.math.abs(a.length - b.length) > 1) return false
        var i = 0
        while (i < a.length && i < b.length && a[i] == b[i]) i++
        if (a.length == b.length) {
            // A swap of neighbours, or one change.
            if (i + 1 < a.length && a[i] == b[i + 1] && a[i + 1] == b[i] && a.substring(i + 2) == b.substring(i + 2)) return true
            return a.substring(i + 1) == b.substring(i + 1)
        }
        return if (a.length > b.length) a.substring(i + 1) == b.substring(i) else a.substring(i) == b.substring(i + 1)
    }
}

/** Lower case without accents, full-width forms made normal, hiragana made katakana. */
internal fun fold(s: String): String {
    val decomposed = Normalizer.normalize(s.lowercase(Locale.ROOT), Normalizer.Form.NFKD)
    val out = StringBuilder(decomposed.length)
    for (c in decomposed) {
        when {
            // Accents go, but kana voicing marks matter: バ isn't ハ.
            c == '\u3099' || c == '\u309A' -> out.append(c)
            Character.getType(c) == Character.NON_SPACING_MARK.toInt() -> {}
            c in 'ぁ'..'ゖ' -> out.append(c + 0x60)
            else -> out.append(c)
        }
    }
    return Normalizer.normalize(out, Normalizer.Form.NFC)
}

/** Words: runs of letters and digits. A run in a script without spaces stays one word. */
internal fun split(s: String): List<String> =
    s.split(Regex("[^\\p{L}\\p{N}\\u30FC]+")).filter { it.isNotEmpty() }

internal fun isUnspacedScript(c: Char): Boolean {
    val block = Character.UnicodeScript.of(c.code)
    return block == Character.UnicodeScript.HAN || block == Character.UnicodeScript.HIRAGANA ||
        block == Character.UnicodeScript.KATAKANA || block == Character.UnicodeScript.THAI ||
        block == Character.UnicodeScript.LAO || block == Character.UnicodeScript.KHMER ||
        block == Character.UnicodeScript.MYANMAR || c == 'ー'
}
