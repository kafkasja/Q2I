package dev.q2i.core

enum class HealthAlertKind { STANDBY, CONTROLLER, SESSION }

/** A Health finding worth showing on Overview. [id] is stable for the same finding, so "Not now" sticks. */
data class HealthAlert(val id: String, val kind: HealthAlertKind, val title: String, val body: String, val pkg: String? = null)

object HealthAlerts {
    /** Newest-first relevant findings: abnormal standby drain, controller warnings, and a recent problem game close. */
    fun from(
        standby: StandbyReport?,
        autoSleepMs: Long?,
        controllers: List<ControllerAlert>,
        lastSession: SessionReport?,
        sessionLabel: (String) -> String,
        nowEpochS: Long,
    ): List<HealthAlert> = buildList {
        if (standby != null && standby.abnormal) {
            add(
                HealthAlert(
                    "standby:${standby.fromEpochS}", HealthAlertKind.STANDBY,
                    StandbyAnalyzer.headline(standby),
                    StandbyAnalyzer.advice(standby, autoSleepMs).firstOrNull() ?: "See Settings > Health details.",
                ),
            )
        }
        controllers.forEach { a ->
            val (title, body) = ControllerAnalyzer.text(a)
            add(HealthAlert("controller:${a.kind.name.lowercase()}:${a.side.lowercase()}:${a.pct}", HealthAlertKind.CONTROLLER, title, body))
        }
        if (lastSession != null && lastSession.problem) {
            val ended = runCatching { java.time.Instant.parse(lastSession.endedAt).epochSecond }.getOrNull()
            if (ended != null && nowEpochS - ended < 2 * 86_400) {
                val name = sessionLabel(lastSession.pkg)
                add(
                    HealthAlert(
                        "session:${lastSession.pkg}:${lastSession.endedAt}", HealthAlertKind.SESSION,
                        "$name: ${SessionReport.closeText(lastSession.close).replaceFirstChar { it.lowercase() }}",
                        if (lastSession.suggestCleanLaunch) "Clean launch frees memory before the game starts. Turn it on for this game in the Library."
                        else "If it keeps happening, check for a game update or restart the headset.",
                        lastSession.pkg,
                    ),
                )
            }
        }
    }
}
