package com.maxrave.simpmusic.cloudsync

import android.content.Intent
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import org.koin.android.ext.android.inject

class CloudSyncActivity : AppCompatActivity() {
    private val cloudSyncAuth: CloudSyncAuth by inject()
    private val playbackSync: CloudSyncPlaybackSync by inject()
    private val settingsSync: CloudSyncSettingsSync by inject()
    private val emailState = mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleAuthIntent(intent)
        emailState.value = cloudSyncAuth.authenticatedEmail()
        setContent {
            val scope = rememberCoroutineScope()
            var busy by remember { mutableStateOf(false) }
            var error by remember { mutableStateOf<String?>(null) }
            var status by remember { mutableStateOf("SimpCloud has not been synced yet.") }
            val email = emailState.value

            MaterialTheme {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = MaterialTheme.colorScheme.background,
                ) {
                    Column(
                        modifier = Modifier.fillMaxSize().padding(24.dp),
                        verticalArrangement = Arrangement.spacedBy(18.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            OutlinedButton(onClick = { finish() }) { Text("Back") }
                            Spacer(Modifier.width(12.dp))
                            Text("SimpCloud Sync", style = MaterialTheme.typography.headlineSmall)
                        }

                        Text(
                            "Connect your Google account to synchronize listening history across your SimpMusic devices.",
                            style = MaterialTheme.typography.bodyLarge,
                        )

                        Card(
                            modifier = Modifier.fillMaxWidth(),
                            shape = RoundedCornerShape(20.dp),
                            colors = CardDefaults.cardColors(
                                containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            ),
                        ) {
                            Column(
                                modifier = Modifier.fillMaxWidth().padding(20.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                Text(
                                    if (email.isNullOrBlank()) "Not connected" else "Google account connected",
                                    style = MaterialTheme.typography.titleMedium,
                                )
                                if (!email.isNullOrBlank()) {
                                    Text(email, style = MaterialTheme.typography.bodyMedium)
                                } else {
                                    Text(
                                        "Your YouTube Music account remains separate from your SimpCloud identity.",
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }

                                if (!cloudSyncAuth.isConfigured) {
                                    Text(
                                        "SimpCloud is not configured in this build. The Supabase URL and publishable key must be supplied through the repository's build secrets.",
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                } else if (email.isNullOrBlank()) {
                                    Button(
                                        onClick = {
                                            error = null
                                            scope.launch {
                                                busy = true
                                                try {
                                                    cloudSyncAuth.signInWithGoogle()
                                                } catch (cancel: CancellationException) {
                                                    throw cancel
                                                } catch (failure: Exception) {
                                                    error = failure.message ?: "Google sign-in could not be started."
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        },
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text("Continue with Google")
                                    }
                                } else {
                                    Button(
                                        onClick = {
                                            error = null
                                            scope.launch {
                                                busy = true
                                                try {
                                                    val result = playbackSync.syncNow()
                                                    val settings = settingsSync.syncNow()
                                                    status = "Sync complete: ${result.uploaded} new plays uploaded, ${result.downloaded} plays downloaded; ${settings.uploadedCategories} settings categories uploaded and ${settings.downloadedCategories} applied from cloud."
                                                } catch (cancel: CancellationException) {
                                                    throw cancel
                                                } catch (failure: Exception) {
                                                    error = failure.message ?: "SimpCloud sync failed."
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        },
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text("Sync SimpCloud")
                                    }
                                    Text(status, style = MaterialTheme.typography.bodySmall)
                                    OutlinedButton(
                                        onClick = {
                                            error = null
                                            scope.launch {
                                                busy = true
                                                try {
                                                    cloudSyncAuth.signOut()
                                                    emailState.value = null
                                                    status = "Disconnected from SimpCloud."
                                                } catch (cancel: CancellationException) {
                                                    throw cancel
                                                } catch (failure: Exception) {
                                                    error = failure.message ?: "Could not sign out."
                                                } finally {
                                                    busy = false
                                                }
                                            }
                                        },
                                        enabled = !busy,
                                        modifier = Modifier.fillMaxWidth(),
                                    ) {
                                        Text("Sign out")
                                    }
                                }

                                if (error != null) {
                                    Text(error.orEmpty(), color = MaterialTheme.colorScheme.error)
                                }
                                if (busy) {
                                    Spacer(Modifier.height(2.dp))
                                    CircularProgressIndicator()
                                }
                            }
                        }

                        Text(
                            "SimpCloud uses your Google identity for account sign-in. It does not upload YouTube cookies or passwords. Automatic listening-history and approved settings sync is scheduled at app launch and periodically when a network is available. Sensitive credentials and provider tokens are excluded.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleAuthIntent(intent)
        emailState.value = cloudSyncAuth.authenticatedEmail()
    }

    override fun onResume() {
        super.onResume()
        emailState.value = cloudSyncAuth.authenticatedEmail()
    }

    private fun handleAuthIntent(intent: Intent?) {
        if (cloudSyncAuth.isCallback(intent)) {
            intent?.let(cloudSyncAuth::handleCallback)
        }
    }
}
