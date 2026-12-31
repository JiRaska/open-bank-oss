// SPDX-License-Identifier: Apache-2.0
// Copyright (c) OpenBank contributors. Licensed under the Apache License, Version 2.0.
// See LICENSE in the repository root or https://www.apache.org/licenses/LICENSE-2.0 for details.

package com.openbank.sanctions.domain.model

import java.text.Normalizer
import kotlin.math.max
import kotlin.math.min

/**
 * Name-structure score: how well the individual name PARTS of a screened name align with the
 * parts of a list entry's name, in 0.0–1.0.
 *
 * The candidate search ranks by pg_trgm `word_similarity` over the whole string, which counts
 * shared trigrams and is blind to which part of the name they came from. A shared given name plus
 * the first letters of a surname is therefore enough: `Jiří Raška` scores 0.64 against
 * `Jiří Rathouský`, `Jiří Zlatuška` and `Jüri Ratas` alike — three different people, matched on
 * "Jiří" and "Ra". This score aligns part with part instead, and a part with no counterpart close
 * enough to be a spelling, transliteration or typo variant contributes nothing.
 *
 * Shape of the score:
 *  - every part is compared by Jaro-Winkler, which tolerates the variants a list actually
 *    carries (`Wladimir`/`Vladimir` 0.92, `Muhammad`/`Mohammed` 0.85, `Qadhafi`/`Gaddafi` 0.81)
 *    and rejects different surnames (`Raška`/`Rathouský` 0.63, `Raška`/`Ratas` 0.79);
 *  - parts are paired greedily by best score, each used once, and a pair under [PART_FLOOR]
 *    counts as 0 — "same first name, different surname" is not half a match, it is no match;
 *  - the sum is divided by the SHORTER name's part count, so an omitted middle name or patronymic
 *    (`Vladimir Putin` vs `Vladimir Vladimirovich Putin`) does not dilute a true match.
 *
 * It never raises a candidate's score, and it only removes or lowers one where it has told the
 * names apart clearly (see [decide]): it removes false positives, never adds recall.
 */
object NameTokenScore {

    /** Below this a pair of name parts is treated as two different names. */
    const val PART_FLOOR = 0.80

    /**
     * A screened name of more parts than this is not scored, so scoring work stays bounded. Well
     * above the longest names the lists carry.
     */
    const val MAX_QUERY_PARTS = 64

    /** Best part-aligned score between any of [queryNames] and any of [entryNames]. */
    fun best(queryNames: Collection<String>, entryNames: Collection<String>): Double =
        Query(queryNames).best(entryNames)

    /** [Query.decide] for a single entry. */
    fun decide(
        trigramScore: Double,
        queryNames: Collection<String>,
        entryNames: Collection<String>,
        searchFloor: Double,
        reviewFloor: Double,
        hitFloor: Double,
    ): Double? = Query(queryNames).decide(trigramScore, entryNames, searchFloor, reviewFloor, hitFloor)

    /**
     * Scoring work one request may use, counted in part comparisons. A count and not a time, so the
     * same request always gets the same answer.
     */
    class Work(private var left: Int) {
        /** Set once a candidate was not scored because the work was used up. */
        var exceeded: Boolean = false
            private set

        internal fun take(comparisons: Int): Boolean {
            if (exceeded || comparisons > left) exceeded = true else left -= comparisons
            return !exceeded
        }
    }

    /** What preparing one name of an entry costs, in part comparisons. */
    const val NAME_WORK = 30

    /** The screened side of a comparison, prepared once and scored against many entries. */
    class Query(queryNames: Collection<String>, private val work: Work = Work(Int.MAX_VALUE)) {
        private val spellings = queryNames.flatMap(::variants).distinct().map { it.map(::Part) }

        /** Parts of the longest spelling. */
        val parts: Int = spellings.maxOfOrNull { it.size } ?: 0

        /** Over [MAX_QUERY_PARTS] nothing is scored, so no candidate is removed or lowered. */
        val overPartLimit: Boolean = parts > MAX_QUERY_PARTS

