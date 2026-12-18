package com.pocketsamp.core

import android.content.Context
import android.os.PowerManager
import android.util.Log

/**
 * Partial wake lock untuk foreground service yang menjalankan proses
 * native lama (PHP phpMyAdmin, MariaDB, QEMU server SA-MP).
 *
 * Tanpa wake lock, CPU boleh tidur saat layar mati dan proses native
 * ikut membeku/dibunuh penghemat baterai OEM — terbukti di perangkat
 * 2026-12-18: web phpMyAdmin "tiba-tiba mati sendiri". Wake lock hanya
 * dipegang selama service aktif dan dilepas saat stop/destroy.
 *
 * Aman dipanggil berulang: acquire saat sudah terpegang tidak menumpuk
 * (referenceCounted=false), release saat tidak terpegang tidak error.
 * Timeout pengaman [AppConstants.SERVICE_WAKE_LOCK_TIMEOUT_MS] berjaga
 * bila release terlewat. Butuh permission WAKE_LOCK di manifest.
 */
class ServiceWakeLock(context: Context, private val tag: String) {

    private val appContext = context.applicationContext
    private var wakeLock: PowerManager.WakeLock? = null

    @Synchronized
    fun acquire() {
        val existing = wakeLock
        if (existing?.isHeld == true) return
        val powerManager =
            appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                ?: return
        val lock = existing ?: powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "PocketSamp:$tag"
        ).apply { setReferenceCounted(false) }
        wakeLock = lock
        runCatching {
            lock.acquire(AppConstants.SERVICE_WAKE_LOCK_TIMEOUT_MS)
        }.onFailure { err ->
            Log.e(TAG, "Gagal acquire wake lock $tag", err)
        }
    }

    @Synchronized
    fun release() {
        val lock = wakeLock ?: return
        wakeLock = null
        if (lock.isHeld) {
            runCatching { lock.release() }
                .onFailure { err ->
                    Log.e(TAG, "Gagal release wake lock $tag", err)
                }
        }
    }

    companion object {
        private const val TAG = "ServiceWakeLock"
    }
}
