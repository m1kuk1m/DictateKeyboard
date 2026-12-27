/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.dictate.sync

import android.content.Context
import dev.patrickgold.florisboard.app.FlorisPreferenceModel
import dev.patrickgold.florisboard.dictate.data.history.DictateHistoryEntry
import dev.patrickgold.florisboard.dictate.data.history.DictateHistorySource
import dev.patrickgold.florisboard.dictate.data.history.DictateHistoryStore
import dev.patrickgold.florisboard.dictate.data.mappings.DictateMappings
import dev.patrickgold.florisboard.dictate.data.prompts.CustomWordList
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.security.MessageDigest
import java.time.Instant
import java.util.UUID

const val OW_SYNC_SCHEMA_VERSION = 1
const val OW_SYNC_DEFAULT_HISTORY_LIMIT = 500
const val OW_SYNC_TOMBSTONE_TTL_MS = 90L * 24L * 60L * 60L * 1000L

@Serializable
data class SyncDictionaryItem(
    val word: String,
    val updatedAt: Long = 0L,
    val deletedAt: Long? = null,
)

@Serializable
data class SyncSnippetItem(
    val trigger: String,
    val replacement: String = "",
    val matchCase: Boolean = false,
    val wholeWord: Boolean = true,
    val updatedAt: Long = 0L,
    val deletedAt: Long? = null,
)

@Serializable
data class SyncHistoryItem(
    val uid: String = "",
    val text: String = "",
    val rawText: String = "",
    val provider: String = "",
    val model: String = "",
    val language: String = "",
    val durationMs: Long = 0L,
    val createdAt: Long = 0L,
    val updatedAt: Long = 0L,
    val deletedAt: Long? = null,
)

@Serializable
data class OpenWhisprSyncDocument(
    val schemaVersion: Int = OW_SYNC_SCHEMA_VERSION,
    val exportedAt: String = "",
    val deviceId: String = "",
    val dictionary: List<SyncDictionaryItem> = emptyList(),
    val snippets: List<SyncSnippetItem> = emptyList(),
    val history: List<SyncHistoryItem> = emptyList(),
)

@Serializable
data class LocalSyncMeta(
    val schemaVersion: Int = OW_SYNC_SCHEMA_VERSION,
    val deviceId: String = "",
    val dictionary: List<SyncDictionaryItem> = emptyList(),
    val snippets: List<SyncSnippetItem> = emptyList(),
    val history: List<SyncHistoryItem> = emptyList(),
)

data class SyncMergeStats(
    val dictionaryTotal: Int,
    val dictionaryAdded: Int,
    val dictionaryRemoved: Int,
    val snippetsTotal: Int,
    val snippetsAdded: Int,
    val snippetsUpdated: Int,
    val snippetsRemoved: Int,
    val historyTotal: Int,
    val historyAdded: Int,
    val historyRemoved: Int,
)

data class SyncMergeResult(
    val merged: OpenWhisprSyncDocument,
    val localChanged: Boolean,
    val remoteChanged: Boolean,
    val stats: SyncMergeStats,
)

/**
 * Pure LWW + tombstone merge engine for `ow-sync-v1.json`, wire-compatible with OpenWhispr desktop's
 * `personalSyncMerge.js`.
 *
 * Dictionary items are sorted newest-first (`updatedAt DESC`) so that writing them back into
 * `prefs.dictate.customWords` places the newest 100 terms at the head of the list — matching
 * OpenWhispr desktop's `.slice(-100)` Gemini `custom_vocabulary` selection.
 */
