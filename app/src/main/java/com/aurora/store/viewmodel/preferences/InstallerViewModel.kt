/*
 * SPDX-FileCopyrightText: 2025 The Calyx Institute
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.viewmodel.preferences

import android.content.Context
import android.content.pm.PackageManager
import android.util.Log
import androidx.core.content.edit
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.aurora.extensions.TAG
import com.aurora.extensions.isMIUI
import com.aurora.extensions.isMiuiOptimizationDisabled
import com.aurora.extensions.observeAsStateFlow
import com.aurora.store.R
import com.aurora.store.data.installer.AppInstaller
import com.aurora.store.data.installer.CustomInstallerApp
import com.aurora.store.data.installer.DhizukuInstaller
import com.aurora.store.data.model.Installer
import com.aurora.store.data.model.InstallerInfo
import com.aurora.store.util.Preferences
import com.aurora.store.util.Preferences.PREFERENCE_CUSTOM_INSTALLER_PACKAGE
import com.aurora.store.util.Preferences.PREFERENCE_INSTALLER_ID
import com.aurora.store.util.save
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuRequestPermissionListener
import dagger.hilt.android.lifecycle.HiltViewModel
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import rikka.sui.Sui

@HiltViewModel
class InstallerViewModel @Inject constructor(
    @ApplicationContext private val context: Context
) : ViewModel(),
    Shizuku.OnBinderReceivedListener,
    Shizuku.OnBinderDeadListener,
    Shizuku.OnRequestPermissionResultListener {

    private val sharedPreferences = Preferences.getPrefs(context)
    private var isShizukuAlive = Sui.isSui()

    /** Set while a Shizuku permission request is outstanding, for [onResumed] to finish. */
    private var awaitingShizukuGrant = false

    private val _error = MutableSharedFlow<String>()
    val error = _error.asSharedFlow()

    private var installerId: Int
        get() = sharedPreferences.getInt(PREFERENCE_INSTALLER_ID, 0)
        set(value) = sharedPreferences.edit { putInt(PREFERENCE_INSTALLER_ID, value) }

    val currentInstaller = sharedPreferences.observeAsStateFlow(
        key = PREFERENCE_INSTALLER_ID,
        scope = viewModelScope,
        initial = AppInstaller.getCurrentInstaller(context).ordinal,
        valueProvider = { installerId }
    )

    private val _availableInstallers = MutableStateFlow<List<InstallerInfo>>(emptyList())
    val availableInstallers = _availableInstallers.asStateFlow()

    private val _customInstallerApps = MutableStateFlow<List<CustomInstallerApp>>(emptyList())
    val customInstallerApps = _customInstallerApps.asStateFlow()

    private var awaitingDhizukuGrant = false

    init {
        Shizuku.addBinderReceivedListenerSticky(this)
        Shizuku.addBinderDeadListener(this)
        Shizuku.addRequestPermissionResultListener(this)
    }

    private fun refreshInstallers() {
        viewModelScope.launch(Dispatchers.IO) {
            _customInstallerApps.value = AppInstaller.getCustomInstallerApps(context)
            // Root is probed last: it waits on the root manager's prompt for as long as it shows
            _availableInstallers.value =
                AppInstaller.getAvailableInstallersInfo(context, rootAccess = false)
            _availableInstallers.value = AppInstaller.getAvailableInstallersInfo(
                context,
                rootAccess = AppInstaller.hasRootAccess(recheck = true)
            )
        }
    }

    override fun onBinderReceived() {
        isShizukuAlive = true
    }

    override fun onBinderDead() {
        isShizukuAlive = false
    }

    override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
        awaitingShizukuGrant = false
        if (grantResult == PackageManager.PERMISSION_GRANTED) {
            save(Installer.SHIZUKU)
        } else {
            viewModelScope.launch {
                Log.e(TAG, "Permission denied for shizuku")
                _error.emit(context.getString(R.string.permissions_denied))
            }
        }
    }

    /**
     * Completes a Shizuku selection waiting on a permission granted since, on return from the
     * manager's screen. Acts only once the permission is held, so a denial does not loop.
     */
    fun onResumed() {
        refreshInstallers()
        if (awaitingShizukuGrant && AppInstaller.hasShizukuPerm(context)) {
            awaitingShizukuGrant = false
            save(Installer.SHIZUKU)
        }
        if (awaitingDhizukuGrant && runCatching {
                Dhizuku.init(context) && Dhizuku.isPermissionGranted()
            }.getOrDefault(false)
        ) {
            awaitingDhizukuGrant = false
            save(Installer.DHIZUKU)
        }
    }

    fun saveCustomInstaller(packageName: String) {
        viewModelScope.launch {
            val app = AppInstaller.getCustomInstallerApps(context)
                .firstOrNull { it.packageName == packageName }
            if (app == null) {
                _error.emit(context.getString(R.string.custom_installer_unavailable))
                return@launch
            }
            context.save(PREFERENCE_CUSTOM_INSTALLER_PACKAGE, app.packageName)
            refreshInstallers()
            save(Installer.CUSTOM)
        }
    }

    fun save(installer: Installer) {
        viewModelScope.launch {
            // Error handling for different installers
            when (installer) {
                Installer.SESSION -> {
                    if (isMIUI && !isMiuiOptimizationDisabled) {
                        Log.e(TAG, "Trying to set session installer with MIUI optimizations")
                        _error.emit(context.getString(R.string.device_miui_description))
                        return@launch
                    }
                }

                Installer.ROOT -> {
                    if (!withContext(Dispatchers.IO) { AppInstaller.hasRootAccess() }) {
                        Log.e(TAG, "Trying to set root installer without root access")
                        _error.emit(context.getString(R.string.installer_root_unavailable))
                        return@launch
                    }
                }

                Installer.SERVICE -> {
                    if (!AppInstaller.hasAuroraService(context)) {
                        Log.e(TAG, "Trying to set service installer without companion app")
                        _error.emit(context.getString(R.string.installer_service_unavailable))
                        return@launch
                    }
                }

                Installer.SHIZUKU -> {
                    if (AppInstaller.hasShizukuOrSui(context) && isShizukuAlive) {
                        if (!AppInstaller.hasShizukuPerm(context)) {
                            Log.i(TAG, "Requesting permission for shizuku")
                            awaitingShizukuGrant = true
                            Shizuku.requestPermission(9000)
                            return@launch
                        }
                    } else {
                        Log.e(TAG, "Trying to set shizuku installer without appropriate setup")
                        _error.emit(context.getString(R.string.installer_shizuku_unavailable))
                        return@launch
                    }
                }

                Installer.DHIZUKU -> {
                    if (!withContext(Dispatchers.IO) { DhizukuInstaller.isAvailable(context) }) {
                        Log.e(TAG, "Trying to set Dhizuku installer without active device-owner service")
                        _error.emit(context.getString(R.string.installer_dhizuku_unavailable))
                        return@launch
                    }
                    if (!DhizukuInstaller.hasPermission(context)) {
                        Log.i(TAG, "Requesting Dhizuku API permission")
                        awaitingDhizukuGrant = true
                        runCatching {
                            Dhizuku.requestPermission(object : DhizukuRequestPermissionListener() {
                                override fun onRequestPermission(grantResult: Int) {
                                    awaitingDhizukuGrant = false
                                    if (grantResult == PackageManager.PERMISSION_GRANTED) {
                                        save(Installer.DHIZUKU)
                                    } else {
                                        viewModelScope.launch {
                                            _error.emit(context.getString(R.string.permissions_denied))
                                        }
                                    }
                                }
                            })
                        }.onFailure {
                            awaitingDhizukuGrant = false
                            viewModelScope.launch {
                                _error.emit(context.getString(R.string.installer_dhizuku_unavailable))
                            }
                        }
                        return@launch
                    }
                }

                Installer.CUSTOM -> {
                    if (!AppInstaller.hasCustomInstaller(context)) {
                        Log.e(TAG, "Trying to set a custom installer before selecting an app")
                        _error.emit(context.getString(R.string.custom_installer_unavailable))
                        return@launch
                    }
                }

                Installer.AM -> {
                    if (!AppInstaller.hasAppManager(context)) {
                        Log.e(TAG, "Trying to set AM installer without companion app")
                        _error.emit(context.getString(R.string.installer_am_unavailable))
                        return@launch
                    }
                }

                else -> Log.i(TAG, "Trying to set ${installer.name} installer without any checks")
            }

            awaitingShizukuGrant = false
            context.save(PREFERENCE_INSTALLER_ID, installer.ordinal)
        }
    }
}
