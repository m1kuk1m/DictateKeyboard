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
import dev.patrickgold.florisboard.dictate.dictateProxyConfig
import dev.patrickgold.florisboard.dictate.provider.ProxyConfig
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.Credentials
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.Proxy
import java.net.URLEncoder
import java.time.Instant
import java.util.Base64
import java.util.concurrent.TimeUnit

data class GithubRepoRef(
    val owner: String,
    val repo: String,
) {
    val fullName: String get() = "$owner/$repo"
}

data class GithubConnectionResult(
    val repo: String,
    val branch: String,
    val isPrivate: Boolean,
    val fileExists: Boolean,
)

data class GithubSyncOutcome(
    val repo: String,
    val branch: String,
    val filePath: String,
    val syncedAt: String,
    val pushed: Boolean,
    val pulled: Boolean,
    val stats: SyncMergeStats,
)

class GithubSyncException(
    message: String,
    val httpStatus: Int? = null,
    val isConflict: Boolean = false,
) : IOException(message)

@Serializable
private data class GithubRepoDto(
    val private: Boolean = false,
    @SerialName("default_branch") val defaultBranch: String = "main",
)

@Serializable
private data class GithubContentsGetDto(
    val sha: String? = null,
    val content: String? = null,
    val encoding: String? = null,
    @SerialName("download_url") val downloadUrl: String? = null,
)

@Serializable
private data class GithubContentsPutRequestDto(
    val message: String,
    val content: String,
    val branch: String,
    val sha: String? = null,
)

@Serializable
private data class GithubErrorDto(
    val message: String? = null,
)

/**
 * GitHub Contents API sync client for `ow-sync-v1.json` (Option 2B).
 * Reuses DictateKeyboard's outbound proxy settings and performs SHA-based optimistic locking with
 * automatic retry on `409 Conflict`.
 */
object GithubSyncClient {
    private const val DEFAULT_API_BASE = "https://api.github.com"
    private const val MAX_CONFLICT_RETRIES = 3
    private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    private val wireJson = Json { ignoreUnknownKeys = true; encodeDefaults = false }
    private val syncMutex = Mutex()
    private val autoScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var autoSyncJob: Job? = null

    fun parseRepo(input: String): GithubRepoRef {
        val cleaned = input.trim()
            .removePrefix("https://github.com/")
            .removePrefix("http://github.com/")
            .removeSuffix(".git")
            .trim('/')
        val parts = cleaned.split('/')
        val valid = Regex("^[A-Za-z0-9_.-]+$")
        if (parts.size != 2 || !valid.matches(parts[0]) || !valid.matches(parts[1])) {
            throw IllegalArgumentException("Invalid repository format. Expected \"owner/repo\".")
        }
        return GithubRepoRef(parts[0], parts[1])
    }

    fun normalizeFilePath(path: String): String =
        path.trim().trimStart('/').ifEmpty { "sync-v1.json" }

    private fun encodePath(path: String): String =
        normalizeFilePath(path).split('/').joinToString("/") { segment ->
            URLEncoder.encode(segment, "UTF-8").replace("+", "%20")
        }

