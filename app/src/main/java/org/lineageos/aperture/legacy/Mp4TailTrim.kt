package org.lineageos.aperture.legacy

import android.util.Log
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel

object Mp4TailTrim {
    private const val TAG = "Mp4TailTrim"

    private const val EDTS_SIZE = 36

    private class Track {
        var handler = ""
        var mdhdTimescale = 0L
        var mdhdDuration = 0L
        var tkhdPos = -1L
        var tkhdVersion = 0
        var tkhdEnd = -1L
        var elstPos = -1L
        var elstVersion = 0
        var elstCount = 0
        var trakPos = -1L
        var trakSize = 0L
    }

    private class Layout {
        var mvhdPos = -1L
        var mvhdVersion = 0
        var movieTimescale = 0L
        var moovPos = -1L
        var moovSize = 0L
        var moovHeader = 8L
        val tracks = mutableListOf<Track>()
    }

    fun trimAudioToVideo(channel: FileChannel) = try {
        trim(channel)
    } catch (e: Exception) {
        Log.e(TAG, "Failed to trim", e)
        false
    }

    private fun trim(channel: FileChannel): Boolean {
        val fileSize = channel.size()
        val layout = Layout()
        walk(channel, layout, 0, fileSize, null)

        val video = layout.tracks.firstOrNull { it.handler == "vide" }
        val audio = layout.tracks.firstOrNull { it.handler == "soun" }
        if (video == null || audio == null || layout.mvhdPos < 0 || layout.movieTimescale == 0L
            || video.mdhdTimescale == 0L || audio.mdhdTimescale == 0L
        ) {
            return false
        }

        val movieTimescale = layout.movieTimescale
        val videoDuration = video.mdhdDuration * movieTimescale / video.mdhdTimescale
        val audioDuration = audio.mdhdDuration * movieTimescale / audio.mdhdTimescale
        if (audioDuration <= videoDuration) {
            return true
        }

        if (audio.elstPos >= 0) {
            val is64 = audio.elstVersion == 1
            val entrySize = if (is64) 20L else 12L
            var pos = audio.elstPos + 8
            var emptyDuration = 0L
            repeat(audio.elstCount) {
                val segmentDuration = if (is64) u64(channel, pos) else u32(channel, pos)
                val mediaTime = if (is64) {
                    read(channel, pos + 8, 8).long
                } else {
                    read(channel, pos + 4, 4).int.toLong()
                }
                if (mediaTime == -1L) {
                    emptyDuration += segmentDuration
                } else {
                    val trimmed = (videoDuration - emptyDuration).coerceIn(0, segmentDuration)
                    write(channel, pos, trimmed, is64)
                }
                pos += entrySize
            }
        }

        if (audio.tkhdPos >= 0) {
            val is64 = audio.tkhdVersion == 1
            write(channel, audio.tkhdPos + if (is64) 28 else 20, videoDuration, is64)
        }

        val mvhdIs64 = layout.mvhdVersion == 1
        write(channel, layout.mvhdPos + if (mvhdIs64) 24 else 16, videoDuration, mvhdIs64)

        if (audio.elstPos < 0) {
            insertAudioEdit(channel, fileSize, layout, audio, videoDuration)
        }

        channel.force(false)
        return true
    }

    private fun walk(channel: FileChannel, layout: Layout, start: Long, end: Long, track: Track?) {
        var pos = start
        while (pos + 8 <= end) {
            var boxSize = u32(channel, pos)
            val type = String(read(channel, pos + 4, 4).array(), Charsets.ISO_8859_1)
            var header = 8L
            if (boxSize == 1L) {
                boxSize = u64(channel, pos + 8)
                header = 16
            }
            if (boxSize == 0L) {
                boxSize = end - pos
            }
            if (boxSize < header || pos + boxSize > end) {
                return
            }

            val contentStart = pos + header
            val boxEnd = pos + boxSize
            when (type) {
                "moov" -> {
                    layout.moovPos = pos
                    layout.moovSize = boxSize
                    layout.moovHeader = header
                    walk(channel, layout, contentStart, boxEnd, track)
                }

                "mdia", "minf", "stbl", "edts" -> walk(
                    channel, layout, contentStart, boxEnd, track
                )

                "trak" -> {
                    val newTrack = Track().apply {
                        trakPos = pos
                        trakSize = if (header == 8L) boxSize else -1
                    }
                    walk(channel, layout, contentStart, boxEnd, newTrack)
                    layout.tracks += newTrack
                }

                "mvhd" -> {
                    layout.mvhdPos = contentStart
                    layout.mvhdVersion = read(channel, contentStart, 1).get().toInt()
                    layout.movieTimescale = u32(
                        channel, contentStart + if (layout.mvhdVersion == 1) 20 else 12
                    )
                }

                "tkhd" -> track?.apply {
                    tkhdPos = contentStart
                    tkhdEnd = boxEnd
                    tkhdVersion = read(channel, contentStart, 1).get().toInt()
                }

                "hdlr" -> track?.handler = String(
                    read(channel, contentStart + 8, 4).array(), Charsets.ISO_8859_1
                )

                "mdhd" -> track?.apply {
                    val version = read(channel, contentStart, 1).get().toInt()
                    mdhdTimescale = u32(channel, contentStart + if (version == 1) 20 else 12)
                    mdhdDuration = if (version == 1) {
                        u64(channel, contentStart + 24)
                    } else {
                        u32(channel, contentStart + 16)
                    }
                }

                "elst" -> track?.apply {
                    elstPos = contentStart
                    elstVersion = read(channel, contentStart, 1).get().toInt()
                    elstCount = u32(channel, contentStart + 4).toInt()
                }
            }
            pos = boxEnd
        }
    }

