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

        /** Restart berturut-turut habis; berhenti dan laporkan error. */
        data object GiveUp : Decision
    }

    /**
     * [consecutiveRestarts] = restart berturut-turut yang sudah dicoba
     * sejak terakhir sehat. [healthyDurationMs] = berapa lama server
     * sehat terus-menerus sebelum mati kali ini; bila melewati ambang
     * reset, hitungan restart dianggap mulai dari nol lagi (kematian
     * sesekali setelah lama sehat bukan crash-loop).
     */
    fun decide(consecutiveRestarts: Int, healthyDurationMs: Long): Decision {
        val effectiveRestarts =
            if (healthyDurationMs >= AppConstants.PHPMYADMIN_WATCHDOG_RESET_HEALTHY_MS) {
                0
            } else {
                consecutiveRestarts
            }
        if (effectiveRestarts >= AppConstants.PHPMYADMIN_WATCHDOG_MAX_RESTARTS) {
            return Decision.GiveUp
        }
        val attempt = effectiveRestarts + 1
        // Backoff naik: 1s, 2s, 4s, 8s, 16s (dibatasi maks restart).
        val delayMs = AppConstants.PHPMYADMIN_WATCHDOG_BASE_DELAY_MS shl (attempt - 1)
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
}
