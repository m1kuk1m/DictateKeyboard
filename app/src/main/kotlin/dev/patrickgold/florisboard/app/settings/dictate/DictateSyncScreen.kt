/*
 * Copyright (C) 2026 DevEmperor (Dictate)
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 */

package dev.patrickgold.florisboard.app.settings.dictate

import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.FileDownload
import androidx.compose.material.icons.filled.FileUpload
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import dev.patrickgold.florisboard.R
import dev.patrickgold.florisboard.app.FlorisPreferenceStore
import dev.patrickgold.florisboard.dictate.dictateProxyConfig
import dev.patrickgold.florisboard.dictate.sync.GithubSyncClient
import dev.patrickgold.florisboard.dictate.sync.OpenWhisprSyncEngine
import dev.patrickgold.florisboard.dictate.sync.OpenWhisprSyncStorage
import dev.patrickgold.florisboard.lib.compose.FlorisScreen
import dev.patrickgold.jetpref.datastore.model.collectAsState
import dev.patrickgold.jetpref.datastore.ui.Preference
import dev.patrickgold.jetpref.datastore.ui.PreferenceGroup
import dev.patrickgold.jetpref.datastore.ui.SwitchPreference
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.florisboard.lib.compose.stringRes
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun DictateSyncScreen() = FlorisScreen {
    title = stringRes(R.string.dictate__sync_title)
    previewFieldVisible = false
    iconSpaceReserved = true

    val prefs by FlorisPreferenceStore
    val context = LocalContext.current
    val scope = rememberCoroutineScope()

    val savedRepo by prefs.dictate.syncGithubRepo.collectAsState()
    val savedBranch by prefs.dictate.syncGithubBranch.collectAsState()
    val savedPath by prefs.dictate.syncGithubFilePath.collectAsState()
    val savedToken by prefs.dictate.syncGithubToken.collectAsState()
    val includeHistory by prefs.dictate.syncIncludeHistory.collectAsState()
    val lastAt by prefs.dictate.syncLastAt.collectAsState()
    val lastStatus by prefs.dictate.syncLastStatus.collectAsState()

    var repoInput by remember { mutableStateOf(savedRepo) }
    var branchInput by remember { mutableStateOf(savedBranch) }
    var pathInput by remember { mutableStateOf(savedPath) }
    var tokenInput by remember { mutableStateOf(savedToken) }
    var showToken by remember { mutableStateOf(false) }
    var busyAction by remember { mutableStateOf<String?>(null) }
    var statusMessage by remember { mutableStateOf<String?>(null) }
    var statusIsError by remember { mutableStateOf(false) }

    LaunchedEffect(savedRepo) { if (repoInput.isEmpty() && savedRepo.isNotEmpty()) repoInput = savedRepo }
    LaunchedEffect(savedBranch) { if (branchInput.isEmpty() && savedBranch.isNotEmpty()) branchInput = savedBranch }
    LaunchedEffect(savedPath) { if (pathInput.isEmpty() && savedPath.isNotEmpty()) pathInput = savedPath }
    LaunchedEffect(savedToken) { if (tokenInput.isEmpty() && savedToken.isNotEmpty()) tokenInput = savedToken }

    val exportLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyAction = "export"
            statusMessage = null
            runCatching {
                val doc = withContext(Dispatchers.IO) {
                    OpenWhisprSyncStorage.exportLocalDocument(context, prefs, includeHistory)
                }
                val encoded = OpenWhisprSyncEngine.encodeDocument(doc)
                withContext(Dispatchers.IO) {
                    context.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(encoded.toByteArray(Charsets.UTF_8))
                    } ?: error("Unable to open target file")
                }
                doc
            }.onSuccess { doc ->
                val dictCount = doc.dictionary.count { it.deletedAt == null }
                val snipCount = doc.snippets.count { it.deletedAt == null }
                val histCount = doc.history.count { it.deletedAt == null }
                statusIsError = false
                statusMessage = context.getString(R.string.dictate__sync_export_ok)
                    .replace("{dict}", dictCount.toString())
                    .replace("{mappings}", snipCount.toString())
                    .replace("{history}", histCount.toString())
            }.onFailure { err ->
                statusIsError = true
                statusMessage = err.message ?: err.javaClass.simpleName
            }
            busyAction = null
        }
    }

    val importLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyAction = "import"
            statusMessage = null
            runCatching {
                val raw = withContext(Dispatchers.IO) {
                    context.contentResolver.openInputStream(uri)?.use { input ->
                        input.bufferedReader(Charsets.UTF_8).readText()
                    } ?: error("Unable to read selected file")
                }
                withContext(Dispatchers.IO) {
                    OpenWhisprSyncStorage.importAndMerge(context, prefs, raw, includeHistory)
                }
            }.onSuccess { res ->
                val s = res.stats
                statusIsError = false
                statusMessage = context.getString(R.string.dictate__sync_merge_ok)
                    .replace("{dictTotal}", s.dictionaryTotal.toString())
                    .replace("{dictAdded}", s.dictionaryAdded.toString())
                    .replace("{dictRemoved}", s.dictionaryRemoved.toString())
                    .replace("{mapTotal}", s.snippetsTotal.toString())
                    .replace("{mapAdded}", s.snippetsAdded.toString())
                    .replace("{mapRemoved}", s.snippetsRemoved.toString())
                    .replace("{histTotal}", s.historyTotal.toString())
                    .replace("{histAdded}", s.historyAdded.toString())
            }.onFailure { err ->
                statusIsError = true
                statusMessage = err.message ?: err.javaClass.simpleName
            }
            busyAction = null
        }
    }

    suspend fun persistGithubInputs() {
        prefs.dictate.syncGithubRepo.set(repoInput.trim())
        prefs.dictate.syncGithubBranch.set(branchInput.trim().ifEmpty { "main" })
        prefs.dictate.syncGithubFilePath.set(pathInput.trim().ifEmpty { "sync-v1.json" })
        prefs.dictate.syncGithubToken.set(tokenInput.trim())
    }

    content {
        SwitchPreference(
            prefs.dictate.syncIncludeHistory,
            icon = Icons.Default.History,
            title = stringRes(R.string.dictate__sync_include_history_title),
            summary = stringRes(R.string.dictate__sync_include_history_summary),
        )

        PreferenceGroup(title = stringRes(R.string.dictate__sync_manual_group)) {
            Preference(
                icon = Icons.Default.FileUpload,
                title = stringRes(R.string.dictate__sync_export_title),
                summary = stringRes(R.string.dictate__sync_export_summary),
                onClick = {
                    if (busyAction != null) return@Preference
                    val date = SimpleDateFormat("yyyy-MM-dd", Locale.US).format(Date())
                    exportLauncher.launch("openwhispr-sync-$date.json")
                },
            )
            Preference(
                icon = Icons.Default.FileDownload,
                title = stringRes(R.string.dictate__sync_import_title),
                summary = stringRes(R.string.dictate__sync_import_summary),
                onClick = {
                    if (busyAction != null) return@Preference
                    importLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                },
            )
        }

        PreferenceGroup(title = stringRes(R.string.dictate__sync_github_group)) {
            SwitchPreference(
                prefs.dictate.syncAutoEnabled,
                icon = Icons.Default.CloudSync,
                title = stringRes(R.string.dictate__sync_auto_title),
                summary = stringRes(R.string.dictate__sync_auto_summary),
            )

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                OutlinedTextField(
                    value = repoInput,
                    onValueChange = { repoInput = it },
                    label = { Text(stringRes(R.string.dictate__sync_repo_label)) },
                    placeholder = { Text("m1kuk1m/dictate-sync") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedTextField(
                        value = branchInput,
                        onValueChange = { branchInput = it },
                        label = { Text(stringRes(R.string.dictate__sync_branch_label)) },
                        placeholder = { Text("main") },
                        singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    OutlinedTextField(
                        value = pathInput,
                        onValueChange = { pathInput = it },
                        label = { Text(stringRes(R.string.dictate__sync_filepath_label)) },
                        placeholder = { Text("sync-v1.json") },
                        singleLine = true,
                        modifier = Modifier.weight(1.4f),
                    )
                }
                OutlinedTextField(
                    value = tokenInput,
                    onValueChange = { tokenInput = it },
                    label = { Text(stringRes(R.string.dictate__sync_token_label)) },
                    placeholder = { Text("github_pat_...") },
                    singleLine = true,
                    visualTransformation = if (showToken) VisualTransformation.None else PasswordVisualTransformation(),
                    trailingIcon = {
                        IconButton(onClick = { showToken = !showToken }) {
                            Icon(
                                imageVector = if (showToken) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = null,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        enabled = busyAction == null && repoInput.isNotBlank() && tokenInput.isNotBlank(),
                        onClick = {
                            scope.launch {
                                busyAction = "test"
                                statusMessage = null
                                persistGithubInputs()
                                runCatching {
                                    GithubSyncClient.testConnection(
                                        repo = repoInput.trim(),
                                        branch = branchInput.trim().ifEmpty { "main" },
                                        filePath = pathInput.trim().ifEmpty { "sync-v1.json" },
                                        token = tokenInput.trim(),
                                        proxy = prefs.dictate.dictateProxyConfig(),
                                    )
                                }.onSuccess { res ->
                                    statusIsError = false
                                    val fileState = context.getString(
                                        if (res.fileExists) R.string.dictate__sync_file_found
                                        else R.string.dictate__sync_file_will_create,
                                    )
                                    statusMessage = "${res.repo} (${res.branch}) · $fileState"
                                }.onFailure { err ->
                                    statusIsError = true
                                    statusMessage = err.message ?: err.javaClass.simpleName
                                }
                                busyAction = null
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringRes(R.string.dictate__sync_test_btn))
                    }

                    Button(
                        enabled = busyAction == null && repoInput.isNotBlank() && tokenInput.isNotBlank(),
                        onClick = {
                            scope.launch {
                                busyAction = "sync"
                                statusMessage = null
                                persistGithubInputs()
                                runCatching {
                                    GithubSyncClient.syncNow(
                                        context = context,
                                        prefs = prefs,
                                        repoOverride = repoInput.trim(),
                                        branchOverride = branchInput.trim().ifEmpty { "main" },
                                        filePathOverride = pathInput.trim().ifEmpty { "sync-v1.json" },
                                        tokenOverride = tokenInput.trim(),
                                        includeHistoryOverride = includeHistory,
                                    )
                                }.onSuccess { outcome ->
                                    val s = outcome.stats
                                    statusIsError = false
                                    statusMessage = context.getString(R.string.dictate__sync_merge_ok)
                                        .replace("{dictTotal}", s.dictionaryTotal.toString())
                                        .replace("{dictAdded}", s.dictionaryAdded.toString())
                                        .replace("{dictRemoved}", s.dictionaryRemoved.toString())
                                        .replace("{mapTotal}", s.snippetsTotal.toString())
                                        .replace("{mapAdded}", s.snippetsAdded.toString())
                                        .replace("{mapRemoved}", s.snippetsRemoved.toString())
                                        .replace("{histTotal}", s.historyTotal.toString())
                                        .replace("{histAdded}", s.historyAdded.toString())
                                    Toast.makeText(context, R.string.dictate__sync_done_toast, Toast.LENGTH_SHORT).show()
                                }.onFailure { err ->
                                    statusIsError = true
                                    statusMessage = err.message ?: err.javaClass.simpleName
                                }
                                busyAction = null
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) {
                        if (busyAction == "sync") {
                            CircularProgressIndicator(
                                modifier = Modifier.size(16.dp),
                                strokeWidth = 2.dp,
                                color = MaterialTheme.colorScheme.onPrimary,
                            )
                        } else {
                            Icon(Icons.Default.Sync, contentDescription = null, modifier = Modifier.size(16.dp))
                        }
                        Spacer(Modifier.size(6.dp))
                        Text(stringRes(R.string.dictate__sync_now_btn))
                    }
                }

                if (statusMessage != null || lastStatus.isNotBlank() || lastAt.isNotBlank()) {
                    HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
                    if (lastAt.isNotBlank()) {
                        Text(
                            text = "${stringRes(R.string.dictate__sync_last_at)}: $lastAt",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                    val displayText = statusMessage ?: lastStatus
                    val isErr = if (statusMessage != null) statusIsError else lastStatus.startsWith("Error:")
                    if (displayText.isNotBlank()) {
                        Text(
                            text = displayText,
                            style = MaterialTheme.typography.bodySmall,
                            color = if (isErr) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
            }
        }
    }
}
