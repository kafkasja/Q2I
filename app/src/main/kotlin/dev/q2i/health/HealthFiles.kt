package dev.q2i.health

import android.content.Context
import dev.q2i.container
import dev.q2i.core.ControllerLog
import dev.q2i.core.SessionReportStore
import java.io.File

/** Health's own history files next to the other state files (controllers.csv, session-reports.json). One per process. */
object HealthFiles {
    @Volatile private var controllerLog: ControllerLog? = null
    @Volatile private var sessionStore: SessionReportStore? = null

    fun controllers(context: Context): ControllerLog = controllerLog ?: synchronized(this) {
        controllerLog ?: ControllerLog(File(context.container.store.dir, "controllers.csv")).also { controllerLog = it }
    }

    fun sessions(context: Context): SessionReportStore = sessionStore ?: synchronized(this) {
        sessionStore ?: SessionReportStore(context.container.store.dir).also { sessionStore = it }
    }
}