object OpenWhisprSyncEngine {
    val json = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = true
    }

    private val compactJson = Json {
        ignoreUnknownKeys = true
        encodeDefaults = true
        prettyPrint = false
    }

    fun normalizeWordKey(word: String): String = word.trim().lowercase()

    fun normalizeTriggerKey(trigger: String): String = trigger.trim().lowercase()

    fun stableHistoryUid(uid: String, createdAt: Long, text: String): String {
        val trimmedUid = uid.trim()
        if (trimmedUid.isNotEmpty()) return trimmedUid
        val createdSec = createdAt / 1000L
        val payload = "$createdSec\u0000${text.trim()}"
        val hash = MessageDigest.getInstance("SHA-256")
            .digest(payload.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
            .take(24)
        return "h_$hash"
    }

    fun historyDedupeKey(item: SyncHistoryItem): String {
        val uid = item.uid.trim()
        if (uid.isNotEmpty()) return "uid:$uid"
        val createdSec = item.createdAt / 1000L
        return "ts:$createdSec::${item.text.trim()}"
    }

    private fun effectiveTs(updatedAt: Long, deletedAt: Long?): Long =
        maxOf(updatedAt, deletedAt ?: 0L)

    private fun isDeleted(deletedAt: Long?): Boolean = deletedAt != null && deletedAt > 0L

    private fun pickDict(a: SyncDictionaryItem, b: SyncDictionaryItem): SyncDictionaryItem {
        val ta = effectiveTs(a.updatedAt, a.deletedAt)
        val tb = effectiveTs(b.updatedAt, b.deletedAt)
        if (tb > ta) return b
        if (ta > tb) return a
        val aDel = isDeleted(a.deletedAt)
        val bDel = isDeleted(b.deletedAt)
        return if (aDel && !bDel) b else a
    }

    private fun pickSnippet(a: SyncSnippetItem, b: SyncSnippetItem): SyncSnippetItem {
        val ta = effectiveTs(a.updatedAt, a.deletedAt)
        val tb = effectiveTs(b.updatedAt, b.deletedAt)
        if (tb > ta) return b
        if (ta > tb) return a
        val aDel = isDeleted(a.deletedAt)
        val bDel = isDeleted(b.deletedAt)
        return if (aDel && !bDel) b else a
    }

    private fun pickHistory(a: SyncHistoryItem, b: SyncHistoryItem): SyncHistoryItem {
        val ta = effectiveTs(a.updatedAt, a.deletedAt)
        val tb = effectiveTs(b.updatedAt, b.deletedAt)
        if (tb > ta) return b
        if (ta > tb) return a
        val aDel = isDeleted(a.deletedAt)
        val bDel = isDeleted(b.deletedAt)
        return if (aDel && !bDel) b else a
    }

    private fun sortDictionary(items: List<SyncDictionaryItem>): List<SyncDictionaryItem> =
        items.sortedWith(
            compareByDescending<SyncDictionaryItem> { effectiveTs(it.updatedAt, it.deletedAt) }
                .thenBy { normalizeWordKey(it.word) },
        )

    private fun sortSnippets(items: List<SyncSnippetItem>): List<SyncSnippetItem> =
        items.sortedBy { normalizeTriggerKey(it.trigger) }

    private fun sortHistory(items: List<SyncHistoryItem>): List<SyncHistoryItem> =
        items.sortedWith(
            compareByDescending<SyncHistoryItem> { it.createdAt }
                .thenBy { it.uid },
        )

    fun parseDocument(raw: String): OpenWhisprSyncDocument {
        val parsed = json.decodeFromString<OpenWhisprSyncDocument>(raw)
        if (parsed.schemaVersion > OW_SYNC_SCHEMA_VERSION) {
            throw IllegalArgumentException("Unsupported sync schema version: ${parsed.schemaVersion}")
        }
        val dictMap = LinkedHashMap<String, SyncDictionaryItem>()
        for (rawItem in parsed.dictionary) {
            val word = rawItem.word.trim()
            if (word.isEmpty()) continue
            val clean = rawItem.copy(
                word = word,
                updatedAt = effectiveTs(rawItem.updatedAt, rawItem.deletedAt),
                deletedAt = rawItem.deletedAt?.takeIf { it > 0L },
            )
            val key = normalizeWordKey(word)
            dictMap[key] = dictMap[key]?.let { pickDict(it, clean) } ?: clean
        }

        val snipMap = LinkedHashMap<String, SyncSnippetItem>()
        for (rawItem in parsed.snippets) {
            val trigger = rawItem.trigger.trim()
            if (trigger.isEmpty()) continue
            val del = rawItem.deletedAt?.takeIf { it > 0L }
            if (del == null && rawItem.replacement.isBlank()) continue
            val clean = rawItem.copy(
                trigger = trigger,
                updatedAt = effectiveTs(rawItem.updatedAt, del),
                deletedAt = del,
            )
            val key = normalizeTriggerKey(trigger)
            snipMap[key] = snipMap[key]?.let { pickSnippet(it, clean) } ?: clean
        }

        val histMap = LinkedHashMap<String, SyncHistoryItem>()
        for (rawItem in parsed.history) {
            val text = rawItem.text.trim()
            val del = rawItem.deletedAt?.takeIf { it > 0L }
            if (del == null && text.isEmpty()) continue
            val uid = stableHistoryUid(rawItem.uid, rawItem.createdAt, text)
            val clean = rawItem.copy(
                uid = uid,
                text = text,
                updatedAt = maxOf(rawItem.updatedAt, rawItem.createdAt, del ?: 0L),
                deletedAt = del,
            )
            val key = historyDedupeKey(clean)
            histMap[key] = histMap[key]?.let { pickHistory(it, clean) } ?: clean
        }

        return parsed.copy(
            schemaVersion = OW_SYNC_SCHEMA_VERSION,
            dictionary = sortDictionary(dictMap.values.toList()),
            snippets = sortSnippets(snipMap.values.toList()),
            history = sortHistory(histMap.values.toList()),
        )
    }

    fun encodeDocument(doc: OpenWhisprSyncDocument): String = json.encodeToString(doc) + "\n"

    fun reconcileLocalWithMeta(
        liveWords: List<String>,
        liveMappings: List<DictateMappings.Mapping>,
        liveHistory: List<SyncHistoryItem>,
        meta: LocalSyncMeta?,
        includeHistory: Boolean = true,
        historyLimit: Int = OW_SYNC_DEFAULT_HISTORY_LIMIT,
        now: Long = System.currentTimeMillis(),
        deviceId: String = meta?.deviceId.orEmpty(),
    ): OpenWhisprSyncDocument {
        val prevDict = (meta?.dictionary.orEmpty()).associateBy { normalizeWordKey(it.word) }
        val prevSnippets = (meta?.snippets.orEmpty()).associateBy { normalizeTriggerKey(it.trigger) }
        val prevHistory = (meta?.history.orEmpty()).associateBy { historyDedupeKey(it) }

        // 1. Dictionary
        val nextDict = LinkedHashMap<String, SyncDictionaryItem>()
        val seenDict = HashSet<String>()
        for (rawWord in liveWords) {
            val word = rawWord.trim()
            if (word.isEmpty()) continue
            val key = normalizeWordKey(word)
            if (!seenDict.add(key)) continue
            val prev = prevDict[key]
            nextDict[key] = if (prev == null || isDeleted(prev.deletedAt) || prev.word != word) {
                SyncDictionaryItem(word = word, updatedAt = now, deletedAt = null)
            } else {
                prev.copy(word = word, deletedAt = null)
            }
        }
        for ((key, prev) in prevDict) {
            if (key in seenDict) continue
            nextDict[key] = if (isDeleted(prev.deletedAt)) {
                prev
            } else {
                prev.copy(updatedAt = now, deletedAt = now)
            }
        }

        // 2. Snippets / Mappings
        val nextSnip = LinkedHashMap<String, SyncSnippetItem>()
        val seenSnip = HashSet<String>()
        for (m in liveMappings) {
            val trigger = m.from.trim()
            if (trigger.isEmpty() || m.to.isBlank()) continue
            val key = normalizeTriggerKey(trigger)
            if (!seenSnip.add(key)) continue
            val prev = prevSnippets[key]
            val changed = prev == null ||
                isDeleted(prev.deletedAt) ||
                prev.trigger != trigger ||
                prev.replacement != m.to ||
                prev.matchCase != m.matchCase ||
                prev.wholeWord != m.wholeWord
            nextSnip[key] = SyncSnippetItem(
                trigger = trigger,
                replacement = m.to,
                matchCase = m.matchCase,
                wholeWord = m.wholeWord,
                updatedAt = if (changed) now else prev!!.updatedAt,
                deletedAt = null,
            )
        }
        for ((key, prev) in prevSnippets) {
            if (key in seenSnip) continue
            nextSnip[key] = if (isDeleted(prev.deletedAt)) {
                prev
            } else {
                prev.copy(updatedAt = now, deletedAt = now)
            }
        }

        // 3. History
        val nextHist = LinkedHashMap<String, SyncHistoryItem>()
        if (includeHistory) {
            val capped = liveHistory.sortedByDescending { it.createdAt }.take(historyLimit)
            val oldestWindowTs = if (capped.size >= historyLimit) capped.last().createdAt else 0L
            val seenHist = HashSet<String>()
            for (rawItem in capped) {
                val text = rawItem.text.trim()
                if (text.isEmpty()) continue
                val uid = stableHistoryUid(rawItem.uid, rawItem.createdAt, text)
                val clean = rawItem.copy(uid = uid, text = text, deletedAt = null)
                val key = historyDedupeKey(clean)
                if (!seenHist.add(key)) continue
                val prev = prevHistory[key]
                nextHist[key] = if (prev == null || isDeleted(prev.deletedAt) || prev.text != text) {
                    clean.copy(updatedAt = maxOf(clean.updatedAt, clean.createdAt, now), deletedAt = null)
                } else {
                    clean.copy(updatedAt = maxOf(prev.updatedAt, clean.updatedAt, clean.createdAt), deletedAt = null)
                }
            }
            for ((key, prev) in prevHistory) {
                if (key in seenHist) continue
                if (isDeleted(prev.deletedAt)) {
                    nextHist[key] = prev
                } else if (oldestWindowTs > 0L && prev.createdAt < oldestWindowTs) {
                    continue
                } else {
                    nextHist[key] = prev.copy(updatedAt = now, deletedAt = now)
                }
            }
        } else {
            nextHist.putAll(prevHistory)
        }

        return OpenWhisprSyncDocument(
            schemaVersion = OW_SYNC_SCHEMA_VERSION,
            exportedAt = Instant.ofEpochMilli(now).toString(),
            deviceId = deviceId,
            dictionary = sortDictionary(nextDict.values.toList()),
            snippets = sortSnippets(nextSnip.values.toList()),
            history = sortHistory(nextHist.values.toList()),
        )
    }

    private fun semanticDigest(doc: OpenWhisprSyncDocument, includeHistory: Boolean): String {
        val canonical = OpenWhisprSyncDocument(
            schemaVersion = doc.schemaVersion,
            exportedAt = "",
            deviceId = "",
            dictionary = sortDictionary(doc.dictionary),
            snippets = sortSnippets(doc.snippets),
            history = if (includeHistory) sortHistory(doc.history) else emptyList(),
        )
        return compactJson.encodeToString(canonical)
    }

    fun mergeDocuments(
        localDoc: OpenWhisprSyncDocument,
        remoteDoc: OpenWhisprSyncDocument?,
        includeHistory: Boolean = true,
        historyLimit: Int = OW_SYNC_DEFAULT_HISTORY_LIMIT,
        now: Long = System.currentTimeMillis(),
        deviceId: String = localDoc.deviceId,
        tombstoneTtlMs: Long = OW_SYNC_TOMBSTONE_TTL_MS,
    ): SyncMergeResult {
        val remote = remoteDoc ?: OpenWhisprSyncDocument(
            schemaVersion = OW_SYNC_SCHEMA_VERSION,
            exportedAt = Instant.ofEpochMilli(now).toString(),
        )

        val dictMap = LinkedHashMap<String, SyncDictionaryItem>()
        for (item in localDoc.dictionary) dictMap[normalizeWordKey(item.word)] = item
        for (item in remote.dictionary) {
            val k = normalizeWordKey(item.word)
            dictMap[k] = dictMap[k]?.let { pickDict(it, item) } ?: item
        }
        val mergedDict = sortDictionary(
            dictMap.values.filter { !isDeleted(it.deletedAt) || now - (it.deletedAt ?: 0L) <= tombstoneTtlMs },
        )

        val snipMap = LinkedHashMap<String, SyncSnippetItem>()
        for (item in localDoc.snippets) snipMap[normalizeTriggerKey(item.trigger)] = item
        for (item in remote.snippets) {
            val k = normalizeTriggerKey(item.trigger)
            snipMap[k] = snipMap[k]?.let { pickSnippet(it, item) } ?: item
        }
        val mergedSnips = sortSnippets(
            snipMap.values.filter { !isDeleted(it.deletedAt) || now - (it.deletedAt ?: 0L) <= tombstoneTtlMs },
        )

        val mergedHistory = if (includeHistory) {
            val histMap = LinkedHashMap<String, SyncHistoryItem>()
            for (item in localDoc.history) histMap[historyDedupeKey(item)] = item
            for (item in remote.history) {
                val k = historyDedupeKey(item)
                histMap[k] = histMap[k]?.let { pickHistory(it, item) } ?: item
            }
            val pruned = histMap.values.filter { !isDeleted(it.deletedAt) || now - (it.deletedAt ?: 0L) <= tombstoneTtlMs }
            val live = sortHistory(pruned.filter { !isDeleted(it.deletedAt) }).take(historyLimit)
            val tombstones = sortHistory(pruned.filter { isDeleted(it.deletedAt) }).take(historyLimit)
            sortHistory(live + tombstones)
        } else {
            sortHistory(remote.history)
        }

        val merged = OpenWhisprSyncDocument(
            schemaVersion = OW_SYNC_SCHEMA_VERSION,
            exportedAt = Instant.ofEpochMilli(now).toString(),
            deviceId = deviceId.ifBlank { localDoc.deviceId.ifBlank { remote.deviceId } },
            dictionary = mergedDict,
            snippets = mergedSnips,
            history = mergedHistory,
        )

        val localLiveDict = localDoc.dictionary.filter { !isDeleted(it.deletedAt) }.map { normalizeWordKey(it.word) }.toSet()
        val mergedLiveDict = mergedDict.filter { !isDeleted(it.deletedAt) }.map { normalizeWordKey(it.word) }.toSet()
        val dictAdded = mergedLiveDict.count { it !in localLiveDict }
        val dictRemoved = localLiveDict.count { it !in mergedLiveDict }

        val localLiveSnips = localDoc.snippets.filter { !isDeleted(it.deletedAt) }.associateBy { normalizeTriggerKey(it.trigger) }
        val mergedLiveSnips = mergedSnips.filter { !isDeleted(it.deletedAt) }.associateBy { normalizeTriggerKey(it.trigger) }
        var snipsAdded = 0
        var snipsUpdated = 0
        for ((k, item) in mergedLiveSnips) {
            val prev = localLiveSnips[k]
            if (prev == null) snipsAdded++
            else if (prev.replacement != item.replacement || prev.trigger != item.trigger) snipsUpdated++
        }
        val snipsRemoved = localLiveSnips.keys.count { it !in mergedLiveSnips }

        var histAdded = 0
        var histRemoved = 0
        if (includeHistory) {
            val localLiveHist = localDoc.history.filter { !isDeleted(it.deletedAt) }.map { historyDedupeKey(it) }.toSet()
            val mergedLiveHist = mergedHistory.filter { !isDeleted(it.deletedAt) }.map { historyDedupeKey(it) }.toSet()
            histAdded = mergedLiveHist.count { it !in localLiveHist }
            histRemoved = localLiveHist.count { it !in mergedLiveHist }
        }

        val localChanged = semanticDigest(localDoc, includeHistory) != semanticDigest(merged, includeHistory)
        val remoteChanged = semanticDigest(remote, true) != semanticDigest(merged, true)

        return SyncMergeResult(
            merged = merged,
            localChanged = localChanged,
            remoteChanged = remoteChanged,
            stats = SyncMergeStats(
                dictionaryTotal = mergedLiveDict.size,
                dictionaryAdded = dictAdded,
                dictionaryRemoved = dictRemoved,
                snippetsTotal = mergedLiveSnips.size,
                snippetsAdded = snipsAdded,
                snippetsUpdated = snipsUpdated,
                snippetsRemoved = snipsRemoved,
                historyTotal = if (includeHistory) mergedHistory.count { !isDeleted(it.deletedAt) }
                else localDoc.history.count { !isDeleted(it.deletedAt) },
                historyAdded = histAdded,
                historyRemoved = histRemoved,
            ),
        )
    }

    fun toMeta(doc: OpenWhisprSyncDocument): LocalSyncMeta = LocalSyncMeta(
        schemaVersion = OW_SYNC_SCHEMA_VERSION,
        deviceId = doc.deviceId,
        dictionary = doc.dictionary,
        snippets = doc.snippets,
        history = doc.history,
    )
}

