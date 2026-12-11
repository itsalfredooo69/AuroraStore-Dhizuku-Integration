/*
 * SPDX-FileCopyrightText: 2026 Aurora OSS
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.aurora.store.data.installer

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.content.pm.PackageInstaller
import android.os.Binder
import android.os.Build
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import com.rosan.dhizuku.api.Dhizuku
import com.rosan.dhizuku.api.DhizukuUserServiceArgs
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Client bridge + Dhizuku UserService implementation for PackageInstaller sessions.
 * The service class is instantiated by Dhizuku inside the active owner process with its Context.
 */
internal object DhizukuPackageInstallerBridge {
    private const val BIND_TIMEOUT_MS = 15_000L
    private const val INSTALL_TRANSACTION = IBinder.FIRST_CALL_TRANSACTION + 10

    fun install(context: Context, packageName: String, files: List<File>) {
        if (!Dhizuku.init(context) || !Dhizuku.isPermissionGranted()) {
            throw IOException("Dhizuku is unavailable or Aurora lacks Dhizuku API permission")
        }

        val connectionReady = CountDownLatch(1)
        var remoteBinder: IBinder? = null
        val serviceConnection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                remoteBinder = service
                connectionReady.countDown()
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                remoteBinder = null
            }
        }
        val args = DhizukuUserServiceArgs(
            ComponentName(context, DhizukuPackageInstallerUserService::class.java)
        )

        if (!Dhizuku.bindUserService(args, serviceConnection)) {
            throw IOException("Dhizuku did not accept the PackageInstaller service request")
        }

        try {
            if (!connectionReady.await(BIND_TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                throw IOException("Timed out waiting for Dhizuku's PackageInstaller service")
            }
            val binder = remoteBinder
                ?: throw IOException("Dhizuku returned no PackageInstaller service binder")
            val request = Parcel.obtain()
            val response = Parcel.obtain()
            val descriptors = mutableListOf<ParcelFileDescriptor>()
            try {
                request.writeInterfaceToken(DhizukuPackageInstallerUserService.DESCRIPTOR)
                request.writeString(packageName)
                request.writeInt(files.size)
                files.forEach { file ->
                    request.writeString(file.name)
                    request.writeLong(file.length())
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).also {
                        descriptors += it
                        it.writeToParcel(request, 0)
                    }
                }

                if (!binder.transact(INSTALL_TRANSACTION, request, response, 0)) {
                    throw IOException("Dhizuku PackageInstaller transaction was rejected")
                }
                response.readException()
                val status = response.readInt()
                val message = response.readString()
                if (status != PackageInstaller.STATUS_SUCCESS) {
                    throw IOException(message?.takeIf(String::isNotBlank) ?: "PackageInstaller failed with status $status")
                }
            } finally {
                descriptors.forEach { runCatching { it.close() } }
                request.recycle()
                response.recycle()
            }
        } finally {
            runCatching { Dhizuku.unbindUserService(serviceConnection) }
        }
    }
}

/**
 * UserService runs under Dhizuku's owner identity. It writes descriptors with the normal
 * PackageInstaller Session API rather than `pm install-write -`, whose reverse-stdin mode is
 * restricted by Android to shell/system callers.
 */
internal class DhizukuPackageInstallerUserService(private val context: Context) : Binder() {
    companion object {
        const val DESCRIPTOR = "com.aurora.store.dhizuku.PackageInstallerService"
        private const val RESULT_TIMEOUT_SECONDS = 180L
        private const val ACTION_INSTALL_RESULT = "com.aurora.store.DHIZUKU_INSTALL_RESULT"
        private const val INSTALL_TRANSACTION = IBinder.FIRST_CALL_TRANSACTION + 10
    }

    private data class ApkDescriptor(
        val name: String,
        val size: Long,
        val descriptor: ParcelFileDescriptor
    )

    init {
        // This Binder exposes a hand-written Parcel protocol, not an AIDL IInterface.
        attachInterface(null, DESCRIPTOR)
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code != INSTALL_TRANSACTION) {
            // Dhizuku UserService reserves FIRST_CALL_TRANSACTION + 1/+2 for its
            // start/stop lifecycle notifications.
            if (code == IBinder.FIRST_CALL_TRANSACTION + 1 ||
                code == IBinder.FIRST_CALL_TRANSACTION + 2
            ) return true
            return super.onTransact(code, data, reply, flags)
        }

        data.enforceInterface(DESCRIPTOR)
        val packageName = data.readString().orEmpty()
        val count = data.readInt()
        if (packageName.isBlank() || count <= 0 || count > 128) {
            reply?.writeException(IllegalArgumentException("Invalid package name or APK count"))
            return true
        }

        val apks = ArrayList<ApkDescriptor>(count)
        try {
            repeat(count) {
                apks += ApkDescriptor(
                    name = data.readString().orEmpty(),
                    size = data.readLong(),
                    descriptor = ParcelFileDescriptor.CREATOR.createFromParcel(data)
                )
            }
            val result = install(packageName, apks)
            reply?.writeNoException()
            reply?.writeInt(result.first)
            reply?.writeString(result.second)
        } catch (error: Exception) {
            reply?.writeNoException()
            reply?.writeInt(PackageInstaller.STATUS_FAILURE)
            reply?.writeString(error.message ?: error.toString())
        } finally {
            apks.forEach { runCatching { it.descriptor.close() } }
        }
        return true
    }

    private fun install(packageName: String, apks: List<ApkDescriptor>): Pair<Int, String?> {
        val packageInstaller = context.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setSize(apks.sumOf { it.size })
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
            }
        }
        val sessionId = packageInstaller.createSession(params)
        var committed = false
        try {
            packageInstaller.openSession(sessionId).use { session ->
                apks.forEach { apk ->
                    if (apk.name.isBlank() || apk.size <= 0L) {
                        throw IOException("Invalid APK descriptor: ${apk.name}")
                    }
                    session.openWrite(apk.name, 0L, apk.size).use { output ->
                        ParcelFileDescriptor.AutoCloseInputStream(apk.descriptor).use { input ->
                            input.copyTo(output)
                        }
                        session.fsync(output)
                    }
                }
                val result = awaitCommit(session)
                committed = true
                return result
            }
        } catch (error: Exception) {
            if (!committed) runCatching { packageInstaller.abandonSession(sessionId) }
            throw error
        }
    }

    private fun awaitCommit(session: PackageInstaller.Session): Pair<Int, String?> {
        val action = "$ACTION_INSTALL_RESULT.${UUID.randomUUID()}"
        val completed = CountDownLatch(1)
        var resultCode = PackageInstaller.STATUS_FAILURE
        var resultMessage: String? = "Timed out waiting for Android's install result"
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: Intent) {
                resultCode = intent.getIntExtra(
                    PackageInstaller.EXTRA_STATUS,
                    PackageInstaller.STATUS_FAILURE
                )
                resultMessage = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                completed.countDown()
            }
        }
        val filter = IntentFilter(action)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("DEPRECATION")
            context.registerReceiver(receiver, filter)
        }

        try {
            val pendingFlags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    PendingIntent.FLAG_MUTABLE
                } else {
                    0
                }
            val pendingIntent = PendingIntent.getBroadcast(
                context,
                action.hashCode(),
                Intent(action).setPackage(context.packageName),
                pendingFlags
            )
            session.commit(pendingIntent.intentSender)
            if (!completed.await(RESULT_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                return PackageInstaller.STATUS_FAILURE to "Timed out waiting for Android's install result"
            }
            return resultCode to resultMessage
        } finally {
            runCatching { context.unregisterReceiver(receiver) }
        }
    }
}
