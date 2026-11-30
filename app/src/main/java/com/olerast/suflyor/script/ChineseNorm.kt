package com.olerast.suflyor.script

// Adapted from MeiQianDaRen/voice-teleprompter-android, commit 4c2162869eb2f10c211b94bc68cf001dfe98ee44.

import java.text.Normalizer
import java.util.Locale

/** The Chinese Zipformer emits Han characters, with or without spaces: never split only on whitespace. */
object ChineseNorm : PackRules {
    // Keep measurements together; other Han characters retain one code point per displayed token.
    val WORD = Regex("(?:https?://|www\\.)[^\\s\\p{IsHan}，。！？；]+|" + ChineseReadings.PATTERN + "|[a-zA-Z]+[a-zA-Z0-9._/-]*|\\p{IsHan}|[\\p{L}\\p{N}&&[^\\p{IsHan}]]+(?:['’][\\p{L}&&[^\\p{IsHan}]]+)*")
    val FILLERS = setOf("嗯", "呃", "啊")
    private val FUNCTION = setOf("的", "地", "得", "了", "着", "过", "是", "在", "和", "与", "及", "也", "就", "都")
    private val HAN_SPACES = Regex("(?<=\\p{IsHan})\\s+(?=\\p{IsHan})")

    override val wordRegex: Regex get() = WORD
    override val fillers: Set<String> get() = FILLERS
    override val softFillers: Set<String> = emptySet()
    override val conjunctions: Set<String> = emptySet()
    override val tail: Int get() = 14
    override val history: Int get() = 28
    // Retain the upstream unit for reading-time estimates and the timed scrolling speed.
    override val unitsPerWord: Float get() = 1.7f

    override fun normalizeWord(raw: String): String {
        val normalized = Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase(Locale.ROOT).replace('〇', '零')
        return ChineseReadings.normalize(normalized) ?: normalized
    }

    fun normalizeAt(text: String, offset: Int, raw: String): String {
        val value = Normalizer.normalize(raw, Normalizer.Form.NFKC).lowercase(Locale.ROOT)
        val end = offset + raw.length
        // Synthetic phrase breaks must not change an identifier, clock or duration's spoken meaning.
        val before = text.substring((offset - 32).coerceAtLeast(0), offset).filterNot(Char::isWhitespace).takeLast(16)
        val after = text.substring(end, (end + 32).coerceAtMost(text.length)).filterNot(Char::isWhitespace).take(16)
        return ChineseReadings.inContext(value, before, after) ?: normalizeWord(raw)
    }

    override fun words(text: String): List<String> {
        val source = text.replace(HAN_SPACES, "")
        return WORD.findAll(source).flatMap { match ->
            val norm = normalizeAt(source, match.range.first, match.value)
            if (isHan(norm)) norm.codePoints().toArray().asSequence().map { String(Character.toChars(it)) }
            else if (norm.isNotEmpty()) sequenceOf(norm) else emptySequence()
        }.toList()
    }

    fun isHan(text: String): Boolean = text.isNotEmpty() &&
        text.codePoints().allMatch { Character.UnicodeScript.of(it) == Character.UnicodeScript.HAN }

    override fun isForeign(raw: String): Boolean = !isHan(normalizeWord(raw)) &&
        raw.codePoints().anyMatch { Character.isLetter(it) && Character.UnicodeScript.of(it) != Character.UnicodeScript.HAN }

    override fun weight(norm: String, foreign: Boolean): Float = when {
        foreign || norm.any { it.isDigit() } || norm in FILLERS -> 0f
        norm in FUNCTION -> 0.5f
        else -> 1f
    }

    // Keep the upstream word-list entry point compatible. The new local aligner separately limits homophone edits.
    override fun similarity(a: String, b: String): Float = CharNorm.ZH.similarity(a, b)

    override fun stem(word: String): String = word

    override fun canBePrefix(partial: String): Boolean = false

    override fun prepareHypothesis(hyp: List<String>, vocab: Set<String>, scriptHasDigits: Boolean): List<String> = hyp

    override fun isAbbreviation(word: String): Boolean = false

    /** The same bundled, deterministic Mandarin readings used by the upstream character tracker. */
    internal fun pronunciation(character: String): String? = character.singleOrNull()?.let { CharNorm.pinyinOf(it) }

    /** Insert before the next token; punctuation, original characters and UTF-16 offsets stay recoverable. */
    fun lineBreaks(text: String, maxChars: Int): Set<Int> {
        val notes = Regex("[\\[［][^\\[\\]［］]*[\\]］]").findAll(text).map { it.range }.toList()
        val tokens = WORD.findAll(text).filter { token -> notes.none { token.range.first in it } }.toList()
        val out = linkedSetOf<Int>()
        var count = 0
        for (i in 0 until tokens.lastIndex) {
            count++
            val between = text.substring(tokens[i].range.last + 1, tokens[i + 1].range.first)
            if (count >= maxChars.coerceAtLeast(1) || between.any { it in "。！？.!?…；;，,：:]" }) {
                out += tokens[i + 1].range.first
                count = 0
            }
        }
        return out
    }

    /** Bounded character phrases for cjkchar hotwords; don't boost every common single character. */
    fun biasPhrases(model: ScriptModel): List<String> {
        val out = linkedSetOf<String>()
        val tokens = model.tokens
        for (i in tokens.indices) {
            val phrase = StringBuilder()
            for (j in i until minOf(i + 4, tokens.size)) {
                val t = tokens[j]
                if (!t.spoken || !isHan(t.norm)) break
                if (j > i && model.displayText.substring(tokens[j - 1].end, t.start).any { !it.isWhitespace() }) break
                phrase.append(t.norm)
                val length = phrase.codePointCount(0, phrase.length)
                if (length > 8) break
                if (length >= 2) out += phrase.toString()
            }
            if (out.size >= 1500) break
        }
        return out.take(1500)
    }
}
