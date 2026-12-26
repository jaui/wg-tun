package com.github.jaui.wgtun.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/** Settings that apply to the app as a whole rather than to one profile. */
class AppSettings(private val store: DataStore<Preferences>) {

    constructor(context: Context) : this(context.dataStore)

    private object Keys {
        val blockOnFailure = booleanPreferencesKey("block_on_failure")
    }

    /**
     * Whether a tunnel that fails for good keeps holding its traffic back.
     *
     * Off unless switched on: a phone that is suddenly offline is a surprise, and only somebody
     * who asked for it will understand why.
     */
    val blockOnFailure: Flow<Boolean> = store.data.map { it[Keys.blockOnFailure] ?: false }

    suspend fun setBlockOnFailure(block: Boolean) {
        store.edit { it[Keys.blockOnFailure] = block }
    }
}
