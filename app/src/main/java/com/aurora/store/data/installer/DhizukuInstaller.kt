/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.installer

import android.content.Context
import android.util.Log
import com.aurora.extensions.TAG
import com.aurora.store.R
import com.aurora.store.data.installer.base.InstallerBase
import com.aurora.store.data.model.Installer
import com.aurora.store.data.model.InstallerInfo
import com.aurora.store.data.room.download.Download
import com.aurora.store.util.PackageUtil.isSharedLibraryInstalled
import com.rosan.dhizuku.api.Dhizuku
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Installs APKs with PackageInstaller sessions created inside the Dhizuku owner process. */
@Singleton
class DhizukuInstaller @Inject constructor(
    @ApplicationContext private val context: Context
) : InstallerBase(context) {

    companion object {
        val installerInfo: InstallerInfo
            get() = InstallerInfo(
                id = 7,
                installer = Installer.DHIZUKU,
                installerPackageNames = emptyList(),
                title = R.string.pref_install_mode_dhizuku,
                subtitle = R.string.dhizuku_installer_subtitle,
                description = R.string.dhizuku_installer_desc
            )

        fun isAvailable(context: Context): Boolean = runCatching {
            Dhizuku.init(context)
        }.getOrDefault(false)

        fun hasPermission(context: Context): Boolean = runCatching {
            Dhizuku.init(context) && Dhizuku.isPermissionGranted()
        }.getOrDefault(false)
    }

    override fun install(download: Download) {
        super.install(download)
        if (isAlreadyQueued(download.packageName)) {
            Log.i(TAG, "${download.packageName} already queued")
            return
        }
        if (!hasPermission(context)) {
            fail(download.packageName, context.getString(R.string.installer_dhizuku_unavailable))
            return
        }

        download.sharedLibs.forEach { library ->
            if (!isSharedLibraryInstalled(context, library.packageName, library.versionCode)) {
                if (!installPackage(download, library.packageName)) return
            }
        }
        installPackage(download, sharedLibPackageName = "")
    }

    private fun installPackage(download: Download, sharedLibPackageName: String): Boolean {
        val targetPackage = sharedLibPackageName.ifBlank { download.packageName }
        val files = getFiles(download.packageName, download.versionCode, sharedLibPackageName)
        if (files.isEmpty()) {
            fail(download.packageName, context.getString(R.string.installer_status_failure_session))
            return false
        }

        return runCatching {
            DhizukuPackageInstallerBridge.install(context, targetPackage, files)
        }.onSuccess {
            if (sharedLibPackageName.isBlank()) onInstallationSuccess()
        }.onFailure { error ->
            Log.e(TAG, "Dhizuku PackageInstaller failed for $targetPackage", error)
            fail(download.packageName, error.localizedMessage, error.stackTraceToString())
        }.isSuccess
    }

    private fun fail(packageName: String, error: String?, extra: String? = null) {
        removeFromInstallQueue(packageName)
        postError(
            packageName,
            error ?: context.getString(R.string.installer_status_failure),
            extra ?: context.getString(R.string.installer_dhizuku_unavailable)
        )
    }
}
