package io.github.zawa356.romlogger.core.sync

import kotlinx.serialization.json.Json

/**
 * JSON configurations for wire v1.
 *
 * Server models use `extra="forbid"`, so requests must contain only known keys:
 * - [batch] omits null optionals. Event/gap records must not carry `sequence`,
 *   `profile_revision_id` or `values` keys at all (even as null).
 * - [keepNulls] emits nulls. Needed where the server requires a key that may be null
 *   (`acquisition.last_observed_at`, `acquisition.recent_hz`); every other nullable key of
 *   status/claim/report/reconcile also accepts an explicit null.
 * Both encode defaults so `protocol_version` is always present.
 * [response] is lenient: unknown keys in responses are ignored.
 */
object WireJson {
    val batch: Json = Json {
        encodeDefaults = true
        explicitNulls = false
    }
    val keepNulls: Json = Json {
        encodeDefaults = true
        explicitNulls = true
    }
    val response: Json = Json {
        ignoreUnknownKeys = true
        explicitNulls = false
        isLenient = false
    }
}
