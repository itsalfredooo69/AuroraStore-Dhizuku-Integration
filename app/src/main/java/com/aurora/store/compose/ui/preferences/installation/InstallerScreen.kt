/*
 * SPDX-FileCopyrightText: 2025 The Calyx Institute
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.compose.ui.preferences.installation

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.dimensionResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.tooling.preview.PreviewWrapper
import androidx.compose.ui.unit.dp
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.aurora.store.R
import com.aurora.store.compose.composable.InstallerListItem
import com.aurora.store.compose.composable.TopAppBar
import com.aurora.store.compose.preview.ThemePreviewProvider
import com.aurora.store.compose.ui.commons.MicroGInstallerPrerequisiteDialog
import com.aurora.store.data.installer.CustomInstallerApp
import com.aurora.store.data.installer.SessionInstaller
import com.aurora.store.data.model.Installer
import com.aurora.store.data.model.InstallerInfo
import com.aurora.store.viewmodel.preferences.InstallerViewModel

@Composable
fun InstallerScreen(viewModel: InstallerViewModel = hiltViewModel()) {
    val currentInstallerId by viewModel.currentInstaller.collectAsStateWithLifecycle()
    val availableInstallers by viewModel.availableInstallers.collectAsStateWithLifecycle()
    val customInstallerApps by viewModel.customInstallerApps.collectAsStateWithLifecycle()
    val snackBarHostState = remember { SnackbarHostState() }

    LaunchedEffect(key1 = Unit) {
        viewModel.error.collect { error ->
            snackBarHostState.showSnackbar(message = error)
        }
    }

    // The manager grants in its own screen, and its result callback may never reach us
    LifecycleResumeEffect(Unit) {
        viewModel.onResumed()
        onPauseOrDispose {}
    }

    ScreenContent(
        snackBarHostState = snackBarHostState,
        currentInstaller = Installer.entries[currentInstallerId],
        availableInstallers = availableInstallers,
        customInstallerApps = customInstallerApps,
        onInstallerSelected = { installer -> viewModel.save(installer) },
        onCustomInstallerSelected = viewModel::saveCustomInstaller
    )
}

@Composable
private fun ScreenContent(
    snackBarHostState: SnackbarHostState = SnackbarHostState(),
    currentInstaller: Installer = Installer.SESSION,
    availableInstallers: List<InstallerInfo> = emptyList(),
    customInstallerApps: List<CustomInstallerApp> = emptyList(),
    onInstallerSelected: (installer: Installer) -> Unit = {},
    onCustomInstallerSelected: (packageName: String) -> Unit = {}
) {
    val snackBarHostState = remember { snackBarHostState }
    var showMicroGPrerequisite by remember { mutableStateOf(false) }
    var showCustomInstallerPicker by remember { mutableStateOf(false) }

    if (showMicroGPrerequisite) {
        MicroGInstallerPrerequisiteDialog(
            onConfirm = {
                showMicroGPrerequisite = false
                onInstallerSelected(Installer.MICROG)
            },
            onDismiss = { showMicroGPrerequisite = false }
        )
    }

    if (showCustomInstallerPicker) {
        AlertDialog(
            onDismissRequest = { showCustomInstallerPicker = false },
            title = { Text(stringResource(R.string.custom_installer_picker_title)) },
            text = {
                if (customInstallerApps.isEmpty()) {
                    Text(stringResource(R.string.custom_installer_no_apps))
                } else {
                    LazyColumn(modifier = Modifier.heightIn(max = 400.dp)) {
                        items(items = customInstallerApps, key = { it.packageName }) { app ->
                            TextButton(
                                onClick = {
                                    showCustomInstallerPicker = false
                                    onCustomInstallerSelected(app.packageName)
                                }
                            ) {
                                Column {
                                    Text(app.label)
                                    Text(app.packageName)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showCustomInstallerPicker = false }) {
                    Text(stringResource(R.string.action_cancel))
                }
            }
        )
    }

    Scaffold(
        snackbarHost = {
            SnackbarHost(hostState = snackBarHostState)
        },
        topBar = {
            TopAppBar(
                title = stringResource(R.string.pref_install_mode_title)
            )
        }
    ) { paddingValues ->
        LazyColumn(
            modifier = Modifier
                .padding(paddingValues)
                .fillMaxSize()
                .padding(vertical = dimensionResource(R.dimen.spacing_medium))
        ) {
            items(items = availableInstallers, key = { i -> i.id }) { installerInfo ->
                InstallerListItem(
                    installerInfo = installerInfo,
                    isSelected = installerInfo.installer == currentInstaller,
                    onClick = {
                        when (installerInfo.installer) {
                            Installer.MICROG -> showMicroGPrerequisite = true
                            Installer.CUSTOM -> showCustomInstallerPicker = true
                            else -> onInstallerSelected(installerInfo.installer)
                        }
                    }
                )
            }
        }
    }
}

@PreviewWrapper(ThemePreviewProvider::class)
@Preview
@Composable
private fun InstallerScreenPreview() {
    ScreenContent(
        availableInstallers = listOf(SessionInstaller.installerInfo)
    )
}