        /**
         * Best part-aligned score against any of [entryNames], over every spelling variant of each
         * name (see [variants]).
         */
        fun best(entryNames: Collection<String>): Double = bestWithin(entryNames, Work(Int.MAX_VALUE)) ?: 0.0

        private fun bestOf(entryName: List<Part>): Double =
            spellings.maxOfOrNull { scoreParts(it, entryName) } ?: 0.0

        /** Null when [work] does not cover this entry. */
        private fun bestWithin(entryNames: Collection<String>, work: Work): Double? {
            if (!work.take(entryNames.size * NAME_WORK)) return null
            val entryVariants = entryNames.flatMap(::variants).distinct()
            val covered = work.take(spellings.sumOf { it.size } * entryVariants.sumOf { it.size })
            return if (covered) entryVariants.maxOfOrNull { bestOf(it.map(::Part)) } ?: 0.0 else null
        }

        /**
         * The deciding score of a trigram candidate, or null when the candidate is no match at all.
         *
         * Fail-closed by construction:
         *  - structure at or above [searchFloor]: the parts confirm the match, result is the lower of
         *    the two scores;
         *  - structure between [reviewFloor] and [searchFloor]: neither confirmed nor refuted, the
         *    trigram score stands — a PAYMENT screen (floor 0.85) never turns a HIT into a
         *    POTENTIAL_HIT its policy would treat as REVIEW, or as CLEAR for an internal transfer;
         *  - otherwise (weak trigram, parts clearly different, e.g. a shared given name with a
         *    different surname): removed.
         *
         * Over all of that: a trigram score at or above [hitFloor] is never removed and never lowered
         * below [hitFloor], whatever the profile. The structure score exists to prune the weak
         * shared-given-name candidates, which sit well under the HIT threshold; above it the
         * whole-string evidence wins, because this scorer under-scores real variants whose short
         * part misses the part floor (`Choe Ryong He`/`Choe Ryong Hae`: trigram 0.857, structure
         * 0.67). Demoting those on CUSTOMER turned a HIT into a review item.
         */
        fun decide(
            trigramScore: Double,
            entryNames: Collection<String>,
            searchFloor: Double,
            reviewFloor: Double,
            hitFloor: Double,
        ): Double? {
            if (overPartLimit) return trigramScore
            // Not scored is not refuted: the candidate stays, and [Work.exceeded] tells the caller.
            val structure = bestWithin(entryNames, work) ?: return trigramScore
            val decided = when {
                structure >= searchFloor -> min(trigramScore, structure)
                structure >= reviewFloor -> trigramScore
                else -> null
            }
            return if (trigramScore >= hitFloor) max(decided ?: hitFloor, hitFloor) else decided
        }
    }

    /**
     * Lower-cased, diacritic-free name parts. Apostrophes join (`sa'idi` is one part), any other
     * punctuation separates and [NOISE] words are dropped — unless that leaves nothing, in which
     * case every part is kept (`Abu Abd` is a name, not noise). A short vowel-less part is a run
     * of initials and splits into them (`VV` → `v`, `v`).
     */
    fun parts(name: String): List<String> {
        val all = NameTokens.tokens(name)
        val meaningful = all.filter { it !in NOISE }.ifEmpty { all }
        return NameTokens.expandInitials(meaningful)
    }

    /**
     * The spellings a name is scored under: [parts], and the same tokens with every particle
     * fused onto the part that follows it. Lists write particles both ways — `bin Laden` and
     * `Binladen`, `Abd el Aziz` and `Abdelaziz`, `de la Cruz` and `Delacruz` — and dropping the
     * particle from one side only leaves the other side's fused part with no counterpart.
     */
    internal fun variants(name: String): List<List<String>> {
        val all = NameTokens.tokens(name)
        val fused = mutableListOf<String>()
        val pending = StringBuilder()
        for (t in all) {
            pending.append(t)
            if (t !in NOISE) {
                fused += pending.toString()
                pending.clear()
            }
        }
        if (pending.isNotEmpty()) fused += pending.toString()
        return listOf(parts(name), NameTokens.expandInitials(fused)).filter { it.isNotEmpty() }.distinct()
    }

