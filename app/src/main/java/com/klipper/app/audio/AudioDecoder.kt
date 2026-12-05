package com.klipper.app.audio

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri

/** Декодирует звук видео в моно 16 кГц PCM16 (то, что нужно и анализу громкости, и Vosk). */
object AudioDecoder {
    const val RATE = 16000

    /**
     * @param startUs начало (мкс), endUs <= 0 — до конца.
     * @param onChunk (samples, номер первого сэмпла от начала файла при 16 кГц)
     */
    fun decode(
        context: Context,
        uri: Uri,
        startUs: Long,
        endUs: Long,
        isCancelled: () -> Boolean = { false },
        onChunk: (ShortArray, Long) -> Unit
    ) {
        val extractor = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            extractor.setDataSource(context, uri, null)
            var track = -1
            var format: MediaFormat? = null
            for (i in 0 until extractor.trackCount) {
                val f = extractor.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    track = i; format = f; break
                }
            }
            if (track < 0 || format == null) return
            extractor.selectTrack(track)
            if (startUs > 0) extractor.seekTo(startUs, MediaExtractor.SEEK_TO_CLOSEST_SYNC)

            val mime = format.getString(MediaFormat.KEY_MIME)!!
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(format, null, null, 0)
            codec.start()

            var inRate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false
            var ratio = inRate / RATE.toDouble()
            var pos = 0.0
            var sum = 0.0
            var cnt = 0
            val buf = ShortArray(RATE) // порция в 1 секунду
            var bufLen = 0
            var firstSample = -1L
            var emitted = 0L

            fun emit(v: Short) {
                if (bufLen == 0 && firstSample < 0) return
                buf[bufLen++] = v
                if (bufLen == buf.size) {
                    onChunk(buf.copyOf(), firstSample + emitted)
                    emitted += bufLen
                    bufLen = 0
                }
            }

            while (!outputDone) {
                if (isCancelled()) break
                if (!inputDone) {
                    val idx = codec.dequeueInputBuffer(10_000)
                    if (idx >= 0) {
                        val ib = codec.getInputBuffer(idx)!!
                        val size = extractor.readSampleData(ib, 0)
                        val t = extractor.sampleTime
                        if (size < 0 || (endUs > 0 && t > endUs)) {
                            codec.queueInputBuffer(idx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            codec.queueInputBuffer(idx, 0, size, t, 0)
                            extractor.advance()
                        }
                    }
                }
                val out = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    out == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val nf = codec.outputFormat
                        inRate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        channels = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                        ratio = inRate / RATE.toDouble()
                    }
                    out >= 0 -> {
                        if (info.size > 0) {
                            if (firstSample < 0) firstSample = info.presentationTimeUs * RATE / 1_000_000L
                            val sb = codec.getOutputBuffer(out)!!.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
                            val frames = info.size / 2 / channels
                            for (f in 0 until frames) {
                                var m = 0
                                for (c in 0 until channels) m += sb.get()
                                sum += m / channels.toDouble(); cnt++; pos += 1.0
                                if (pos >= ratio) {
                                    emit((sum / cnt).toInt().coerceIn(-32768, 32767).toShort())
                                    sum = 0.0; cnt = 0; pos -= ratio
                                }
                            }
                        }
                        codec.releaseOutputBuffer(out, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outputDone = true
                    }
                }
            }
            if (bufLen > 0 && !isCancelled()) onChunk(buf.copyOf(bufLen), firstSample + emitted)
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            extractor.release()
        }
    }
}