/**
 * Android storage adapter bridging [OpenWhisprSyncEngine] with JetPref (`customWords`, `customMappings`),
 * Room (`DictateHistoryStore`), and `filesDir/ow_sync_meta.json`.
 */
object OpenWhisprSyncStorage {
    private const val META_FILE_NAME = "ow_sync_meta.json"

    private fun metaFile(context: Context): File = File(context.applicationContext.filesDir, META_FILE_NAME)

    fun loadMeta(context: Context): LocalSyncMeta {
        val file = metaFile(context)
        if (!file.exists()) {
            return LocalSyncMeta(deviceId = "android-${UUID.randomUUID()}")
        }
        return runCatching {
            val parsed = OpenWhisprSyncEngine.json.decodeFromString<LocalSyncMeta>(file.readText(Charsets.UTF_8))
            if (parsed.deviceId.isBlank()) parsed.copy(deviceId = "android-${UUID.randomUUID()}") else parsed
        }.getOrElse {
            LocalSyncMeta(deviceId = "android-${UUID.randomUUID()}")
        }
    }

    fun saveMeta(context: Context, meta: LocalSyncMeta) {
        val file = metaFile(context)
        val tmp = File(file.parentFile, "$META_FILE_NAME.tmp")
        tmp.writeText(OpenWhisprSyncEngine.json.encodeToString(meta), Charsets.UTF_8)
        if (!tmp.renameTo(file)) {
            file.writeText(tmp.readText(Charsets.UTF_8), Charsets.UTF_8)
            tmp.delete()
        }
    }