    internal const val VOWELS = "aeiou"

    /**
     * Words that say nothing about who a person is: honorifics, generational suffixes, and the
     * articles and kinship particles list entries spell inconsistently (`al-`, `bin`, `ibn`, `abu`,
     * `van`, `de`) — kept, they would align with each other and pass as a matching part.
     */
    private val NOISE = setOf(
        "mr", "mrs", "ms", "dr", "ing", "mgr", "jr", "sr", "ii", "iii", "iv",
        "al", "el", "bin", "ibn", "bint", "ben", "abu", "abd",
        "van", "von", "de", "der", "da", "di", "du", "la", "le", "del",
    )

    /** What a pair of parts scores when only their consonant skeleton agrees, or an initial. */
    private const val PHONETIC_SCORE = 0.90
    private const val INITIAL_SCORE = 0.85

    /** A name part with what every comparison of it needs, so that it is derived once. */
    private class Part(val text: String) {
        val skeleton = skeleton(text)

        /** Without a fused Arabic article; this part itself when it has none. */
        val bare: Part = withoutArticle(text).let { if (it == text) this else Part(it) }
    }

    /**
     * Two parts' similarity. Jaro-Winkler first; then two cheap rescues for what it scores badly:
     * transliterations that keep the consonants (`adanov`/`adnuf`, `hammam`/`humam`, `wez`/`wazz`)
     * and an initial standing for a name (`j` for `jiri`).
     */
    private fun partScore(a: Part, b: Part): Double {
        // A fused Arabic article (`alghamdi` vs `ghamdi`) is tried as an alternative, never
        // imposed: stripping it unconditionally turned `alexei`/`aleksey` (0.82) into
        // `exei`/`eksey` (0.67) and lost the most common Russian given names.
        val s = rawPartScore(a, b)
        return if (a.bare !== a || b.bare !== b) max(s, rawPartScore(a.bare, b.bare)) else s
    }

    private fun withoutArticle(part: String): String =
        if (part.length > ARTICLE_LENGTH + 2 && (part.startsWith("al") || part.startsWith("el"))) {
            part.drop(ARTICLE_LENGTH)
        } else {
            part
        }

    private const val ARTICLE_LENGTH = 2

    private fun rawPartScore(a: Part, b: Part): Double {
        var s = JaroWinkler.similarity(a.text, b.text)
        if (a.skeleton.length >= 2 && a.skeleton == b.skeleton) s = max(s, PHONETIC_SCORE)
        if ((a.text.length == 1 || b.text.length == 1) && a.text[0] == b.text[0]) s = max(s, INITIAL_SCORE)
        return s
    }

    /** Consonant skeleton with common transliteration pairs folded together and repeats collapsed. */
    internal fun skeleton(part: String): String {
        val folded = part.replace("ph", "f").replace("kh", "k").replace("sh", "s").replace("ch", "k")
            .map { SKELETON_FOLD[it] ?: it }
            .filter { it !in VOWELS }
        val out = StringBuilder()
        for (c in folded) if (out.isEmpty() || out.last() != c) out.append(c)
        return out.toString()
    }

    private val SKELETON_FOLD = mapOf(
        'w' to 'f',
        'v' to 'f',
        'q' to 'k',
        'c' to 'k',
        'g' to 'k',
        'z' to 's',
        'j' to 'i',
        'y' to 'i',
    )

    internal fun score(a: List<String>, b: List<String>): Double = scoreParts(a.map(::Part), b.map(::Part))

