package com.nuvio.app.features.library

import android.content.Context
import android.content.SharedPreferences

actual object WatchedArtworkStorage {
    private const val preferencesName = "nuvio_watched_artwork"
    private const val payloadKey = "watched_artwork_payload"

    private var preferences: SharedPreferences? = null

    fun initialize(context: Context) {
        preferences = context.getSharedPreferences(preferencesName, Context.MODE_PRIVATE)
    }

    // Artwork describes a title, not a profile, so the key is not profile-scoped.
    actual fun loadPayload(): String? = preferences?.getString(payloadKey, null)

    actual fun savePayload(payload: String) {
        preferences?.edit()?.putString(payloadKey, payload)?.apply()
    }
}
