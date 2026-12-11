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
import java.io.File
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton

/** Installs downloaded APK splits through the remote process exposed by Dhizuku. */
@Singleton
class DhizukuInstaller @Inject constructor(
    @ApplicationContext private val context: Context
) : InstallerBase(context) {

    companion object {
        private const val STREAM_TIMEOUT_MS = 5_000L

        val installerInfo: InstallerInfo
            get() = InstallerInfo(
                id = 7,
                installer = Installer.DHIZUKU,
                installerPackageNames = emptyList(),
                title = R.string.pref_install_mode_dhizuku,
                subtitle = R.string.dhizuku_installer_subtitle,
                description = R.string.dhizuku_installer_desc
            )

        /** Matches the success response printed by `pm install-create`. */
        internal fun parseSessionId(output: String): Int? =
            Regex("""\[(\d+)]""").find(output)?.groupValues?.get(1)?.toIntOrNull()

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
        // An empty shared-library name resolves to the app's own APK directory. Passing the
        // package name here incorrectly treated the app as a library and looked under libraries/.
        installPackage(download, sharedLibPackageName = "")
    }

    private fun installPackage(download: Download, sharedLibPackageName: String): Boolean {
        val packageName = download.packageName
        val target = sharedLibPackageName.ifBlank { packageName }
        val files = getFiles(packageName, download.versionCode, sharedLibPackageName)
        if (files.isEmpty()) {
            fail(packageName, context.getString(R.string.installer_status_failure_session))
            return false
        }

        val created = exec(
            listOf(
                // Dhizuku.newProcess runs this command in the Dhizuku owner process. Android
                // requires a non-null installer package that belongs to that caller UID; using
                // Aurora's package failed AppOps.checkPackage, while omitting it crashes on some
                // Android builds. Dhizuku exposes the active owner package after init().
                "pm", "install-create", "-i", Dhizuku.getOwnerPackageName(),
                "--user", android.os.Process.myUid().let { (it / 100_000).toString() },
                "-r", "-S", files.sumOf(File::length).toString()
            )
        ).getOrElse {
            fail(packageName, it.localizedMessage, it.stackTraceToString())
            return false
        }

        val sessionId = parseSessionId(created)
        if (sessionId == null) {
            fail(packageName, context.getString(R.string.installer_status_failure_session), created)
            return false
        }

        Log.i(TAG, "Streaming APKs to Dhizuku install session $sessionId for $target")
        for (file in files) {
            val result = exec(
                listOf("pm", "install-write", "-S", file.length().toString(), sessionId.toString(), file.name, "-"),
                input = file
            )
            if (result.isFailure) {
                exec(listOf("pm", "install-abandon", sessionId.toString()))
                val error = result.exceptionOrNull()!!
                fail(packageName, error.localizedMessage, error.stackTraceToString())
                return false
            }
        }

        val committed = exec(listOf("pm", "install-commit", sessionId.toString()))
        committed.onSuccess {
            if (sharedLibPackageName.isBlank()) onInstallationSuccess()
        }.onFailure { error -> fail(packageName, error.localizedMessage, error.stackTraceToString()) }
        return committed.isSuccess
    }

    private fun fail(packageName: String, error: String?, extra: String? = null) {
        removeFromInstallQueue(packageName)
        postError(
            packageName,
            error ?: context.getString(R.string.installer_status_failure),
            extra ?: context.getString(R.string.installer_dhizuku_unavailable)
        )
    }

    /** Runs an argv command in Dhizuku's owner process and streams APK bytes over stdin. */
    private fun exec(command: List<String>, input: File? = null): Result<String> = runCatching {
        val process = Dhizuku.newProcess(command.toTypedArray(), null, null)
        val outputText = StringBuilder()
        val errorText = StringBuilder()

        // Dhizuku bridges each process stream over a Binder-backed pipe. Drain both output
        // pipes before writing stdin: pm can exit early on a command/session error, and without
        // readers we lose the useful stderr and only report the resulting EPIPE from the APK copy.
        val outputReader = Thread {
            runCatching { process.inputStream.bufferedReader().use { outputText.append(it.readText()) } }
        }.apply { start() }
        val errorReader = Thread {
            runCatching { process.errorStream.bufferedReader().use { errorText.append(it.readText()) } }
        }.apply { start() }

        val inputFailure = if (input == null) {
            null
        } else {
            runCatching {
                process.outputStream.use { output -> input.inputStream().use { it.copyTo(output) } }
            }.exceptionOrNull()
        }

        val exitCode = process.waitFor()
        outputReader.join(STREAM_TIMEOUT_MS)
        errorReader.join(STREAM_TIMEOUT_MS)
        val output = outputText.toString().trim()
        val error = errorText.toString().trim()
        val details = error.ifBlank { output }

        if (exitCode != 0) {
            throw IOException(details.ifBlank { inputFailure?.localizedMessage ?: "pm exited $exitCode" }, inputFailure)
        }
        if (inputFailure != null) {
            throw IOException(details.ifBlank { inputFailure.localizedMessage ?: "Failed to stream APK to pm" }, inputFailure)
        }
        output.ifBlank { error }
    }
}
