/*
 *    Copyright 2022-2024 mkckr0 <https://github.com/mkckr0>
 *
 *    Licensed under the Apache License, Version 2.0 (the "License");
 *    you may not use this file except in compliance with the License.
 *    You may obtain a copy of the License at
 *
 *        http://www.apache.org/licenses/LICENSE-2.0
 *
 *    Unless required by applicable law or agreed to in writing, software
 *    distributed under the License is distributed on an "AS IS" BASIS,
 *    WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 *    See the License for the specific language governing permissions and
 *    limitations under the License.
 */

package io.github.mkckr0.audio_share_app.service

import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.service.quicksettings.TileService
import android.util.Log
import android.view.KeyEvent
import android.view.ViewConfiguration
import androidx.annotation.OptIn
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.CommandButton.ICON_STOP
import androidx.media3.session.CommandButton.SLOT_BACK
import androidx.media3.session.CommandButton.SLOT_BACK_SECONDARY
import androidx.media3.session.CommandButton.SLOT_FORWARD
import androidx.media3.session.CommandButton.SLOT_FORWARD_SECONDARY
import androidx.media3.session.DefaultMediaNotificationProvider
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.ConnectionResult.AcceptedResultBuilder
import androidx.media3.session.MediaSession.ConnectionResult.DEFAULT_SESSION_COMMANDS
import androidx.media3.session.MediaSessionService
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionResult
import com.google.common.util.concurrent.Futures
import com.google.common.util.concurrent.ListenableFuture
import io.github.mkckr0.audio_share_app.model.AppSettingsKeys
import io.github.mkckr0.audio_share_app.model.appSettingsDataStore
import io.github.mkckr0.audio_share_app.ui.MainActivity
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class PlaybackService : MediaSessionService() {

    private val tag = PlaybackService::class.simpleName

    private var mediaSession: MediaSession? = null

    private val scope: CoroutineScope = MainScope()

    // When enabled, media button events (e.g. play/pause from a Bluetooth headset)
    // are consumed by the session callback and never reach the player. The session
    // is also released while playback is stopped, so the system stops routing media
    // buttons here and other apps can receive them again.
    @Volatile
    private var mediaButtonsDisabled = false

    // MediaSessionService promotes itself to a foreground service and posts a "Now
    // playing" media notification whenever playback is active. When this setting is
    // off, the notification update is skipped entirely: no notification and no
    // foreground state. Playback then relies on the bound service and the system may
    // stop it while the app is in the background.
    @Volatile
    private var showPlaybackNotification = false

    private var releaseSessionJob: Job? = null

    // Some Bluetooth stacks deliver a single button press more than once (a
    // PLAY/PAUSE pair plus a PLAY_PAUSE toggle, or the same key both through the
    // session and the service receiver). Each extra event toggles playback again,
    // so a pause is immediately undone. This app has no next/previous tracks, so
    // media key downs arriving within the system double-tap window are duplicates
    // and are dropped.
    private var lastMediaButtonDownElapsed = 0L

    companion object {
        const val ACTION_STOP_SERVICE = "action_stop_service"

        // How long to keep a rebuilt but idle session before releasing it again,
        // so short-lived UI connections (quick settings tile, opening the app)
        // can still talk to the player.
        const val SESSION_RELEASE_DELAY_MS = 3000L
    }

    private val customCommandStop = SessionCommand(ACTION_STOP_SERVICE, Bundle.EMPTY)

    override fun onCreate() {
        Log.d(tag, "onCreate")
        super.onCreate()
        scope.launch {
            var firstEmission = true
            appSettingsDataStore.data
                .map {
                    it[booleanPreferencesKey(AppSettingsKeys.DISABLE_BLUETOOTH_MEDIA_BUTTONS)] ?: false
                }
                .collect { value ->
                    // The field starts as false on every service instance, so the first
                    // emission of the stored value must not be treated as a toggle.
                    val changed = !firstEmission && value != mediaButtonsDisabled
                    firstEmission = false
                    Log.d(tag, "mediaButtonsDisabled=$value (changed=$changed)")
                    mediaButtonsDisabled = value
                    if (!value) {
                        releaseSessionJob?.cancel()
                        releaseSessionJob = null
                    } else {
                        // The first emission happens right after this service (and often
                        // the session) was created, e.g. when the user taps play. Give the
                        // session the same grace period as a fresh build instead of
                        // releasing it immediately.
                        maybeReleaseSession(if (changed) 0 else SESSION_RELEASE_DELAY_MS)
                    }
                }
        }
        scope.launch {
            var firstEmission = true
            appSettingsDataStore.data
                .map {
                    it[booleanPreferencesKey(AppSettingsKeys.SHOW_PLAYBACK_NOTIFICATION)] ?: false
                }
                .collect { value ->
                    // The field starts as false on every service instance, so the first
                    // emission of the stored value must not be treated as a toggle.
                    val changed = !firstEmission && value != showPlaybackNotification
                    firstEmission = false
                    Log.d(tag, "showPlaybackNotification=$value (changed=$changed)")
                    showPlaybackNotification = value
                    if (changed) {
                        if (value) {
                            // Turned on while playing: show the notification right away
                            // instead of waiting for the next playback event.
                            maybeShowPlaybackNotification()
                        } else {
                            // Turned off while playing: remove the notification the
                            // default provider had already posted and leave the
                            // foreground state.
                            removePlaybackNotification()
                        }
                    }
                }
        }
    }

    /**
     * MediaSessionService calls this whenever the media notification should be shown,
     * updated or cancelled, and promotes itself to a foreground service with it.
     * Skipping the default implementation keeps both away when the setting is off;
     * the service then stays a plain bound service.
     */
    override fun onUpdateNotification(session: MediaSession, startInForegroundRequired: Boolean) {
        if (showPlaybackNotification) {
            super.onUpdateNotification(session, startInForegroundRequired)
        }
    }

    @OptIn(UnstableApi::class)
    private fun buildSession() {
        if (mediaSession != null) {
            return
        }
        val player = AudioPlayer(this)
        mediaSession = MediaSession.Builder(this, player)
            .setSessionActivity(
                PendingIntent.getActivity(
                    applicationContext,
                    0,
                    Intent(
                        applicationContext,
                        MainActivity::class.java
                    ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            )
            .setMediaButtonPreferences(
                listOf(
                    CommandButton.Builder(ICON_STOP)
                        .setSessionCommand(customCommandStop)
                        .setSlots(
                            SLOT_BACK,
                            SLOT_FORWARD,
                            SLOT_BACK_SECONDARY,
                            SLOT_FORWARD_SECONDARY
                        )
                        .setDisplayName("Stop")
                        .setEnabled(true)
                        .build()
                )
            )
            .setCallback(object : MediaSession.Callback {

                private val tag = "MediaSession.Callback"

                override fun onConnect(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): MediaSession.ConnectionResult {
                    Log.d(tag, "onConnect ${controller.packageName} ${controller.connectionHints}")
                    return AcceptedResultBuilder(session)
                        .setAvailableSessionCommands(
                            DEFAULT_SESSION_COMMANDS.buildUpon()
                                .add(customCommandStop).build()
                        )
                        .build()
                }

                override fun onCustomCommand(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    customCommand: SessionCommand,
                    args: Bundle
                ): ListenableFuture<SessionResult> {
                    if (customCommand.customAction == ACTION_STOP_SERVICE) {
                        Log.d(tag, "ACTION_STOP_SERVICE")
                        session.player.stop()
                        stopSelf()
                        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
                    }
                    return super.onCustomCommand(session, controller, customCommand, args)
                }

                override fun onDisconnected(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo
                ) {
                    Log.d(tag, "onDisconnected")
                    super.onDisconnected(session, controller)
                }

                override fun onMediaButtonEvent(
                    session: MediaSession,
                    controller: MediaSession.ControllerInfo,
                    intent: Intent
                ): Boolean {
                    if (mediaButtonsDisabled) {
                        // Consume the event so it is not dispatched to the player
                        Log.d(tag, "onMediaButtonEvent ignored (disabled in settings)")
                        return true
                    }
                    @Suppress("DEPRECATION")
                    val keyEvent = intent.getParcelableExtra<KeyEvent>(Intent.EXTRA_KEY_EVENT)
                    if (keyEvent != null && keyEvent.action == KeyEvent.ACTION_DOWN) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastMediaButtonDownElapsed <
                            ViewConfiguration.getDoubleTapTimeout()
                        ) {
                            Log.d(
                                tag,
                                "onMediaButtonEvent dropped duplicate (keycode=${keyEvent.keyCode})"
                            )
                            return true
                        }
                        lastMediaButtonDownElapsed = now
                    }
                    return super.onMediaButtonEvent(session, controller, intent)
                }

                override fun onPlaybackResumption(
                    mediaSession: MediaSession,
                    controller: MediaSession.ControllerInfo
                ): ListenableFuture<MediaSession.MediaItemsWithStartPosition> {
                    Log.d(tag, "onPlaybackResumption")
                    return super.onPlaybackResumption(mediaSession, controller)
                }
            })
            .build()
        player.addListener(object : Player.Listener {
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    TileService.requestListeningState(this@PlaybackService, ComponentName(this@PlaybackService, QsTileService::class.java))
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_IDLE) {
                    // Playback stopped: free the system media button session claim so
                    // Bluetooth buttons reach other apps again.
                    maybeReleaseSession(0)
                } else {
                    releaseSessionJob?.cancel()
                    releaseSessionJob = null
                }
            }
        })
        if (player.playbackState == Player.STATE_IDLE) {
            // Built without playing (e.g. the app was opened or the tile was touched
            // while stopped): release it again shortly unless playback starts.
            maybeReleaseSession(SESSION_RELEASE_DELAY_MS)
        }
    }

    private fun maybeReleaseSession(delayMs: Long) {
        releaseSessionJob?.cancel()
        releaseSessionJob = null
        if (!mediaButtonsDisabled) {
            return
        }
        val session = mediaSession ?: return
        if (session.player.playbackState != Player.STATE_IDLE) {
            return
        }
        releaseSessionJob = scope.launch {
            delay(delayMs)
            releaseSession()
        }
    }

    private fun releaseSession() {
        releaseSessionJob?.cancel()
        releaseSessionJob = null
        val session = mediaSession ?: return
        if (session.player.playbackState != Player.STATE_IDLE) {
            return
        }
        Log.d(tag, "release media session (idle, bluetooth media buttons disabled)")
        mediaSession = null
        session.player.release()
        session.release()
    }

    @OptIn(UnstableApi::class)
    private fun maybeShowPlaybackNotification() {
        val session = mediaSession ?: return
        val player = session.player
        val state = player.playbackState
        // Mirror MediaNotificationManager.shouldRunInForeground: only promote to
        // foreground while playback is actually active.
        if ((state == Player.STATE_BUFFERING || state == Player.STATE_READY) && player.playWhenReady) {
            onUpdateNotification(session, true)
        }
    }

    @OptIn(UnstableApi::class)
    private fun removePlaybackNotification() {
        // Leave the foreground state and drop the notification, even if it had been
        // detached from the foreground service (e.g. while playback was paused).
        @Suppress("DEPRECATION")
        stopForeground(true)
        val notificationManager =
            getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        notificationManager.cancel(DefaultMediaNotificationProvider.DEFAULT_NOTIFICATION_ID)
    }

    override fun onDestroy() {
        Log.d(tag, "onDestroy")
        scope.cancel()
        mediaSession?.run {
            player.release()
            release()
            mediaSession = null
        }
        super.onDestroy()
    }

    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo): MediaSession? {
        if (mediaSession == null) {
            // Only bring the session back for our own UI controllers. Media button
            // intents from the system must not recreate it while the user asked for
            // Bluetooth media buttons to be ignored.
            val isAppController = controllerInfo.connectionHints.getString("src") != null
            if (isAppController || !mediaButtonsDisabled) {
                Log.d(tag, "onGetSession buildSession (appController=$isAppController)")
                buildSession()
            }
        }
        return mediaSession
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        Log.d(tag, "onTaskRemoved")
        super.onTaskRemoved(rootIntent)
    }
}
