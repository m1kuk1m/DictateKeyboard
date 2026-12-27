/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.data.mappings

import dev.patrickgold.florisboard.app.PreferenceJson
import dev.patrickgold.florisboard.lib.devtools.flogError
import dev.patrickgold.jetpref.datastore.model.PreferenceSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * User-defined find-and-replace dictionary (issue #129): a deterministic, on-device substitution applied
 * to the finished transcript right before it is inserted — independent of the AI rewording stage, so it
 * costs no tokens and is exact. This is distinct from `customWords`, which only biases the Whisper prompt.
 *
 * Persisted as a single JetPref `custom` preference (see `AppPrefs.dictate.customMappings`) via
 * [Serializer], mirroring the `ProviderAccounts` pattern. Applied by `DictateController` through [apply].
 */
@Serializable
data class DictateMappings(
    val items: List<Mapping> = emptyList(),
) {
    /**
     * A single replacement rule: every occurrence of [from] in the transcript becomes [to].
     *
     * @param matchCase when true the match is case-sensitive; otherwise case-insensitive (default).
     * @param wholeWord when true (default) only whole-word occurrences match (word boundaries), so
     *   "cat" does not match inside "category". Turn off for phrases, symbols, or substrings.
     */
    @Serializable
    data class Mapping(
        val from: String,
        val to: String,
        val matchCase: Boolean = false,
        val wholeWord: Boolean = true,
    )

    /** Returns a copy with [mapping] appended. */
    fun add(mapping: Mapping): DictateMappings = copy(items = items + mapping)

    /** Returns a copy with the mapping at [index] replaced by [mapping] (no-op if out of range). */
    fun set(index: Int, mapping: Mapping): DictateMappings =
        if (index in items.indices) copy(items = items.toMutableList().apply { this[index] = mapping }) else this

    /** Returns a copy with the mapping at [index] removed (no-op if out of range). */
    fun removeAt(index: Int): DictateMappings =
        if (index in items.indices) copy(items = items.toMutableList().apply { removeAt(index) }) else this

    /**
     * Applies rules to [text] in a single non-overlapping pass with longest-trigger-first priority.
     *
     * Supports CJK and mixed-script boundaries (ported from OpenWhispr):
     * - When [Mapping.wholeWord] is true:
     *   - A trigger edge belonging to an unspaced script (Han/Hiragana/Katakana/Bopomofo/Thai) can match
     *     inside continuous CJK text without requiring whitespace around it.
     *   - A spaced-script edge (Latin, digits, etc.) requires a Unicode boundary: start/end of text,
     *     whitespace, punctuation/symbol, or an adjacent unspaced-script character (so mixed phrases like
     *     "打开Chrome浏览器" match "Chrome" cleanly while "cat" still never matches inside "category").
     * - When [Mapping.wholeWord] is false, the trigger matches anywhere as a literal substring.
     */
    fun apply(text: String): String {
        if (items.isEmpty() || text.isEmpty()) return text
        val active = items
            .withIndex()
            .filter { it.value.from.isNotEmpty() }
            .sortedWith(compareByDescending<IndexedValue<Mapping>> { it.value.from.length }.thenBy { it.index })
            .map { it.value }
        if (active.isEmpty()) return text

        val out = StringBuilder(text.length)
        var pos = 0
        while (pos < text.length) {
            var matched: Mapping? = null
            for (rule in active) {
                val len = rule.from.length
                if (pos + len > text.length) continue
                if (!text.regionMatches(pos, rule.from, 0, len, ignoreCase = !rule.matchCase)) continue
                if (rule.wholeWord && !matchesSmartBoundaries(text, pos, pos + len, rule.from)) continue
                matched = rule
                break
            }
            if (matched != null) {
                out.append(matched.to)
                pos += matched.from.length
            } else {
                out.append(text[pos])
                pos += 1
            }
        }
        return out.toString()
    }

    private fun matchesSmartBoundaries(text: String, start: Int, end: Int, trigger: String): Boolean {
        val firstCp = trigger.codePointAt(0)
        val lastCp = trigger.codePointBefore(trigger.length)
        val leftOk = isUnspacedScript(firstCp) ||
            start == 0 ||
            isBoundaryCodePoint(text.codePointBefore(start))
        if (!leftOk) return false
        return isUnspacedScript(lastCp) ||
            end == text.length ||
            isBoundaryCodePoint(text.codePointAt(end))
    }

    private fun isUnspacedScript(cp: Int): Boolean {
        val script = Character.UnicodeScript.of(cp)
        return script == Character.UnicodeScript.HAN ||
            script == Character.UnicodeScript.HIRAGANA ||
            script == Character.UnicodeScript.KATAKANA ||
            script == Character.UnicodeScript.BOPOMOFO ||
            script == Character.UnicodeScript.THAI
    }

    private fun isBoundaryCodePoint(cp: Int): Boolean {
        if (Character.isWhitespace(cp) || isUnspacedScript(cp)) return true
        return when (Character.getType(cp)) {
            Character.DASH_PUNCTUATION.toInt(),
            Character.START_PUNCTUATION.toInt(),
            Character.END_PUNCTUATION.toInt(),
            Character.CONNECTOR_PUNCTUATION.toInt(),
            Character.OTHER_PUNCTUATION.toInt(),
            Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
            Character.FINAL_QUOTE_PUNCTUATION.toInt(),
            Character.MATH_SYMBOL.toInt(),
            Character.CURRENCY_SYMBOL.toInt(),
            Character.MODIFIER_SYMBOL.toInt(),
            Character.OTHER_SYMBOL.toInt(),
            -> true
            else -> false
        }
    }

    object Serializer : PreferenceSerializer<DictateMappings> {
        private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }

        override fun serialize(value: DictateMappings): String =
            PreferenceJson.encode(json.encodeToString(value))

        override fun deserialize(value: String): DictateMappings = try {
            json.decodeFromString(PreferenceJson.decode(value))
        } catch (e: Exception) {
            flogError { "Failed to deserialize DictateMappings: $e" }
            Empty
        }
    }

    companion object {
        val Empty = DictateMappings(emptyList())
    }
}
