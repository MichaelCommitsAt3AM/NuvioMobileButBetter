package com.nuvio.app.features.library

import platform.Foundation.NSUserDefaults

actual object WatchedArtworkStorage {
    private const val payloadKey = "watched_artwork_payload"

    // Artwork describes a title, not a profile, so the key is not profile-scoped.
    actual fun loadPayload(): String? =
        NSUserDefaults.standardUserDefaults.stringForKey(payloadKey)

    actual fun savePayload(payload: String) {
        NSUserDefaults.standardUserDefaults.setObject(payload, forKey = payloadKey)
    }
}
