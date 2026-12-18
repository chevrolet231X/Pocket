package com.pocketsamp.db

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import com.pocketsamp.MainActivity
import com.pocketsamp.R
import com.pocketsamp.core.AppConstants
import com.pocketsamp.core.ServiceWakeLock
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Foreground service untuk phpMyAdmin.
 *
 * Proses PHP sebelumnya anak proses aplikasi utama tanpa foreground
 * service, jadi rawan dibunuh Android saat aplikasi pindah background
 * (mis. browser dibuka untuk membuka phpMyAdmin). Service ini menjaga
 * prosesnya tetap hidup selama phpMyAdmin aktif.
 *
 * Sengaja TANPA android:process terpisah (beda dari MariaDbService
 * :db / SampServerService :server): PhpMyAdminManager menyimpan
 * mutex/proses/state bersama di companion object, dan UI membaca
 * state itu langsung. Proses terpisah akan memecah state tersebut.
 */
class PhpMyAdminService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val manager by lazy { PhpMyAdminManager(applicationContext) }
    private val wakeLock by lazy {
        ServiceWakeLock(applicationContext, "phpmyadmin")
    }
    private var watchdogJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            AppConstants.ACTION_START_PHPMYADMIN -> {
                // Watchdog sudah menjaga (mis. pengguna menekan Aktifkan
                // lagi saat restart backoff): jangan start ganda.
                if (watchdogJob?.isActive == true) {
                    // Tetap panggil startForeground: pemanggil memakai
                    // startForegroundService yang mewajibkannya.
                    wakeLock.acquire()
                    startForegroundWithStatus(
                        getString(
                            R.string.phpmyadmin_status_running,
                            AppConstants.PHPMYADMIN_URL
                        )
                    )
                    return START_NOT_STICKY
                }
                // CPU tidak boleh tidur selama phpMyAdmin aktif, kalau
                // tidak proses PHP membeku/mati sendiri di background.
                wakeLock.acquire()
                startForegroundWithStatus(
                    getString(R.string.phpmyadmin_status_starting)
                )
                serviceScope.launch {
                    val result = manager.start()
                    result.onSuccess {
                        // Perbarui teks notifikasi jadi status aktif,
                        // lalu watchdog menjaga prosesnya: PHP bisa
                        // mati setelah start (browser lalu menolak
                        // koneksi padahal UI menampilkan Aktif).
                        startForegroundWithStatus(
                            getString(
                                R.string.phpmyadmin_status_running,
                                AppConstants.PHPMYADMIN_URL
                            )
                        )
                        startWatchdog()
                    }.onFailure { err ->
                        // Error tetap tampil di UI lewat manager.state;
                        // service tidak perlu hidup kalau PHP gagal naik.
                        Log.e(TAG, "phpMyAdmin gagal diaktifkan", err)
                        stopSelfCleanly()
                    }
                }
            }

            AppConstants.ACTION_STOP_PHPMYADMIN -> {
                watchdogJob?.cancel()
                watchdogJob = null
                serviceScope.launch {
                    manager.stop()
                    stopSelfCleanly()
                }
            }

            else -> {
                // Aksi tidak dikenal / restart sistem: tidak ada yang
                // perlu dijaga, jangan biarkan service menggantung.
                stopSelfCleanly()
            }
        }
        return START_NOT_STICKY
    }

    /**
     * Pantau proses PHP selama service aktif. Proses mati (atau HTTP
     * tidak menjawab berulang kali padahal proses hidup) -> restart
     * otomatis dengan backoff sampai cap, TANPA menyerah selama
     * service aktif (web terbukti mati sendiri di perangkat; berhenti
     * restart = mati permanen). Tiap kematian memperbarui state
     * Error + ekor log agar penyebabnya kelihatan. Keputusan
     * restart/backoff murni di PhpMyAdminWatchdog.
     */
    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            var consecutiveRestarts = 0
            var totalRestarts = 0
            var healthySinceMs = System.currentTimeMillis()
            var probeFailures = 0
            while (isActive) {
                delay(AppConstants.PHPMYADMIN_WATCHDOG_INTERVAL_MS)
                if (!isActive) break
                // Pengguna menonaktifkan (Stopped): watchdog selesai,
                // jangan hidupkan ulang. State Error di sini adalah
                // kematian terakhir yang sedang di-restart (watchdog
                // tidak menyerah), bukan error final.
                if (manager.state.value is PhpMyAdminState.Stopped) {
                    break
                }

                val alive = manager.isProcessAlive()
                val answering = alive && manager.probeHttp()
                if (answering) {
                    probeFailures = 0
                    continue
                }
                if (alive) {
                    // Worker tunggal bisa sibuk melayani browser;
                    // satu probe gagal belum berarti mati.
                    probeFailures++
                    if (probeFailures <
                        AppConstants.PHPMYADMIN_WATCHDOG_MAX_PROBE_FAILURES
                    ) {
                        continue
                    }
                }
                probeFailures = 0
                val healthyDurationMs =
                    System.currentTimeMillis() - healthySinceMs
                val decision = PhpMyAdminWatchdog.decide(
                    consecutiveRestarts = consecutiveRestarts,
                    healthyDurationMs = healthyDurationMs
                )
                consecutiveRestarts = decision.attempt
                totalRestarts++
                manager.markProcessDied(
                    if (alive) {
                        "Server PHP tidak menjawab HTTP, " +
                            "restart ke-$totalRestarts"
                    } else {
                        "Proses PHP mati, restart ke-$totalRestarts"
                    },
                    restarting = true
                )
                startForegroundWithStatus(
                    getString(
                        R.string.phpmyadmin_watchdog_restarting,
                        totalRestarts
                    )
                )
                delay(decision.delayMs)
                if (!isActive) break
                // Bila pengguna menekan Nonaktifkan saat jeda
                // backoff, state Stopped: batalkan restart.
                if (manager.state.value is PhpMyAdminState.Stopped) {
                    break
                }
                val result = manager.start()
                if (result.isSuccess) {
                    healthySinceMs = System.currentTimeMillis()
                    startForegroundWithStatus(
                        getString(
                            R.string.phpmyadmin_status_running,
                            AppConstants.PHPMYADMIN_URL
                        )
                    )
                } else {
                    // Start ulang gagal: bukan alasan menyerah. State
                    // Error + ekor log dari manager tetap tampil, dan
                    // putaran watchdog berikutnya menilai kematian ini
                    // dengan backoff yang lebih panjang.
                    Log.e(
                        TAG,
                        "Restart phpMyAdmin ke-$totalRestarts gagal, " +
                            "watchdog mencoba lagi",
                        result.exceptionOrNull()
                    )
                    healthySinceMs = System.currentTimeMillis()
                }
            }
        }
    }

    override fun onDestroy() {
        wakeLock.release()
        watchdogJob?.cancel()
        watchdogJob = null
        // Pastikan proses PHP ikut berhenti saat service dimatikan
        // sistem, bukan hanya saat aksi STOP. runBlocking dibatasi
        // timeout agar onDestroy tidak menggantung terlalu lama;
        // manager.stop() sendiri sudah punya grace period terbatas.
        runBlocking {
            withTimeoutOrNull(AppConstants.STOP_GRACE_TIMEOUT_MS + 1_000L) {
                manager.stop()
            }
        }
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun ensureNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager =
                getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                AppConstants.CHANNEL_PHPMYADMIN_ID,
                getString(R.string.notif_channel_phpmyadmin),
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = getString(R.string.notif_channel_phpmyadmin_desc)
                setShowBadge(false)
            }
            notificationManager.createNotificationChannel(channel)
        }
    }

    private fun startForegroundWithStatus(statusText: String) {
        val notification = buildNotification(statusText)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceCompat.startForeground(
                this,
                AppConstants.NOTIF_PHPMYADMIN_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(AppConstants.NOTIF_PHPMYADMIN_ID, notification)
        }
    }

    private fun buildNotification(statusText: String): Notification {
        val openIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openPending = PendingIntent.getActivity(
            this,
            20,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val stopIntent = Intent(this, PhpMyAdminService::class.java).apply {
            action = AppConstants.ACTION_STOP_PHPMYADMIN
        }
        val stopPending = PendingIntent.getService(
            this,
            21,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        return NotificationCompat.Builder(this, AppConstants.CHANNEL_PHPMYADMIN_ID)
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentTitle(getString(R.string.notif_phpmyadmin_title))
            .setContentText(statusText)
            .setContentIntent(openPending)
            .setOngoing(true)
            .addAction(0, getString(R.string.phpmyadmin_disable), stopPending)
            .build()
    }

    private fun stopSelfCleanly() {
        wakeLock.release()
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val TAG = "PhpMyAdminService"
    }
}
