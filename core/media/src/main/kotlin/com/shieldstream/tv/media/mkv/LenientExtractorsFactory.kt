package com.shieldstream.tv.media.mkv

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser

@OptIn(UnstableApi::class)
class LenientExtractorsFactory : ExtractorsFactory {

    private val delegate = DefaultExtractorsFactory()

    private var subtitleParserFactory: SubtitleParser.Factory = DefaultSubtitleParserFactory()
    private var textTrackTranscodingEnabled = true

    @Synchronized
    override fun experimentalSetTextTrackTranscodingEnabled(enabled: Boolean): ExtractorsFactory {
        delegate.experimentalSetTextTrackTranscodingEnabled(enabled)
        textTrackTranscodingEnabled = enabled
        return this
    }

    @Synchronized
    override fun setSubtitleParserFactory(factory: SubtitleParser.Factory): ExtractorsFactory {
        delegate.setSubtitleParserFactory(factory)
        subtitleParserFactory = factory
        return this
    }

    @Synchronized
    override fun experimentalSetCodecsToParseWithinGopSampleDependencies(codecs: Int): ExtractorsFactory {
        delegate.experimentalSetCodecsToParseWithinGopSampleDependencies(codecs)
        return this
    }

    @Synchronized
    override fun createExtractors(): Array<Extractor> = swapMatroska(delegate.createExtractors(), false)

    @Synchronized
    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        swapMatroska(delegate.createExtractors(uri, responseHeaders), isLocalTorrentStream(uri))

    private fun isLocalTorrentStream(uri: Uri): Boolean {
        val localHost = uri.host.equals("127.0.0.1", ignoreCase = true) ||
            uri.host.equals("localhost", ignoreCase = true) ||
            uri.host == "::1"
        return uri.scheme.equals("http", ignoreCase = true) &&
            localHost &&
            uri.path.orEmpty().startsWith("/stream/")
    }

    private fun swapMatroska(
        extractors: Array<Extractor>,
        disableSeekForCues: Boolean,
    ): Array<Extractor> = Array(extractors.size) { i ->
        val e = extractors[i]
        if (e is MatroskaExtractor) {
            var flags = if (textTrackTranscodingEnabled) 0 else LenientMatroskaExtractor.FLAG_EMIT_RAW_SUBTITLE_DATA
            if (disableSeekForCues) {
                // Torrent swarms may not have the final Matroska Cues piece yet.
                // Do not block the first frame waiting for a tail piece; stream from the
                // beginning and expose the source as unseekable until a future indexed path exists.
                flags = flags or LenientMatroskaExtractor.FLAG_DISABLE_SEEK_FOR_CUES
            }
            LenientMatroskaExtractor(subtitleParserFactory, flags)
        } else {
            e
        }
    }
}
