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

package io.github.mkckr0.audio_share_app.ui

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.os.bundleOf
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import io.github.mkckr0.audio_share_app.R
import io.github.mkckr0.audio_share_app.model.AppSettingsKeys
import io.github.mkckr0.audio_share_app.model.Asset
import io.github.mkckr0.audio_share_app.model.Channel
import io.github.mkckr0.audio_share_app.model.appSettingsDataStore
import io.github.mkckr0.audio_share_app.model.getBoolean
import io.github.mkckr0.audio_share_app.service.PlaybackService
import io.github.mkckr0.audio_share_app.ui.screen.MainScreen
import io.github.mkckr0.audio_share_app.ui.theme.AppTheme
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.guava.await
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val tag = MainActivity::class.simpleName

    private var _mediaController: MediaController? = null
    private var _mediaControllerFuture: ListenableFuture<MediaController>? = null

    // Whether playback is running. The session is released while playback is
    // stopped when Bluetooth media buttons are disabled, so the controller can
    // disconnect at any time and is reconnected on demand.
    var playbackStarted by mutableStateOf(false)
        private set

    private val _stateListener = object : Player.Listener {
        override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
            playbackStarted = playWhenReady
        }
    }

    private val _controllerListener = object : MediaController.Listener {
        override fun onDisconnected(controller: MediaController) {
            Log.d(tag, "media controller disconnected")
            if (controller === _mediaController) {
                _mediaController = null
                playbackStarted = false
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()
        setContent {
            AppTheme {
                MainScreen()
            }
        }

        // create notification channel
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val notificationManager =
                getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                Channel.UPDATE.id,
                Channel.UPDATE.title,
                Channel.UPDATE.importance
            )
            notificationManager.createNotificationChannel(channel)
        }

        // request permissions
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 0)
        }

        // auto start playback
        MainScope().launch {
            val appSettings = appSettingsDataStore.data.first()
            val autoStart = appSettings[booleanPreferencesKey(AppSettingsKeys.START_PLAYBACK_WHEN_APP_START)] ?: getBoolean(
                R.bool.default_start_playback_when_app_start)

            if (autoStart) {
                awaitMediaController().play()
            }
        }

        // a cold start delivers the notification intent here, not to onNewIntent
        if (savedInstanceState == null) {
            handleIntent(intent)
        }
    }

    override fun onStart() {
        super.onStart()
        // keep the started state in sync while visible; this also reconnects the
        // controller if the session was released while playback was stopped
        MainScope().launch {
            awaitMediaController()
        }
    }

    override fun onDestroy() {
        _mediaController?.run {
            runCatching { removeListener(_stateListener) }
            release()
        }
        _mediaController = null
        _mediaControllerFuture?.let { MediaController.releaseFuture(it) }
        _mediaControllerFuture = null

        super.onDestroy()
    }

    private fun buildMediaControllerFuture(): ListenableFuture<MediaController> {
        val sessionToken =
            SessionToken(this, ComponentName(this, PlaybackService::class.java))
        return MediaController.Builder(this, sessionToken)
            .setConnectionHints(bundleOf("src" to "MainActivity"))
            .setListener(_controllerListener)
            .buildAsync()
    }

    suspend fun awaitMediaController(): MediaController {
        _mediaController?.let { return it }
        val future = _mediaControllerFuture ?: buildMediaControllerFuture().also {
            _mediaControllerFuture = it
        }
        val controller = future.await()
        if (_mediaControllerFuture === future) {
            _mediaControllerFuture = null
        }
        if (_mediaController !== controller) {
            _mediaController?.run {
                runCatching { removeListener(_stateListener) }
            }
            _mediaController = controller
            controller.addListener(_stateListener)
        }
        playbackStarted = controller.playWhenReady
        return controller
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntent(intent)
    }

    private fun handleIntent(intent: Intent) {
        // tap update notification to start downloading
        if (intent.getStringExtra("action") == "update") {

            val apkAsset = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra("apkAsset", Asset::class.java)!!
            } else {
                @Suppress("DEPRECATION") intent.getParcelableExtra("apkAsset")!!
            }

            // download via Browser
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(apkAsset.browserDownloadUrl)))

            /*
            // download via DownloadManager
            val downloadManager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
            val preferences = PreferenceManager.getDefaultSharedPreferences(application)
            var downloadId = preferences.getLong("update_download_id", -1)
            if (downloadManager.getUriForDownloadedFile(downloadId) != null) {
                val cursor =
                    downloadManager.query(DownloadManager.Query().setFilterById(downloadId))
                val index = cursor.getColumnIndex(DownloadManager.COLUMN_TITLE)
                if (cursor.moveToFirst() && cursor.getString(index) == apkAsset.name) {
                    @Suppress("NAME_SHADOWING") val intent = Intent(Intent.ACTION_VIEW)
                    intent.setDataAndType(
                        downloadManager.getUriForDownloadedFile(downloadId),
                        downloadManager.getMimeTypeForDownloadedFile(downloadId)
                    )
                    intent.setFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    startActivity(intent)
                }
                cursor.close()
            } else {
                downloadManager.remove(downloadId)
                preferences.edit().remove("update_download_id").apply()

                // Enqueue a new download
                val request =
                    DownloadManager.Request(Uri.parse(apkAsset.browserDownloadUrl)).apply {
                        setTitle(apkAsset.name)
                        setDestinationInExternalFilesDir(
                            this@MainActivity, null, apkAsset.name
                        )
                        setNotificationVisibility(
                            DownloadManager.Request.VISIBILITY_VISIBLE.or(
                                DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                            )
                        )
                    }
                downloadId = downloadManager.enqueue(request)
                preferences.edit().putLong("update_download_id", downloadId).apply()
                Log.d(tag, "download ${apkAsset.name} $downloadId")
            }
            // */
        }
    }

}
