package dev.q2i.core

/** Restart and power off through the system connection. Both commands are fixed strings; nothing else is run. */
enum class PowerAction(val command: String, val title: String) {
    RESTART("svc power reboot", "Restart"),
    POWER_OFF("svc power shutdown", "Power off"),
}
