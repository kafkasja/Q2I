package dev.q2i.core

import kotlinx.serialization.json.Json as KJson

internal val Json = KJson {
    ignoreUnknownKeys = true
    explicitNulls = false
    encodeDefaults = true
}