    private fun insertAudioEdit(
        channel: FileChannel, fileSize: Long, layout: Layout, audio: Track, duration: Long,
    ): Boolean {
        if (layout.moovPos < 0 || layout.moovHeader != 8L) {
            return false
        }

        val moovEnd = layout.moovPos + layout.moovSize
        var freeSize = -1L
        if (moovEnd != fileSize) {
            if (moovEnd + 8 > fileSize) {
                return false
            }
            val nextSize = u32(channel, moovEnd)
            val nextType = String(read(channel, moovEnd + 4, 4).array(), Charsets.ISO_8859_1)
            if (nextType == "free" && nextSize >= EDTS_SIZE + 8) {
                freeSize = nextSize
            } else {
                return relocateMoovWithEdit(channel, fileSize, layout, audio, duration)
            }
        }

        if (audio.trakSize <= 0 || audio.tkhdEnd < 0 || duration > 0xffffffffL) {
            return false
        }

        val tail = read(channel, audio.tkhdEnd, (moovEnd - audio.tkhdEnd).toInt())
        channel.write(edtsBox(duration), audio.tkhdEnd)
        channel.write(tail, audio.tkhdEnd + EDTS_SIZE)
        write(channel, audio.trakPos, audio.trakSize + EDTS_SIZE, false)
        write(channel, layout.moovPos, layout.moovSize + EDTS_SIZE, false)

        if (freeSize > 0) {
            val freeHeader = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).apply {
                putInt((freeSize - EDTS_SIZE).toInt())
                put("free".toByteArray(Charsets.ISO_8859_1))
                flip()
            }
            channel.write(freeHeader, moovEnd + EDTS_SIZE)
        }

        return true
    }

    private fun relocateMoovWithEdit(
        channel: FileChannel, fileSize: Long, layout: Layout, audio: Track, duration: Long,
    ): Boolean {
        if (layout.moovSize > 16L * 1024 * 1024) {
            return false
        }

        val moov = read(channel, layout.moovPos, layout.moovSize.toInt()).array()
        val insertAt = (audio.tkhdEnd - layout.moovPos).toInt()
        val trakOffset = (audio.trakPos - layout.moovPos).toInt()

        val out = ByteBuffer.allocate(moov.size + EDTS_SIZE).order(ByteOrder.BIG_ENDIAN).apply {
            put(moov, 0, insertAt)
            put(edtsBox(duration))
            put(moov, insertAt, moov.size - insertAt)
            putInt(0, (layout.moovSize + EDTS_SIZE).toInt())
            putInt(trakOffset, (audio.trakSize + EDTS_SIZE).toInt())
            flip()
        }

        channel.write(out, fileSize)
        channel.write(ByteBuffer.wrap("free".toByteArray(Charsets.ISO_8859_1)), layout.moovPos + 4)

        return true
    }

    private fun edtsBox(duration: Long) =
        ByteBuffer.allocate(EDTS_SIZE).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(EDTS_SIZE)
            put("edts".toByteArray(Charsets.ISO_8859_1))
            putInt(EDTS_SIZE - 8)
            put("elst".toByteArray(Charsets.ISO_8859_1))
            putInt(0)
            putInt(1)
            putInt(duration.toInt())
            putInt(0)
            putInt(0x00010000)
            flip()
        }

    private fun u32(channel: FileChannel, pos: Long) =
        read(channel, pos, 4).int.toLong() and 0xffffffffL

    private fun u64(channel: FileChannel, pos: Long) = read(channel, pos, 8).long

    private fun read(channel: FileChannel, pos: Long, length: Int): ByteBuffer =
        ByteBuffer.allocate(length).order(ByteOrder.BIG_ENDIAN).also {
            channel.read(it, pos)
            it.flip()
        }

    private fun write(channel: FileChannel, pos: Long, value: Long, is64: Boolean) {
        val buffer = ByteBuffer.allocate(if (is64) 8 else 4).order(ByteOrder.BIG_ENDIAN)
        if (is64) {
            buffer.putLong(value)
        } else {
            buffer.putInt(value.toInt())
        }
        buffer.flip()
        channel.write(buffer, pos)
    }
}