    /** Pairs the best-scoring parts first; of equal scores the earlier pair wins. */
    private fun scoreParts(a: List<Part>, b: List<Part>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val scores = DoubleArray(a.size * b.size) { partScore(a[it / b.size], b[it % b.size]) }
        val pairs = min(a.size, b.size)
        var sum = 0.0
        repeat(pairs) {
            var best = 0
            for (k in scores.indices) if (scores[k] > scores[best]) best = k
            if (scores[best] >= PART_FLOOR) sum += scores[best]
            val row = best / b.size
            val column = best % b.size
            for (j in b.indices) scores[row * b.size + j] = USED
            for (i in a.indices) scores[i * b.size + column] = USED
        }
        return sum / pairs
    }

    private const val USED = -1.0
}

/** Normalised tokens of a name: diacritics removed, letters folded, initials expanded. */
internal object NameTokens {
    fun tokens(name: String): List<String> {
        val lower = Normalizer.normalize(name, Normalizer.Form.NFD)
            .replace(COMBINING_MARKS, "")
            .lowercase()
        val folded = StringBuilder()
        for (c in lower) folded.append(LETTER_FOLD[c] ?: c.toString())
        return folded.toString()
            .replace(APOSTROPHES, "")
            .split(SEPARATORS)
            .filter { it.isNotEmpty() }
    }

    fun expandInitials(parts: List<String>): List<String> =
        parts.flatMap { if (isInitials(it)) it.map(Char::toString) else listOf(it) }

    private fun isInitials(part: String): Boolean = part.length in 2..MAX_INITIALS &&
        part !in VOWELLESS_NAMES &&
        part.all { it.isLetter() && it !in NameTokenScore.VOWELS && it != 'y' }

    /** Letters NFD does not decompose, folded to their usual Latin transliteration. */
    private val LETTER_FOLD = mapOf(
        'đ' to "dj",
        'ł' to "l",
        'ø' to "o",
        'ß' to "ss",
        'æ' to "ae",
        'œ' to "oe",
        'þ' to "th",
        'ı' to "i",
    )

    /** Real vowel-less name parts that are not runs of initials. */
    private val VOWELLESS_NAMES = setOf("ng")

    private val COMBINING_MARKS = Regex("\\p{InCombiningDiacriticalMarks}+")
    private val APOSTROPHES = Regex("['\u2019`]")
    private val SEPARATORS = Regex("[^\\p{L}\\p{N}]+")
    private const val MAX_INITIALS = 3
}

/** Jaro-Winkler similarity of two strings, 0.0–1.0. */
internal object JaroWinkler {
    private const val WINKLER_PREFIX = 4
    private const val WINKLER_SCALE = 0.1
    private const val HALF = 2.0
    private const val JARO_TERMS = 3.0

    fun similarity(a: String, b: String): Double {
        val j = jaro(a, b)
        var prefix = 0
        while (prefix < min(WINKLER_PREFIX, min(a.length, b.length)) && a[prefix] == b[prefix]) prefix++
        return j + prefix * WINKLER_SCALE * (1 - j)
    }

    @Suppress("ReturnCount")
    private fun jaro(a: String, b: String): Double {
        if (a == b) return 1.0
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val window = max(0, max(a.length, b.length) / 2 - 1)
        val matchedA = BooleanArray(a.length)
        val matchedB = BooleanArray(b.length)
        var matches = 0
        for (i in a.indices) {
            val from = max(0, i - window)
            val to = min(b.length - 1, i + window)
            for (k in from..to) {
                if (!matchedB[k] && a[i] == b[k]) {
                    matchedA[i] = true
                    matchedB[k] = true
                    matches++
                    break
                }
            }
        }
        if (matches == 0) return 0.0
        val transpositions = transpositions(a, b, matchedA, matchedB)
        val m = matches.toDouble()
        return (m / a.length + m / b.length + (m - transpositions / HALF) / m) / JARO_TERMS
    }

    private fun transpositions(a: String, b: String, matchedA: BooleanArray, matchedB: BooleanArray): Int {
        var count = 0
        var k = 0
        for (i in a.indices) {
            if (!matchedA[i]) continue
            while (!matchedB[k]) k++
            if (a[i] != b[k]) count++
            k++
        }
        return count
    }
}
