package com.orbit.browser.newpipe

import android.net.Uri
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.DefaultDashChunkSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeOtfDashManifestCreator
import org.schabi.newpipe.extractor.services.youtube.dashmanifestcreators.YoutubeProgressiveDashManifestCreator
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.VideoStream
import java.io.ByteArrayInputStream

/** Builds the player source for an extractor stream the way NewPipe does (its YouTube data source included). */
@androidx.annotation.OptIn(UnstableApi::class)
object NewPipeSources {

    private fun yt(range: Boolean, rn: Boolean) =
        YoutubeHttpDataSource.Factory().setRangeParameterEnabled(range).setRnParameterEnabled(rn)

    private fun item(url: String, md: MediaMetadata) =
        MediaItem.Builder().setUri(Uri.parse(url)).setMediaMetadata(md).build()

    fun create(np: NpStream, md: MediaMetadata): MediaSource {
        val s = np.stream
        if (s == null) {
            return HlsMediaSource.Factory(yt(false, false)).createMediaSource(item(np.hlsUrl.orEmpty(), md))
        }
        return when (s.deliveryMethod) {
            DeliveryMethod.PROGRESSIVE_HTTP -> {
                val adaptive = (s is VideoStream && s.isVideoOnly) || s is AudioStream
                val itag = s.itagItem
                if (adaptive && itag != null) {
                    try {
                        dash(YoutubeProgressiveDashManifestCreator.fromProgressiveStreamingUrl(s.content, itag, np.durationSec), s, md)
                    } catch (_: Exception) {
                        progressive(s.content, md)
                    }
                } else progressive(s.content, md)
            }
            DeliveryMethod.DASH ->
                dash(YoutubeOtfDashManifestCreator.fromOtfStreamingUrl(s.content, s.itagItem!!, np.durationSec), s, md)
            DeliveryMethod.HLS ->
                HlsMediaSource.Factory(yt(false, false)).createMediaSource(item(s.content, md))
            else -> throw IllegalStateException("unsupported delivery ${s.deliveryMethod}")
        }
    }

    private fun progressive(url: String, md: MediaMetadata): MediaSource =
        ProgressiveMediaSource.Factory(yt(false, true)).createMediaSource(item(url, md))

    private fun dash(manifest: String, s: org.schabi.newpipe.extractor.stream.Stream, md: MediaMetadata): MediaSource {
        val parsed = DashManifestParser().parse(
            Uri.parse(s.manifestUrl.orEmpty()), ByteArrayInputStream(manifest.toByteArray(Charsets.UTF_8))
        )
        val f = yt(true, true)
        return DashMediaSource.Factory(DefaultDashChunkSource.Factory(f), f)
            .createMediaSource(parsed, item(s.content, md))
    }
}
