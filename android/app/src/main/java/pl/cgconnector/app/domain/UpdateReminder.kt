package pl.cgconnector.app.domain

import java.time.Duration
import java.time.Instant

/** Kiedy powiadomić o nowszej wersji: od razu po jej wydaniu, potem co [REPEAT_AFTER], póki nie jest zainstalowana. */
object UpdateReminder {
    val REPEAT_AFTER: Duration = Duration.ofDays(3)

    fun isDue(
        version: String,
        notifiedVersion: String?,
        notifiedAt: Instant?,
        now: Instant,
    ): Boolean =
        version != notifiedVersion ||
            notifiedAt == null ||
            // Zegar telefonu cofnięty: data „z przyszłości” nie może wyciszyć przypomnień.
            notifiedAt.isAfter(now) ||
            Duration.between(notifiedAt, now) >= REPEAT_AFTER
}
