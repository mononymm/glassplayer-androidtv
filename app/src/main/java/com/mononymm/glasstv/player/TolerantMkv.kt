package com.mononymm.glasstv.player

import android.net.Uri
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.DataReader
import androidx.media3.common.Format
import androidx.media3.common.util.ParsableByteArray
import androidx.media3.common.util.UnstableApi
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.Extractor
import androidx.media3.extractor.ExtractorInput
import androidx.media3.extractor.ExtractorOutput
import androidx.media3.extractor.PositionHolder
import androidx.media3.extractor.ExtractorsFactory
import androidx.media3.extractor.SeekMap
import androidx.media3.extractor.TrackOutput
import androidx.media3.extractor.mkv.MatroskaExtractor
import androidx.media3.extractor.text.DefaultSubtitleParserFactory
import androidx.media3.extractor.text.SubtitleParser
import androidx.media3.extractor.text.SubtitleTranscodingExtractorOutput
import java.io.ByteArrayOutputStream
import java.util.zip.Inflater

/**
 * ExoPlayer's Matroska reader only understands one kind of track compression ("header stripping")
 * and rejects the whole file when any track uses zlib, which MKVToolNix applies to PGS and VobSub
 * subtitle tracks by default. That showed up as ERROR_CODE_PARSING_CONTAINER_MALFORMED on files
 * that Kodi and mpv (both FFmpeg-based) play fine. This reader accepts zlib-compressed tracks and
 * inflates their frames before anything else sees them; everything else is ExoPlayer's own reader.
 */
@OptIn(UnstableApi::class)
class TolerantMatroskaExtractor(
    private val subtitleParsers: SubtitleParser.Factory,
    private val transcodeSubtitles: Boolean,
) : Extractor {
    private val mkv = ZlibAwareMatroska(subtitleParsers)

    override fun sniff(input: ExtractorInput): Boolean = mkv.sniff(input)

    override fun init(output: ExtractorOutput) {
        // Inflate first, then (as ExoPlayer would) turn subtitles into cues.
        val inner = if (transcodeSubtitles) SubtitleTranscodingExtractorOutput(output, subtitleParsers) else output
        mkv.init(InflatingOutput(inner, mkv.zlibTracks))
    }

    override fun read(input: ExtractorInput, seekPosition: PositionHolder): Int = mkv.read(input, seekPosition)
    override fun seek(position: Long, timeUs: Long) = mkv.seek(position, timeUs)
    override fun release() = mkv.release()
}

/** ExoPlayer's Matroska reader, told to let zlib-compressed tracks through (noting which they are). */
@OptIn(UnstableApi::class)
private class ZlibAwareMatroska(subtitleParsers: SubtitleParser.Factory) :
    MatroskaExtractor(subtitleParsers, FLAG_EMIT_RAW_SUBTITLE_DATA) {

    val zlibTracks = HashSet<Int>()
    private var trackNumber = -1

    override fun startMasterElement(id: Int, contentPosition: Long, contentSize: Long) {
        if (id == ID_TRACK_ENTRY) trackNumber = -1
        super.startMasterElement(id, contentPosition, contentSize)
    }

    override fun integerElement(id: Int, value: Long) {
        when {
            id == ID_TRACK_NUMBER -> trackNumber = value.toInt()
            id == ID_CONTENT_COMPRESSION_ALGORITHM && value == 0L -> {
                // zlib: handled here instead of failing the whole file
                if (trackNumber >= 0) zlibTracks += trackNumber
                return
            }
        }
        super.integerElement(id, value)
    }

    private companion object {
        const val ID_TRACK_ENTRY = 0xAE
        const val ID_TRACK_NUMBER = 0xD7
        const val ID_CONTENT_COMPRESSION_ALGORITHM = 0x4254
    }
}

/** Hands out inflating track outputs for the zlib-compressed tracks. */
@OptIn(UnstableApi::class)
private class InflatingOutput(private val out: ExtractorOutput, private val zlib: Set<Int>) : ExtractorOutput {
    override fun track(id: Int, type: Int): TrackOutput {
        val t = out.track(id, type)
        return if (id in zlib) InflatingTrackOutput(t) else t
    }