    suspend fun buildLocalDocument(
        context: Context,
        prefs: FlorisPreferenceModel,
        includeHistory: Boolean = prefs.dictate.syncIncludeHistory.get(),
        now: Long = System.currentTimeMillis(),
    ): Pair<OpenWhisprSyncDocument, LocalSyncMeta> {
        val meta = loadMeta(context)
        val liveWords = CustomWordList.parse(prefs.dictate.customWords.get())
        val liveMappings = prefs.dictate.customMappings.get().items
        val liveHistory = if (includeHistory) {
            DictateHistoryStore.exportAll(context)
                .filter { !it.failed && it.text.isNotBlank() }
                .take(OW_SYNC_DEFAULT_HISTORY_LIMIT)
                .map { entry ->
                    SyncHistoryItem(
                        uid = OpenWhisprSyncEngine.stableHistoryUid("", entry.createdAt, entry.text),
                        text = entry.text,
                        rawText = entry.originalText,
                        provider = entry.providerId,
                        model = entry.model,
                        language = entry.language,
                        durationMs = entry.durationSecs * 1000L,
                        createdAt = entry.createdAt,
                        updatedAt = entry.createdAt,
                        deletedAt = null,
                    )
                }
        } else {
            emptyList()
        }

        val doc = OpenWhisprSyncEngine.reconcileLocalWithMeta(
            liveWords = liveWords,
            liveMappings = liveMappings,
            liveHistory = liveHistory,
            meta = meta,
            includeHistory = includeHistory,
            now = now,
            deviceId = meta.deviceId,
        )
        return doc to meta
    }

