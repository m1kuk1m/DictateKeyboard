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

import dev.patrickgold.florisboard.dictate.data.mappings.DictateMappings
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import java.util.Base64

class OpenWhisprSyncEngineTest : FunSpec({

    test("reconcileLocalWithMeta detects local deletions as tombstones and merges LWW without resurrection") {
        val t1 = 1_700_000_000_000L
        val t2 = t1 + 60_000L
        val t3 = t2 + 60_000L

        val initial = OpenWhisprSyncEngine.reconcileLocalWithMeta(
            liveWords = listOf("OpenWhispr", "RemoveMe"),
            liveMappings = listOf(DictateMappings.Mapping("我的邮箱", "old@example.com")),
            liveHistory = listOf(SyncHistoryItem(uid = "h1", text = "Hello", createdAt = t1, updatedAt = t1)),
            meta = null,
            now = t1,
            deviceId = "phone",
        )
        val meta = OpenWhisprSyncEngine.toMeta(initial)

        // Phone deletes RemoveMe, edits mapping, adds PhoneTerm
        val localUpdated = OpenWhisprSyncEngine.reconcileLocalWithMeta(
            liveWords = listOf("OpenWhispr", "PhoneTerm"),
            liveMappings = listOf(DictateMappings.Mapping("我的邮箱", "new@example.com")),
            liveHistory = listOf(SyncHistoryItem(uid = "h1", text = "Hello", createdAt = t1, updatedAt = t1)),
            meta = meta,
            now = t2,
            deviceId = "phone",
        )

        // Desktop still had RemoveMe at older timestamp t1, and added DesktopTerm at t3
        val remoteDesktop = OpenWhisprSyncDocument(
            schemaVersion = 1,
            deviceId = "desktop",
            dictionary = listOf(
                SyncDictionaryItem("RemoveMe", updatedAt = t1, deletedAt = null),
                SyncDictionaryItem("DesktopTerm", updatedAt = t3, deletedAt = null),
            ),
            snippets = listOf(
                SyncSnippetItem("我的邮箱", "old@example.com", updatedAt = t1, deletedAt = null),
                SyncSnippetItem("桌面短语", "Desktop Value", updatedAt = t3, deletedAt = null),
            ),
            history = listOf(
                SyncHistoryItem(uid = "h2", text = "From PC", createdAt = t3, updatedAt = t3),
            ),
        )

        val result = OpenWhisprSyncEngine.mergeDocuments(localUpdated, remoteDesktop, now = t3, deviceId = "phone")
        val liveWords = result.merged.dictionary.filter { it.deletedAt == null }.map { it.word }
        // Newest-first ordering aligns mobile's first-100 Gemini vocabulary with desktop's tail-100!
        liveWords shouldContainExactly listOf("DesktopTerm", "PhoneTerm", "OpenWhispr")
        result.merged.dictionary.first { it.word == "RemoveMe" }.deletedAt shouldBe t2

        val mergedSnippets = result.merged.snippets.filter { it.deletedAt == null }.associateBy { it.trigger }
        mergedSnippets["我的邮箱"]?.replacement shouldBe "new@example.com"
        mergedSnippets["桌面短语"]?.replacement shouldBe "Desktop Value"

        result.merged.history.filter { it.deletedAt == null }.map { it.text } shouldContainExactly listOf("From PC", "Hello")
        result.stats.dictionaryAdded shouldBe 1
        result.stats.snippetsAdded shouldBe 1
        result.stats.historyAdded shouldBe 1
    }

    test("GithubSyncClient retries on 409 conflict and merges concurrent remote writes") {
        MockWebServer().use { server ->
            val remoteInitial = OpenWhisprSyncDocument(
                schemaVersion = 1,
                deviceId = "desktop",
                dictionary = listOf(SyncDictionaryItem("Desk1", updatedAt = 1000L)),
            )
            val remoteConcurrent = OpenWhisprSyncDocument(
                schemaVersion = 1,
                deviceId = "desktop",
                dictionary = listOf(
                    SyncDictionaryItem("Desk1", updatedAt = 1000L),
                    SyncDictionaryItem("Desk2", updatedAt = 3000L),
                ),
            )
            fun b64(doc: OpenWhisprSyncDocument) =
                Base64.getEncoder().encodeToString(OpenWhisprSyncEngine.encodeDocument(doc).toByteArray(Charsets.UTF_8))

            // Attempt 1: GET returns sha-1, PUT hits 409
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"sha":"sha-1","encoding":"base64","content":"${b64(remoteInitial)}"}"""))
            server.enqueue(MockResponse().setResponseCode(409).setBody("""{"message":"sha mismatch"}"""))
            // Attempt 2: GET returns sha-2 with Desk2, PUT succeeds
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"sha":"sha-2","encoding":"base64","content":"${b64(remoteConcurrent)}"}"""))
            server.enqueue(MockResponse().setResponseCode(200).setBody("""{"content":{"sha":"sha-3"}}"""))

            var applied: OpenWhisprSyncDocument? = null
            val outcome = runBlocking {
                GithubSyncClient.runSyncLoop(
                    repo = "m1kuk1m/dictate-sync",
                    branch = "main",
                    filePath = "sync-v1.json",
                    token = "pat_test",
                    includeHistory = true,
                    apiBaseUrl = server.url("/").toString(),
                    nowProvider = { 2500L },
                    buildLocal = { now ->
                        OpenWhisprSyncDocument(
                            schemaVersion = 1,
                            deviceId = "phone",
                            dictionary = listOf(SyncDictionaryItem("Phone1", updatedAt = now)),
                        ) to "phone"
                    },
                    applyMerged = { merged, _ -> applied = merged },
                )
            }

            outcome.pushed shouldBe true
            outcome.pulled shouldBe true
            applied!!.dictionary.filter { it.deletedAt == null }.map { it.word } shouldContainExactly
                listOf("Desk2", "Phone1", "Desk1")
        }
    }
})
