/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.installer

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.util.Log
import com.aurora.extensions.TAG
import com.aurora.store.R
import com.aurora.store.data.installer.base.InstallerBase
import com.aurora.store.data.model.Installer
import com.aurora.store.data.model.InstallerInfo
import com.aurora.store.data.room.download.Download
import com.aurora.store.util.Preferences
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton

/** Allows the user to pin any installed app that declares an APK-install intent handler. */
@Singleton
class CustomInstaller @Inject constructor(
    @ApplicationContext private val context: Context
) : InstallerBase(context) {

    companion object {
        val installerInfo: InstallerInfo
            get() = InstallerInfo(
                id = 8,
                installer = Installer.CUSTOM,
                installerPackageNames = emptyList(),
                title = R.string.pref_install_mode_custom,
                subtitle = R.string.custom_installer_subtitle,
                description = R.string.custom_installer_desc
            )

        fun candidates(context: Context): List<CustomInstallerApp> {
            val pm = context.packageManager
            val handlers = linkedMapOf<String, BooleanArray>()
            listOf(
                Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/x-apks"),
                Intent(Intent.ACTION_SEND_MULTIPLE).setType("application/vnd.android.package-archive"),
                Intent(Intent.ACTION_VIEW).setType("application/vnd.android.package-archive")
            ).forEachIndexed { index, intent ->
                runCatching {
                    pm.queryIntentActivities(intent, PackageManager.MATCH_DEFAULT_ONLY)
                        .forEach { info ->
                            val pkg = info.activityInfo.packageName
                            if (pkg != context.packageName) {
                                val capabilities = handlers.getOrPut(pkg) { BooleanArray(3) }
                                capabilities[index] = true
                            }
                        }
                }
            }
            return handlers.mapNotNull { (packageName, capabilities) ->
                runCatching {
                    val app = pm.getApplicationInfo(packageName, 0)
                    CustomInstallerApp(
                        packageName = packageName,
                        label = pm.getApplicationLabel(app).toString(),
                        supportsApksMime = capabilities[0],
                        supportsArchiveMime = capabilities[1],
                        supportsView = capabilities[2]
                    )
                }.getOrNull()
            }.sortedBy { it.label.lowercase() }
        }

        fun selectedPackage(context: Context): String = Preferences.getString(
            context,
            Preferences.PREFERENCE_CUSTOM_INSTALLER_PACKAGE
        )
    }

    override fun install(download: Download) {
        super.install(download)
        val selectedPackage = selectedPackage(context)
        val app = candidates(context).firstOrNull { it.packageName == selectedPackage }
        if (app == null) {
            fail(download.packageName, context.getString(R.string.custom_installer_unavailable))
            return
        }
        if (isAlreadyQueued(download.packageName)) return

        val files = getFiles(download.packageName, download.versionCode)
        if (files.isEmpty()) {
            fail(download.packageName, context.getString(R.string.installer_status_failure_session))
            return
        }
        if (files.size > 1 && !app.supportsApksMime && !app.supportsArchiveMime) {
            fail(download.packageName, context.getString(R.string.custom_installer_splits_unsupported, app.label))
            return
        }

        val useViewIntent = files.size == 1 && app.supportsView
        val mimeType = when {
            app.supportsApksMime -> "application/x-apks"
            else -> "application/vnd.android.package-archive"
        }
        val intent = if (useViewIntent) {
            Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(getUri(files.single()), "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                setPackage(app.packageName)
            }
        } else {
            Intent(Intent.ACTION_SEND_MULTIPLE).apply {
                type = mimeType
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
                setPackage(app.packageName)
                putParcelableArrayListExtra(
                    Intent.EXTRA_STREAM,
                    ArrayList(files.map(::getUri))
                )
            }
        }

        runCatching { context.startActivity(intent) }
            .onFailure { error ->
                Log.e(TAG, "Failed to hand off ${download.packageName} to ${app.packageName}", error)
                fail(download.packageName, error.localizedMessage ?: context.getString(R.string.custom_installer_unavailable))
            }
    }

    private fun fail(packageName: String, message: String) {
        removeFromInstallQueue(packageName)
        postError(packageName, message, null)
    }
}

data class CustomInstallerApp(
    val packageName: String,
    val label: String,
    val supportsApksMime: Boolean,
    val supportsArchiveMime: Boolean,
    val supportsView: Boolean
)