    suspend fun exportLocalDocument(
        context: Context,
        prefs: FlorisPreferenceModel,
        includeHistory: Boolean = prefs.dictate.syncIncludeHistory.get(),
        now: Long = System.currentTimeMillis(),
    ): OpenWhisprSyncDocument {
        val (doc, _) = buildLocalDocument(context, prefs, includeHistory, now)
        saveMeta(context, OpenWhisprSyncEngine.toMeta(doc))
        return doc
    }

    suspend fun applyMergedDocument(
        context: Context,
        prefs: FlorisPreferenceModel,
        merged: OpenWhisprSyncDocument,
        includeHistory: Boolean = prefs.dictate.syncIncludeHistory.get(),
    ) {
        // Live dictionary sorted newest-first so VocabularyField.GEMINI (first 100) matches OpenWhispr desktop!
        val liveWords = merged.dictionary
            .filter { it.deletedAt == null || it.deletedAt <= 0L }
            .map { it.word.trim() }
            .filter { it.isNotEmpty() }
        prefs.dictate.customWords.set(liveWords.joinToString("\n"))

        val liveMappings = merged.snippets
            .filter { (it.deletedAt == null || it.deletedAt <= 0L) && it.trigger.isNotBlank() && it.replacement.isNotBlank() }
            .map {
                DictateMappings.Mapping(
                    from = it.trigger.trim(),
                    to = it.replacement,
                    matchCase = it.matchCase,
                    wholeWord = it.wholeWord,
                )
            }
        prefs.dictate.customMappings.set(DictateMappings(liveMappings))

        if (includeHistory) {
            val existing = DictateHistoryStore.exportAll(context)
            val existingByUid = existing.associateBy {
                OpenWhisprSyncEngine.stableHistoryUid("", it.createdAt, it.text)
            }
            val existingBySecText = existing.associateBy {
                "${it.createdAt / 1000L}::${it.text.trim()}"
            }

            val toInsert = ArrayList<DictateHistoryEntry>()
            for (item in merged.history) {
                val uid = OpenWhisprSyncEngine.stableHistoryUid(item.uid, item.createdAt, item.text)
                val secKey = "${item.createdAt / 1000L}::${item.text.trim()}"
                val match = existingByUid[uid] ?: existingBySecText[secKey]

                if (item.deletedAt != null && item.deletedAt > 0L) {
                    if (match != null && !match.pinned) {
                        DictateHistoryStore.delete(context, match)
                    }
                    continue
                }
                if (match != null || item.text.isBlank()) continue
                toInsert += DictateHistoryEntry(
                    text = item.text,
                    originalText = item.rawText,
                    createdAt = if (item.createdAt > 0L) item.createdAt else System.currentTimeMillis(),
                    providerId = item.provider.ifBlank { "openwhispr" },
                    providerName = item.provider.ifBlank { "OpenWhispr" },
                    model = item.model,
                    language = item.language,
                    durationSecs = (item.durationMs / 1000L).coerceAtLeast(0L),
                    audioPath = null,
                    audioBytes = 0L,
                    source = DictateHistorySource.IMPORT,
                    reworded = item.rawText.isNotBlank() && item.rawText != item.text,
                )
            }
            if (toInsert.isNotEmpty()) {
                DictateHistoryStore.importEntries(context, toInsert, backupAudioDir = null, replace = false)
            }
        }

        saveMeta(context, OpenWhisprSyncEngine.toMeta(merged))
    }

    suspend fun importAndMerge(
        context: Context,
        prefs: FlorisPreferenceModel,
        rawJson: String,
        includeHistory: Boolean = prefs.dictate.syncIncludeHistory.get(),
        now: Long = System.currentTimeMillis(),
    ): SyncMergeResult {
        val remoteDoc = OpenWhisprSyncEngine.parseDocument(rawJson)
        val (localDoc, meta) = buildLocalDocument(context, prefs, includeHistory, now)
        val result = OpenWhisprSyncEngine.mergeDocuments(
            localDoc = localDoc,
            remoteDoc = remoteDoc,
            includeHistory = includeHistory,
            now = now,
            deviceId = meta.deviceId,
        )
        applyMergedDocument(context, prefs, result.merged, includeHistory)
        return result
    }
}