    override fun endTracks() = out.endTracks()
    override fun seekMap(seekMap: SeekMap) = out.seekMap(seekMap)
}

/** Collects each compressed frame, inflates it and passes it on whole. */
@OptIn(UnstableApi::class)
private class InflatingTrackOutput(private val out: TrackOutput) : TrackOutput {
    private val pending = ByteArrayOutputStream()
    private val scratch = ByteArray(16 * 1024)

    override fun format(format: Format) = out.format(format)

    override fun sampleData(input: DataReader, length: Int, allowEndOfInput: Boolean, sampleDataPart: Int): Int {
        val n = input.read(scratch, 0, minOf(length, scratch.size))
        if (n == C.RESULT_END_OF_INPUT) {
            if (allowEndOfInput) return C.RESULT_END_OF_INPUT
            throw java.io.EOFException()
        }
        pending.write(scratch, 0, n)
        return n
    }

    override fun sampleData(data: ParsableByteArray, length: Int, sampleDataPart: Int) {
        pending.write(data.data, data.position, length)
        data.skipBytes(length)
    }

    override fun sampleMetadata(timeUs: Long, flags: Int, size: Int, offset: Int, cryptoData: TrackOutput.CryptoData?) {
        val all = pending.toByteArray()
        pending.reset()
        val end = (all.size - offset).coerceIn(0, all.size)
        val start = (end - size).coerceAtLeast(0)
        if (end < all.size) pending.write(all, end, all.size - end)   // bytes of the next frame
        val frame = inflate(all, start, end - start)
        out.sampleData(ParsableByteArray(frame), frame.size)
        out.sampleMetadata(timeUs, flags, frame.size, 0, cryptoData)
    }

    private fun inflate(src: ByteArray, off: Int, len: Int): ByteArray {
        val inf = Inflater()
        return try {
            inf.setInput(src, off, len)
            val result = ByteArrayOutputStream(len * 4)
            val buf = ByteArray(32 * 1024)
            while (!inf.finished()) {
                val n = inf.inflate(buf)
                if (n == 0 && (inf.needsInput() || inf.needsDictionary())) break
                result.write(buf, 0, n)
            }
            result.toByteArray()
        } catch (_: Exception) {
            src.copyOfRange(off, off + len)   // not actually compressed: pass it through
        } finally {
            inf.end()
        }
    }
}

/** ExoPlayer's usual set of file readers, with the Matroska one swapped for [TolerantMatroskaExtractor]. */
@OptIn(UnstableApi::class)
class GlassExtractorsFactory : ExtractorsFactory {
    private val base = DefaultExtractorsFactory()
    private var subtitleParsers: SubtitleParser.Factory = DefaultSubtitleParserFactory()
    private var transcode = true

    override fun setSubtitleParserFactory(subtitleParserFactory: SubtitleParser.Factory): ExtractorsFactory {
        subtitleParsers = subtitleParserFactory
        base.setSubtitleParserFactory(subtitleParserFactory)
        return this
    }

    @Deprecated("mirrors ExoPlayer's own")
    override fun experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled: Boolean): ExtractorsFactory {
        transcode = textTrackTranscodingEnabled
        @Suppress("DEPRECATION")
        base.experimentalSetTextTrackTranscodingEnabled(textTrackTranscodingEnabled)
        return this
    }

    override fun createExtractors(): Array<Extractor> = swap(base.createExtractors())

    override fun createExtractors(uri: Uri, responseHeaders: Map<String, List<String>>): Array<Extractor> =
        swap(base.createExtractors(uri, responseHeaders))

    private fun swap(list: Array<Extractor>): Array<Extractor> =
        list.map { if (it is MatroskaExtractor) TolerantMatroskaExtractor(subtitleParsers, transcode) else it }.toTypedArray()
}
