/* SPDX-License-Identifier: Apache-2.0
 *
 * Copyright © 2026 deeps kaskad
 */

package org.amnezia.awg.panel

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

/** A signed-in panel session: where the panel lives, who signed in and the bearer token. */
data class PanelSession(val server: String, val email: String, val token: String, val expiresAt: Long? = null)

/**
 * Keeps the panel session in the app-private preferences. The token lives 30 days on the server
 * side; an expired session must ask the user to sign in again, never silently drop the
 * configuration.
 *
 * The session and the sign-in prefill live in EncryptedSharedPreferences, so the bearer token
 * is not stored in the clear. A session written before encryption existed is moved over once,
 * on first open; if the Android KeyStore is broken the store falls back to the plain file
 * rather than signing the user out.
 */
class PanelSessionStore(context: Context) {

    private val prefs = openPrefs(context.applicationContext)

    var session: PanelSession?
        get() {
            val server = prefs.getString(KEY_SERVER, null) ?: return null
            val email = prefs.getString(KEY_EMAIL, null) ?: return null
            val token = prefs.getString(KEY_TOKEN, null) ?: return null
            return PanelSession(server, email, token, prefs.getLong(KEY_EXPIRES_AT, 0).takeIf { it > 0 })
        }
        set(value) {
            prefs
                .edit()
                .apply {
                    if (value == null) {
                        remove(KEY_SERVER)
                        remove(KEY_EMAIL)
                        remove(KEY_TOKEN)
                        remove(KEY_EXPIRES_AT)
                    } else {
                        putString(KEY_SERVER, value.server)
                        putString(KEY_EMAIL, value.email)
                        putString(KEY_TOKEN, value.token)
                        if (value.expiresAt != null) putLong(KEY_EXPIRES_AT, value.expiresAt)
                        else remove(KEY_EXPIRES_AT)
                    }
                }
                .apply()
        }

    /** The configuration bound to this device, if any. */
    var selectedConfigId: Int?
        get() = prefs.getInt(KEY_SELECTED_CONFIG, -1).takeIf { it > 0 }
        set(value) {
            prefs.edit().putInt(KEY_SELECTED_CONFIG, value ?: -1).apply()
        }

    /** Last server and email, so the sign-in form is prefilled after signing out. */
    var lastServer: String?
        get() = prefs.getString(KEY_LAST_SERVER, null)
        set(value) = prefs.edit().putString(KEY_LAST_SERVER, value).apply()

    var lastEmail: String?
        get() = prefs.getString(KEY_LAST_EMAIL, null)
        set(value) = prefs.edit().putString(KEY_LAST_EMAIL, value).apply()

    fun clear() {
        prefs.edit().clear().apply()
    }

    private companion object {
        const val TAG = "PanelSessionStore"
        const val PREFS_NAME = "panel_session"
        const val ENCRYPTED_PREFS_NAME = "panel_session_enc"
        const val KEY_SERVER = "server"
        const val KEY_EMAIL = "email"
        const val KEY_TOKEN = "token"
        const val KEY_EXPIRES_AT = "expires_at"
        const val KEY_SELECTED_CONFIG = "selected_config_id"
        const val KEY_LAST_SERVER = "last_server"
        const val KEY_LAST_EMAIL = "last_email"

        @Volatile private var cached: SharedPreferences? = null

        /** One encrypted instance per process; opening it touches the KeyStore. */
        fun openPrefs(context: Context): SharedPreferences =
            cached ?: synchronized(this) {
                cached ?: createPrefs(context).also { cached = it }
            }

        private fun createPrefs(context: Context): SharedPreferences {
            val encrypted = try {
                val masterKey =
                    MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                        .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                        .build()
                EncryptedSharedPreferences.create(
                    context,
                    ENCRYPTED_PREFS_NAME,
                    masterKey,
                    EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                    EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
                )
            } catch (e: Exception) {
                Log.w(TAG, "Encrypted preferences unavailable, using plain storage", e)
                null
            } ?: return context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            migrateLegacy(context, encrypted)
            return encrypted
        }

        /** One-way move of a pre-encryption session; the plain copy is dropped afterwards. */
        private fun migrateLegacy(context: Context, encrypted: SharedPreferences) {
            try {
                val legacy = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                if (!legacy.contains(KEY_SERVER)) return
                if (encrypted.contains(KEY_SERVER)) {
                    // Both copies exist: the encrypted one is current, drop the stale plain one.
                    legacy.edit().remove(KEY_SERVER).remove(KEY_EMAIL).remove(KEY_TOKEN)
                        .remove(KEY_EXPIRES_AT).apply()
                    return
                }
                val moved =
                    encrypted.edit().apply {
                        putString(KEY_SERVER, legacy.getString(KEY_SERVER, null))
                        putString(KEY_EMAIL, legacy.getString(KEY_EMAIL, null))
                        putString(KEY_TOKEN, legacy.getString(KEY_TOKEN, null))
                        if (legacy.contains(KEY_EXPIRES_AT)) {
                            putLong(KEY_EXPIRES_AT, legacy.getLong(KEY_EXPIRES_AT, 0))
                        }
                        if (legacy.contains(KEY_SELECTED_CONFIG)) {
                            putInt(KEY_SELECTED_CONFIG, legacy.getInt(KEY_SELECTED_CONFIG, -1))
                        }
                        putString(KEY_LAST_SERVER, legacy.getString(KEY_LAST_SERVER, null))
                        putString(KEY_LAST_EMAIL, legacy.getString(KEY_LAST_EMAIL, null))
                    }.commit()
                if (moved) legacy.edit().clear().apply()
            } catch (e: Exception) {
                Log.w(TAG, "Session migration failed, keeping the plain copy", e)
            }
        }
    }
}