    fun buildClient(proxy: ProxyConfig? = null): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(30, TimeUnit.SECONDS)
        if (proxy != null) {
            builder.proxy(proxy.toJavaProxy())
            if (proxy.type == Proxy.Type.HTTP && proxy.hasCredentials) {
                builder.proxyAuthenticator { _, response ->
                    response.request.newBuilder()
                        .header("Proxy-Authorization", Credentials.basic(proxy.username.orEmpty(), proxy.password.orEmpty()))
                        .build()
                }
            }
        }
        return builder.build()
    }

    private fun Request.Builder.withGithubHeaders(token: String): Request.Builder = apply {
        header("Accept", "application/vnd.github+json")
        header("Authorization", "Bearer $token")
        header("X-GitHub-Api-Version", "2022-11-28")
        header("User-Agent", "DictateKeyboard-OpenWhispr-Sync/1.0")
    }

    private fun parseError(status: Int, body: String): String {
        val msg = runCatching { wireJson.decodeFromString<GithubErrorDto>(body).message }.getOrNull()
        return if (!msg.isNullOrBlank()) "$status: $msg" else "$status${if (body.isNotBlank()) ": ${body.take(180)}" else ""}"
    }

    suspend fun testConnection(
        repo: String,
        branch: String,
        filePath: String,
        token: String,
        proxy: ProxyConfig? = null,
        apiBaseUrl: String = DEFAULT_API_BASE,
    ): GithubConnectionResult = withContext(Dispatchers.IO) {
        val ref = parseRepo(repo)
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) throw GithubSyncException("GitHub Personal Access Token is required.")

        val client = buildClient(proxy)
        val base = apiBaseUrl.trimEnd('/')
        val repoReq = Request.Builder()
            .url("$base/repos/${ref.owner}/${ref.repo}")
            .withGithubHeaders(trimmedToken)
            .get()
            .build()
        val repoInfo = client.newCall(repoReq).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw GithubSyncException("Repository check failed (${parseError(resp.code, body)})", resp.code)
            }
            wireJson.decodeFromString<GithubRepoDto>(body)
        }

        val targetBranch = branch.trim().ifEmpty { repoInfo.defaultBranch.ifEmpty { "main" } }
        val encodedBranch = URLEncoder.encode(targetBranch, "UTF-8")
        val fileReq = Request.Builder()
            .url("$base/repos/${ref.owner}/${ref.repo}/contents/${encodePath(filePath)}?ref=$encodedBranch")
            .withGithubHeaders(trimmedToken)
            .get()
            .build()
        val fileExists = client.newCall(fileReq).execute().use { resp ->
            when (resp.code) {
                200 -> true
                404 -> false
                else -> {
                    val body = resp.body?.string().orEmpty()
                    throw GithubSyncException("File check failed (${parseError(resp.code, body)})", resp.code)
                }
            }
        }
        GithubConnectionResult(
            repo = ref.fullName,
            branch = targetBranch,
            isPrivate = repoInfo.private,
            fileExists = fileExists,
        )
    }

    internal data class RemoteFile(
        val exists: Boolean,
        val sha: String?,
        val doc: OpenWhisprSyncDocument?,
    )

    internal fun fetchRemote(
        client: OkHttpClient,
        apiBaseUrl: String,
        ref: GithubRepoRef,
        branch: String,
        filePath: String,
        token: String,
    ): RemoteFile {
        val encodedBranch = URLEncoder.encode(branch, "UTF-8")
        val url = "${apiBaseUrl.trimEnd('/')}/repos/${ref.owner}/${ref.repo}/contents/${encodePath(filePath)}?ref=$encodedBranch"
        val req = Request.Builder().url(url).withGithubHeaders(token).get().build()
        client.newCall(req).execute().use { resp ->
            if (resp.code == 404) return RemoteFile(exists = false, sha = null, doc = null)
            val body = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw GithubSyncException("Failed to fetch remote sync file (${parseError(resp.code, body)})", resp.code)
            }
            val dto = wireJson.decodeFromString<GithubContentsGetDto>(body)
            val rawText = when {
                !dto.content.isNullOrBlank() && dto.encoding == "base64" -> {
                    val cleanB64 = dto.content.replace("\n", "").replace("\r", "")
                    String(Base64.getDecoder().decode(cleanB64), Charsets.UTF_8)
                }
                !dto.downloadUrl.isNullOrBlank() -> {
                    val dlReq = Request.Builder().url(dto.downloadUrl).withGithubHeaders(token).get().build()
                    client.newCall(dlReq).execute().use { dlResp ->
                        val dlBody = dlResp.body?.string().orEmpty()
                        if (!dlResp.isSuccessful) {
                            throw GithubSyncException("Failed to download sync file (${parseError(dlResp.code, dlBody)})", dlResp.code)
                        }
                        dlBody
                    }
                }
                else -> ""
            }
            val doc = if (rawText.isBlank()) OpenWhisprSyncDocument() else OpenWhisprSyncEngine.parseDocument(rawText)
            return RemoteFile(exists = true, sha = dto.sha, doc = doc)
        }
    }

    internal fun putRemote(
        client: OkHttpClient,
        apiBaseUrl: String,
        ref: GithubRepoRef,
        branch: String,
        filePath: String,
        token: String,
        sha: String?,
        doc: OpenWhisprSyncDocument,
    ) {
        val normalized = normalizeFilePath(filePath)
        val url = "${apiBaseUrl.trimEnd('/')}/repos/${ref.owner}/${ref.repo}/contents/${encodePath(normalized)}"
        val encoded = Base64.getEncoder().encodeToString(
            OpenWhisprSyncEngine.encodeDocument(doc).toByteArray(Charsets.UTF_8),
        )
        val payload = wireJson.encodeToString(
            GithubContentsPutRequestDto(
                message = "chore(sync): update $normalized from DictateKeyboard",
                content = encoded,
                branch = branch,
                sha = sha,
            ),
        )
        val req = Request.Builder()
            .url(url)
            .withGithubHeaders(token)
            .put(payload.toRequestBody(JSON_MEDIA_TYPE))
            .build()
        client.newCall(req).execute().use { resp ->
            if (resp.code == 409 || resp.code == 422) {
                val body = resp.body?.string().orEmpty()
                throw GithubSyncException("Sync conflict (${parseError(resp.code, body)})", resp.code, isConflict = true)
            }
            if (!resp.isSuccessful) {
                val body = resp.body?.string().orEmpty()
                throw GithubSyncException("Failed to upload sync file (${parseError(resp.code, body)})", resp.code)
            }
        }
    }

    /**
     * Pure testable sync runner decoupled from Android Context.
     */
    internal suspend fun runSyncLoop(
        repo: String,
        branch: String,
        filePath: String,
        token: String,
        includeHistory: Boolean,
        buildLocal: suspend (now: Long) -> Pair<OpenWhisprSyncDocument, String>,
        applyMerged: suspend (merged: OpenWhisprSyncDocument, localChanged: Boolean) -> Unit,
        proxy: ProxyConfig? = null,
        apiBaseUrl: String = DEFAULT_API_BASE,
        nowProvider: () -> Long = { System.currentTimeMillis() },
    ): GithubSyncOutcome = withContext(Dispatchers.IO) {
        val ref = parseRepo(repo)
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) throw GithubSyncException("GitHub Personal Access Token is required.")
        val targetBranch = branch.trim().ifEmpty { "main" }
        val normalizedPath = normalizeFilePath(filePath)
        val client = buildClient(proxy)

        var lastError: Throwable? = null
        for (attempt in 1..MAX_CONFLICT_RETRIES) {
            val now = nowProvider()
            val remote = fetchRemote(client, apiBaseUrl, ref, targetBranch, normalizedPath, trimmedToken)
            val (localDoc, deviceId) = buildLocal(now)
            val result = OpenWhisprSyncEngine.mergeDocuments(
                localDoc = localDoc,
                remoteDoc = remote.doc,
                includeHistory = includeHistory,
                now = now,
                deviceId = deviceId,
            )

            var pushed = false
            if (!remote.exists || result.remoteChanged) {
                try {
                    putRemote(client, apiBaseUrl, ref, targetBranch, normalizedPath, trimmedToken, remote.sha, result.merged)
                    pushed = true
                } catch (e: GithubSyncException) {
                    if (e.isConflict && attempt < MAX_CONFLICT_RETRIES) {
                        lastError = e
                        continue
                    }
                    throw e
                }
            }

            applyMerged(result.merged, result.localChanged)
            return@withContext GithubSyncOutcome(
                repo = ref.fullName,
                branch = targetBranch,
                filePath = normalizedPath,
                syncedAt = Instant.ofEpochMilli(now).toString(),
                pushed = pushed,
                pulled = result.localChanged,
                stats = result.stats,
            )
        }
        throw lastError ?: GithubSyncException("Sync failed after conflict retries")
    }

    suspend fun syncNow(
        context: Context,
        prefs: FlorisPreferenceModel,
        repoOverride: String? = null,
        branchOverride: String? = null,
        filePathOverride: String? = null,
        tokenOverride: String? = null,
        includeHistoryOverride: Boolean? = null,
    ): GithubSyncOutcome = syncMutex.withLock {
        val appContext = context.applicationContext
        val repo = (repoOverride ?: prefs.dictate.syncGithubRepo.get()).trim()
        val branch = (branchOverride ?: prefs.dictate.syncGithubBranch.get()).trim().ifEmpty { "main" }
        val filePath = normalizeFilePath(filePathOverride ?: prefs.dictate.syncGithubFilePath.get())
        val token = (tokenOverride ?: prefs.dictate.syncGithubToken.get()).trim()
        val includeHistory = includeHistoryOverride ?: prefs.dictate.syncIncludeHistory.get()
        val proxy = prefs.dictate.dictateProxyConfig()

        try {
            val outcome = runSyncLoop(
                repo = repo,
                branch = branch,
                filePath = filePath,
                token = token,
                includeHistory = includeHistory,
                proxy = proxy,
                buildLocal = { now ->
                    val (doc, meta) = OpenWhisprSyncStorage.buildLocalDocument(appContext, prefs, includeHistory, now)
                    doc to meta.deviceId
                },
                applyMerged = { merged, localChanged ->
                    if (localChanged) {
                        OpenWhisprSyncStorage.applyMergedDocument(appContext, prefs, merged, includeHistory)
                    } else {
                        OpenWhisprSyncStorage.saveMeta(appContext, OpenWhisprSyncEngine.toMeta(merged))
                    }
                },
            )
            val s = outcome.stats
            prefs.dictate.syncLastAt.set(outcome.syncedAt)
            prefs.dictate.syncLastStatus.set(
                "OK · Dict ${s.dictionaryTotal} (+${s.dictionaryAdded}/-${s.dictionaryRemoved}), " +
                    "Mappings ${s.snippetsTotal} (+${s.snippetsAdded}/-${s.snippetsRemoved}), " +
                    "History ${s.historyTotal} (+${s.historyAdded})",
            )
            outcome
        } catch (e: Throwable) {
            prefs.dictate.syncLastStatus.set("Error: ${e.message ?: e.javaClass.simpleName}")
            throw e
        }
    }

    /**
     * Debounced background sync trigger called after dictations or vocabulary/mapping edits when auto-sync
     * is enabled. Failures are swallowed so keyboard operation is never disrupted.
     */
    fun scheduleAutoSync(context: Context, prefs: FlorisPreferenceModel, delayMs: Long = 4000L) {
        if (!prefs.dictate.syncAutoEnabled.get()) return
        if (prefs.dictate.syncGithubRepo.get().isBlank() || prefs.dictate.syncGithubToken.get().isBlank()) return
        val appContext = context.applicationContext
        autoSyncJob?.cancel()
        autoSyncJob = autoScope.launch {
            delay(delayMs)
            runCatching { syncNow(appContext, prefs) }
        }
    }
}
