package dev.q2i.launch

import dev.q2i.core.SessionPhase
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update

/** [id] = launch time in ms; tells two sessions of the same game apart. */
data class ActiveSession(val id: Long, val pkg: String, val phase: SessionPhase)

data class LaunchProblem(val pkg: String, val kind: ProblemKind)

/** Process-wide session status, shared by the service and the Library screen. One instance in AppContainer. */
class GameSessions {
    private val _active = MutableStateFlow<ActiveSession?>(null)
    val active: StateFlow<ActiveSession?> = _active
    private val _problem = MutableStateFlow<LaunchProblem?>(null)
    val problem: StateFlow<LaunchProblem?> = _problem

    fun update(id: Long, pkg: String, phase: SessionPhase) {
        _active.value = ActiveSession(id, pkg, phase)
    }

    fun report(p: LaunchProblem?) {
        _problem.value = p
    }

    /** Clears only session [id]: a cancelled watcher must not clear the session that replaced it. */
    fun clearIf(id: Long) = _active.update { if (it?.id == id) null else it }

    fun clear() {
        _active.value = null
    }
}
