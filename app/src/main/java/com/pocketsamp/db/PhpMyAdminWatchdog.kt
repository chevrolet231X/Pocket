package com.pocketsamp.db

import com.pocketsamp.core.AppConstants

/**
 * Keputusan watchdog phpMyAdmin; murni (tanpa Android/IO) agar bisa
 * diuji unit. Watchdog di PhpMyAdminService yang menjalankan aksinya.
 */
object PhpMyAdminWatchdog {

    sealed interface Decision {
        /** Restart proses PHP setelah jeda [delayMs]. */
        data class Restart(val delayMs: Long, val attempt: Int) : Decision
    }

    /**
     * [consecutiveRestarts] = restart berturut-turut yang sudah dicoba
     * sejak terakhir sehat. [healthyDurationMs] = berapa lama server
     * sehat terus-menerus sebelum mati kali ini; bila melewati ambang
     * reset, hitungan restart dianggap mulai dari nol lagi (kematian
     * sesekali setelah lama sehat bukan crash-loop).
     *
     * Watchdog TIDAK PERNAH menyerah selama service aktif: web terbukti
     * bisa mati sendiri di perangkat (dibunuh penghemat baterai OEM),
     * dan berhenti restart hanya membuat phpMyAdmin mati permanen
     * sampai pengguna mengaktifkan ulang manual. Backoff naik
     * 1/2/4/8/16 detik lalu mentok di cap
     * [AppConstants.PHPMYADMIN_WATCHDOG_MAX_DELAY_MS]; pengguna tetap
     * bisa menonaktifkan kapan pun dari UI/notifikasi.
     */
    fun decide(consecutiveRestarts: Int, healthyDurationMs: Long): Decision.Restart {
        val effectiveRestarts =
            if (healthyDurationMs >= AppConstants.PHPMYADMIN_WATCHDOG_RESET_HEALTHY_MS) {
                0
            } else {
                consecutiveRestarts
            }
        val attempt = effectiveRestarts + 1
        // Eksponen dibatasi agar shift tidak overflow pada attempt
        // besar (restart tanpa batas), hasil akhir dibatasi cap.
        val exponent = (attempt - 1).coerceAtMost(MAX_BACKOFF_EXPONENT)
        val delayMs = (AppConstants.PHPMYADMIN_WATCHDOG_BASE_DELAY_MS shl exponent)
            .coerceAtMost(AppConstants.PHPMYADMIN_WATCHDOG_MAX_DELAY_MS)
        return Decision.Restart(delayMs = delayMs, attempt = attempt)
    }

    /**
     * Format ekor log untuk ditampilkan: [maxLines] baris terakhir yang
     * tidak kosong, dipotong per baris agar satu baris raksasa tidak
     * memenuhi UI. Mengembalikan null bila tidak ada isi.
     */
    fun formatLogTail(lines: List<String>, maxLines: Int = 10): String? {
        val tail = lines
            .map { it.trimEnd() }
            .filter { it.isNotBlank() }
            .takeLast(maxLines)
            .map { line ->
                if (line.length > MAX_LINE_CHARS) {
                    line.take(MAX_LINE_CHARS) + "…"
                } else {
                    line
                }
            }
        return tail.joinToString("\n").ifBlank { null }
    }

    private const val MAX_LINE_CHARS = 300
    private const val MAX_BACKOFF_EXPONENT = 5
}
