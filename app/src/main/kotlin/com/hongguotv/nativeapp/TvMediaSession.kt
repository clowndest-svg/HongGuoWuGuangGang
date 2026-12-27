// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

// 系统媒体控制适配：将播放、暂停、跳转等系统指令转交应用回调。

import android.content.Context
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Handler
import android.os.Looper

internal interface MediaSessionHost {
    fun setFlags(flags: Int)
    fun setCallback(callback: MediaSession.Callback?, handler: Handler?)
    fun setMetadata(metadata: MediaMetadata)
    fun setPlaybackState(state: PlaybackState)
    fun setActive(active: Boolean)
    fun release()
}

private class PlatformMediaSessionHost(appContext: Context) : MediaSessionHost {
    private val session = MediaSession(appContext, "HongguoTV")

    override fun setFlags(flags: Int) = session.setFlags(flags)

    override fun setCallback(callback: MediaSession.Callback?, handler: Handler?) =
        session.setCallback(callback, handler)

    override fun setMetadata(metadata: MediaMetadata) = session.setMetadata(metadata)

    override fun setPlaybackState(state: PlaybackState) = session.setPlaybackState(state)

    override fun setActive(active: Boolean) {
        session.isActive = active
    }

    override fun release() = session.release()
}

/** Foreground-only session; no background playback service or extra runtime dependency. */
class TvMediaSession internal constructor(
    context: Context,
    onPlay: () -> Unit,
    onPause: () -> Unit,
    onSeek: (Long) -> Unit,
    onSkip: (Int) -> Unit,
    onStop: () -> Unit,
    sdkInt: Int,
    hostFactory: (Context) -> MediaSessionHost,
) {
    constructor(
        context: Context,
        onPlay: () -> Unit,
        onPause: () -> Unit,
        onSeek: (Long) -> Unit,
        onSkip: (Int) -> Unit,
        onStop: () -> Unit,
    ) : this(
        context,
        onPlay,
        onPause,
        onSeek,
        onSkip,
        onStop,
        Build.VERSION.SDK_INT,
        ::PlatformMediaSessionHost,
    )

    private val appContext = context.applicationContext ?: context
    private val session: MediaSessionHost =
        hostFactory(appContext).apply {
            if (sdkInt < Build.VERSION_CODES.O) {
                @Suppress("DEPRECATION")
                setFlags(
                    MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                        MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
                )
            }
            setCallback(
                object : MediaSession.Callback() {
                    override fun onPlay() = onPlay.invoke()

                    override fun onPause() = onPause.invoke()

                    override fun onSeekTo(pos: Long) = onSeek(pos)

                    override fun onSkipToNext() = onSkip(1)

                    override fun onSkipToPrevious() = onSkip(-1)

                    override fun onStop() = onStop.invoke()
                },
                Handler(Looper.getMainLooper()),
            )
        }
    private var metadataKey = ""

    fun update(
        title: String,
        episode: Int,
        duration: Long,
        position: Long,
        speed: Float,
        state: Int,
        previous: Boolean,
        next: Boolean,
    ) {
        val key = "$title/$episode/$duration"
        if (metadataKey != key) {
            metadataKey = key
            session.setMetadata(
                MediaMetadata.Builder()
                    .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                    .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, "第 ${episode+1} 集")
                    .putLong(MediaMetadata.METADATA_KEY_DURATION, duration)
                    .build()
            )
        }
        var actions =
            PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP
        if (duration > 0) actions = actions or PlaybackState.ACTION_SEEK_TO
        if (previous) actions = actions or PlaybackState.ACTION_SKIP_TO_PREVIOUS
        if (next) actions = actions or PlaybackState.ACTION_SKIP_TO_NEXT
        session.setPlaybackState(
            PlaybackState.Builder()
                .setActions(actions)
                .setState(state, position, if (state == PlaybackState.STATE_PLAYING) speed else 0f)
                .build()
        )
        session.setActive(true)
    }

    fun deactivate() {
        session.setActive(false)
    }

    fun release() {
        session.setActive(false)
        session.setCallback(null, null)
        session.release()
    }
}
