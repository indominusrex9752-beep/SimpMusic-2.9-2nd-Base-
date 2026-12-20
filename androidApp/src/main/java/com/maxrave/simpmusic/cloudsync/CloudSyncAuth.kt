package com.maxrave.simpmusic.cloudsync

import android.content.Intent
import com.maxrave.simpmusic.BuildKonfig
import io.github.jan.supabase.auth.Auth
import io.github.jan.supabase.auth.FlowType
import io.github.jan.supabase.auth.auth
import io.github.jan.supabase.auth.handleDeeplinks
import io.github.jan.supabase.auth.providers.Google
import io.github.jan.supabase.createSupabaseClient

/**
 * V23-only Supabase authentication boundary.
 *
 * Uses the public/publishable client key only. Never place a service-role key
 * or YouTube credentials in the Android application.
 */
class CloudSyncAuth {
    val isConfigured: Boolean
        get() = BuildKonfig.supabaseUrl.isNotBlank() &&
            BuildKonfig.supabasePublishableKey.isNotBlank()

    private val client by lazy {
        check(isConfigured) {
            "SimpCloud is not configured. Check SUPABASE_URL and SUPABASE_PUBLISHABLE_KEY."
        }

data class CloudCredentials(
    val userId: String,
    val accessToken: String,
)
        createSupabaseClient(
            supabaseUrl = BuildKonfig.supabaseUrl,
            supabaseKey = BuildKonfig.supabasePublishableKey,
        ) {
            install(Auth) {
                scheme = CALLBACK_SCHEME
                host = CALLBACK_HOST
                flowType = FlowType.PKCE
            }
        }
    }

    fun isCallback(intent: Intent?): Boolean =
        intent?.data?.let { it.scheme == CALLBACK_SCHEME && it.host == CALLBACK_HOST } == true

    /** Consume only the V23 OAuth callback. All ordinary app links remain untouched. */
    fun handleCallback(intent: Intent) {
        if (isCallback(intent) && isConfigured) client.handleDeeplinks(intent)
    }

    suspend fun signInWithGoogle() {
        check(isConfigured) {
            "SimpCloud is not configured. Check the V23 Supabase build configuration."
        }
        client.auth.signInWith(Google)
    }

    fun authenticatedEmail(): String? =
        if (isConfigured) client.auth.currentUserOrNull()?.email else null

    suspend fun cloudCredentials(): CloudCredentials? {
        if (!isConfigured) return null
        client.auth.refreshCurrentSession()
        val session = client.auth.currentSessionOrNull() ?: return null
        val userId = session.user?.id
            ?: client.auth.currentUserOrNull()?.id
            ?: return null
        return CloudCredentials(userId, session.accessToken)
    }

    suspend fun signOut() {
        if (isConfigured) client.auth.signOut()
    }

    private companion object {
        const val CALLBACK_SCHEME = "simpmusic29"
        const val CALLBACK_HOST = "auth-callback"
    }
}
