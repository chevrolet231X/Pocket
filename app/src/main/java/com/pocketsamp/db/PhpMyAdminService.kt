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
    private var watchdogJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            AppConstants.ACTION_START_PHPMYADMIN -> {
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
     * otomatis dengan backoff; restart habis -> state Error berisi
     * ekor log dan service berhenti. Keputusan restart/backoff murni
     * di PhpMyAdminWatchdog.
     */
    private fun startWatchdog() {
        watchdogJob?.cancel()
        watchdogJob = serviceScope.launch {
            var consecutiveRestarts = 0
            var healthySinceMs = System.currentTimeMillis()
            var probeFailures = 0
            while (isActive) {
                delay(AppConstants.PHPMYADMIN_WATCHDOG_INTERVAL_MS)
                if (!isActive) break
                // Pengguna menonaktifkan (Stopped) atau error final:
                // watchdog selesai, jangan hidupkan ulang. State
                // Starting di sini hanya muncul setelah restart yang
                // gagal, dan dinilai sebagai kematian berikutnya.
                val currentState = manager.state.value
                if (currentState is PhpMyAdminState.Stopped ||
                    currentState is PhpMyAdminState.Error
                ) {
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
                when (val decision = PhpMyAdminWatchdog.decide(
                    consecutiveRestarts = consecutiveRestarts,
                    healthyDurationMs = healthyDurationMs
                )) {
                    is PhpMyAdminWatchdog.Decision.GiveUp -> {
                        manager.markProcessDied(
                            getString(
                                R.string.phpmyadmin_watchdog_gave_up,
                                AppConstants.PHPMYADMIN_WATCHDOG_MAX_RESTARTS
                            ),
                            restarting = false
                        )
                        stopSelfCleanly()
                        break
                    }
                    is PhpMyAdminWatchdog.Decision.Restart -> {
                        consecutiveRestarts = decision.attempt
                        manager.markProcessDied(
                            if (alive) {
                                "Server PHP tidak menjawab HTTP, " +
                                    "restart ke-${decision.attempt}"
                            } else {
                                "Proses PHP mati, restart ke-${decision.attempt}"
                            },
                            restarting = true
                        )
                        startForegroundWithStatus(
                            getString(
                                R.string.phpmyadmin_watchdog_restarting,
                                decision.attempt,
                                AppConstants.PHPMYADMIN_WATCHDOG_MAX_RESTARTS
                            )
                        )
                        delay(decision.delayMs)
                        if (!isActive) break
                        // Bila pengguna menekan Nonaktifkan saat jeda
                        // backoff, state bukan Starting lagi: batalkan.
                        if (manager.state.value !is PhpMyAdminState.Starting) {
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
                            // Start ulang gagal: perlakukan seperti
                            // kematian berikutnya pada putaran watchdog
                            // berikutnya (state Error dari manager
                            // diubah kembali agar loop lanjut menilai).
                            Log.e(
                                TAG,
                                "Restart phpMyAdmin ke-${decision.attempt} gagal",
                                result.exceptionOrNull()
                            )
                            if (consecutiveRestarts >=
                                AppConstants.PHPMYADMIN_WATCHDOG_MAX_RESTARTS
                            ) {
                                stopSelfCleanly()
                                break
                            }
                            manager.markProcessDied(
                                "Restart ke-${decision.attempt} gagal, " +
                                    "mencoba lagi",
                                restarting = true
                            )
                            // Lewati pemeriksaan kesehatan putaran ini:
                            // langsung nilai kematian berikutnya.
                            healthySinceMs = System.currentTimeMillis()
                        }
                    }
                }
            }
        }
    }

    override fun onDestroy() {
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
        ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    companion object {
        private const val TAG = "PhpMyAdminService"
    }
}
