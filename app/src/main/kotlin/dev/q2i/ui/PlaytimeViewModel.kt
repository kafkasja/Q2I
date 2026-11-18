package dev.q2i.ui

import android.app.Application
import androidx.compose.runtime.Immutable
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.q2i.container
import dev.q2i.core.PlaytimeFile
import dev.q2i.core.Playtime
import dev.q2i.core.PlaytimeReport
import dev.q2i.core.SampleSchedule
import dev.q2i.footprint.FootprintPrefs
import dev.q2i.playtime.PlaytimeData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.ZoneId
import java.time.temporal.WeekFields
import java.util.Locale

@Immutable
data class PlaytimeUiState(
    val loading: Boolean = true,
    val usageAccess: Boolean = true,
    val report: PlaytimeReport? = null,
    /** Package → name: the Library's apps plus saved names of apps no longer installed. */
    val labels: Map<String, String> = emptyMap(),
    /** Installed now, so "Play" can be offered. */
    val installed: Set<String> = emptySet(),
    val goalMinutes: Int? = null,
    /** The periodic job runs (Settings → battery history or controller check), so the goal reminder can show. */
    val jobOn: Boolean = true,
    val error: String? = null,
) {
    fun label(pkg: String) = labels[pkg] ?: pkg
}

/** Library → Play time. Reads the events when opened (one query), saves the daily totals, builds the report. */
class PlaytimeViewModel(app: Application) : AndroidViewModel(app) {
    private val c = app.container
    private val _state = MutableStateFlow(PlaytimeUiState())
    val state: StateFlow<PlaytimeUiState> = _state

    fun refresh() {
        viewModelScope.launch {
            val app = getApplication<Application>()
            try {
                val s = withContext(Dispatchers.IO) {
                    val apps = c.libraryRepo.load()
                    val labels = apps.associate { it.pkg to it.label }
                    val file = PlaytimeData.sync(app, labels)
                    build(file, labels, apps.map { it.pkg }.toSet(), PlaytimeData.hasAccess(app))
                }
                _state.value = s
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                _state.update { it.copy(loading = false, error = "Q2I couldn't read your play time: ${e.message}") }
            }
        }
    }

    fun setGoal(minutes: Int?) {
        viewModelScope.launch {
            val app = getApplication<Application>()
            val file = withContext(Dispatchers.IO) {
                PlaytimeData.setGoal(app, minutes)
                PlaytimeData.store(app).read()
            }
            _state.update { it.copy(goalMinutes = file.goalMinutes) }
        }
    }

    private fun build(file: PlaytimeFile, labels: Map<String, String>, installed: Set<String>, access: Boolean): PlaytimeUiState {
        val app = getApplication<Application>()
        val today = LocalDate.now(ZoneId.systemDefault())
        return PlaytimeUiState(
            loading = false,
            usageAccess = access,
            report = Playtime.report(file, today, firstDayOfWeek()),
            labels = file.labels + labels,
            installed = installed,
            goalMinutes = file.goalMinutes,
            jobOn = SampleSchedule.periodMinutes(FootprintPrefs.history(app), FootprintPrefs.controllerCheck(app)) != null,
        )
    }

    companion object {
        fun firstDayOfWeek(): java.time.DayOfWeek = WeekFields.of(Locale.getDefault()).firstDayOfWeek
    }
}
