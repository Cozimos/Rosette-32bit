package com.orbit.browser.newpipe

import org.schabi.newpipe.extractor.stream.Stream

/** An extractor stream with what the player and the saver need; [stream] is null for a live HLS address. */
class NpStream(
    val stream: Stream?,
    val hlsUrl: String?,
    val durationSec: Long,
    /** YouTube streams need its own data source (POST + range parameter); other sites use plain HTTP. */
    val youtube: Boolean = true
)
