/*
 * Copyright (c) 2026 Nishant Mishra
 *
 * This file is part of Tomato - a minimalist pomodoro timer for Android.
 *
 * Tomato is free software: you can redistribute it and/or modify it under the terms of the GNU
 * General Public License as published by the Free Software Foundation, either version 3 of the
 * License, or (at your option) any later version.
 *
 * Tomato is distributed in the hope that it will be useful, but WITHOUT ANY WARRANTY; without even
 * the implied warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the GNU General
 * Public License for more details.
 *
 * You should have received a copy of the GNU General Public License along with Tomato.
 * If not, see <https://www.gnu.org/licenses/>.
 */

package org.nsh07.pomodoro.ui.settingsScreen.screens.backupRestore

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme.colorScheme
import androidx.compose.material3.MaterialTheme.typography
import androidx.compose.material3.SegmentedListItem
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.credentials.exceptions.GetCredentialCancellationException
import androidx.credentials.exceptions.NoCredentialException
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.painterResource
import org.jetbrains.compose.resources.stringResource
import org.koin.compose.koinInject
import org.nsh07.pomodoro.sync.CloudSyncManager
import org.nsh07.pomodoro.sync.SyncStatus
import org.nsh07.pomodoro.ui.theme.CustomColors.listItemColors
import org.nsh07.pomodoro.ui.theme.TomatoShapeDefaults.segmentedListItemShapes
import tomato.shared.generated.resources.Res
import tomato.shared.generated.resources.backup
import tomato.shared.generated.resources.cancel
import tomato.shared.generated.resources.cloud_sync
import tomato.shared.generated.resources.cloud_sync_connect
import tomato.shared.generated.resources.cloud_sync_connect_desc
import tomato.shared.generated.resources.cloud_sync_last_synced
import tomato.shared.generated.resources.cloud_sync_never
import tomato.shared.generated.resources.cloud_sync_now
import tomato.shared.generated.resources.cloud_sync_sign_out
import tomato.shared.generated.resources.cloud_sync_sign_out_confirm
import tomato.shared.generated.resources.cloud_sync_synced_msg
import tomato.shared.generated.resources.cloud_sync_syncing
import tomato.shared.generated.resources.restore
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
actual fun CloudSyncSection(onMessage: (String) -> Unit) {
    val syncManager: CloudSyncManager = koinInject()
    val state by syncManager.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val activityContext = remember(context) { context.findActivity() ?: context }
    val scope = rememberCoroutineScope()
    val dateFormat = remember { SimpleDateFormat("MMM dd, yyyy HH:mm", Locale.getDefault()) }

    var showSignOutConfirm by remember { mutableStateOf(false) }

    val syncedMsg = stringResource(Res.string.cloud_sync_synced_msg)
    val neverText = stringResource(Res.string.cloud_sync_never)
    val syncingText = stringResource(Res.string.cloud_sync_syncing)

    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = stringResource(Res.string.cloud_sync),
            style = typography.titleSmall,
            color = colorScheme.primary,
            modifier = Modifier.padding(start = 8.dp, bottom = 8.dp)
        )

        if (!state.isSignedIn) {
            val isBusy = state.status is SyncStatus.Syncing
            SegmentedListItem(
                shapes = segmentedListItemShapes(0, 1),
                colors = listItemColors,
                onClick = {
                    if (!isBusy) {
                        scope.launch {
                            val res = syncManager.signIn(activityContext)
                            res.onFailure { err ->
                                when (err) {
                                    is GetCredentialCancellationException -> Unit
                                    is NoCredentialException -> onMessage(
                                        "No Google account found on this device. Add a Google account in device settings and try again."
                                    )
                                    else -> onMessage(err.localizedMessage ?: "Sign-in failed")
                                }
                            }
                        }
                    }
                },
                leadingContent = { Icon(painterResource(Res.drawable.backup), null) },
                content = { Text(stringResource(Res.string.cloud_sync_connect)) },
                supportingContent = {
                    val err = (state.status as? SyncStatus.Error)?.message
                    Text(err ?: stringResource(Res.string.cloud_sync_connect_desc))
                },
                trailingContent = {
                    if (isBusy) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                    }
                }
            )
        } else {
            val isSyncing = state.status is SyncStatus.Syncing
            val statusLine = when (val s = state.status) {
                is SyncStatus.Syncing -> syncingText
                is SyncStatus.Error -> s.message
                is SyncStatus.Synced -> {
                    val ts = s.lastSyncMs?.let { dateFormat.format(Date(it)) } ?: neverText
                    stringResource(Res.string.cloud_sync_last_synced, ts)
                }
                SyncStatus.SignedOut -> neverText
            }

            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                SegmentedListItem(
                    shapes = segmentedListItemShapes(0, 3),
                    colors = listItemColors,
                    onClick = {},
                    content = { Text(state.email ?: stringResource(Res.string.cloud_sync)) },
                    supportingContent = { Text(statusLine) }
                )

                SegmentedListItem(
                    shapes = segmentedListItemShapes(1, 3),
                    colors = listItemColors,
                    onClick = {
                        if (!isSyncing) {
                            scope.launch {
                                syncManager.syncNow()
                                    .onSuccess { onMessage(syncedMsg) }
                                    .onFailure {
                                        if (it !is CancellationException) {
                                            onMessage(it.localizedMessage ?: "Sync failed")
                                        }
                                    }
                            }
                        }
                    },
                    leadingContent = { Icon(painterResource(Res.drawable.restore), null) },
                    content = { Text(stringResource(Res.string.cloud_sync_now)) },
                    trailingContent = {
                        if (isSyncing) {
                            CircularProgressIndicator(modifier = Modifier.size(24.dp), strokeWidth = 2.dp)
                        }
                    }
                )

                SegmentedListItem(
                    shapes = segmentedListItemShapes(2, 3),
                    colors = listItemColors,
                    onClick = { showSignOutConfirm = true },
                    content = {
                        Text(
                            text = stringResource(Res.string.cloud_sync_sign_out),
                            color = colorScheme.error
                        )
                    }
                )
            }
        }
    }

    if (showSignOutConfirm) {
        AlertDialog(
            onDismissRequest = { showSignOutConfirm = false },
            title = { Text(stringResource(Res.string.cloud_sync_sign_out)) },
            text = { Text(stringResource(Res.string.cloud_sync_sign_out_confirm)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        showSignOutConfirm = false
                        scope.launch { syncManager.signOut() }
                    }
                ) {
                    Text(stringResource(Res.string.cloud_sync_sign_out))
                }
            },
            dismissButton = {
                TextButton(onClick = { showSignOutConfirm = false }) {
                    Text(stringResource(Res.string.cancel))
                }
            }
        )
    }
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}
