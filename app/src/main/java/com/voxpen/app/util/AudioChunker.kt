package com.voxpen.app.util

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

object AudioChunker {
    private const val WAV_HEADER_SIZE = 44
    private const val DEFAULT_MAX_CHUNK_BYTES = 25 * 1024 * 1024 // 25MB

    fun chunk(
        data: ByteArray,
        maxChunkBytes: Int = DEFAULT_MAX_CHUNK_BYTES,
    ): List<ByteArray> {
        if (data.size <= maxChunkBytes) return listOf(data)
        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < data.size) {
            val end = minOf(offset + maxChunkBytes, data.size)
            chunks.add(data.copyOfRange(offset, end))
            offset = end
        }
        return chunks
    }

    fun chunkWav(
        wavBytes: ByteArray,
        maxChunkBytes: Int = DEFAULT_MAX_CHUNK_BYTES,
    ): List<ByteArray> {
        require(maxChunkBytes > WAV_HEADER_SIZE) { "maxChunkBytes must be larger than the WAV header." }
        if (wavBytes.size <= maxChunkBytes) return listOf(wavBytes)
        require(isWav(wavBytes)) { "Only WAV audio can be split safely without decoding." }

        val format = parseWav(wavBytes)
        val channels = format.channels
        val sampleRate = format.sampleRate
        val bitsPerSample = format.bitsPerSample
        val bytesPerSample = channels * bitsPerSample / 8
        val pcmData = wavBytes.copyOfRange(format.dataOffset, format.dataOffset + format.dataSize)
        val maxPcmPerChunk = maxChunkBytes - WAV_HEADER_SIZE

        // Align to sample boundaries
        val alignedMaxPcm = (maxPcmPerChunk / bytesPerSample) * bytesPerSample
        require(alignedMaxPcm > 0) { "maxChunkBytes is too small for one WAV sample." }

        val chunks = mutableListOf<ByteArray>()
        var offset = 0
        while (offset < pcmData.size) {
            val end = minOf(offset + alignedMaxPcm, pcmData.size)
            val chunkPcm = pcmData.copyOfRange(offset, end)
            chunks.add(AudioEncoder.pcmToWav(chunkPcm, sampleRate, channels, bitsPerSample))
            offset = end
        }
        return chunks
    }

    /**
     * Streams one supported audio file through the chunker without loading the complete file into
     * memory. WAV files are split at sample boundaries and rebuilt with a valid header. Other
     * formats are kept as one opaque upload when they fit in the provider limit; they are rejected
     * when they are too large because arbitrary byte slicing would corrupt the codec stream.
     *
     * The input stream remains owned by the caller and is not closed here.
     */
    suspend fun streamChunks(
        input: InputStream,
        maxChunkBytes: Int = DEFAULT_MAX_CHUNK_BYTES,
        onChunk: suspend (ByteArray) -> Unit,
    ): Long {
        require(maxChunkBytes > WAV_HEADER_SIZE) { "maxChunkBytes must be larger than the WAV header." }

        val buffered = if (input is BufferedInputStream) input else BufferedInputStream(input)
        buffered.mark(WAV_HEADER_SIZE)
        val probe = ByteArray(WAV_HEADER_SIZE)
        val probeBytes = readAtMost(buffered, probe)
        buffered.reset()

        return if (probeBytes == WAV_HEADER_SIZE && isWav(probe)) {
            streamWav(buffered, maxChunkBytes, onChunk)
        } else {
            streamOpaque(buffered, maxChunkBytes, onChunk)
        }
    }

    fun isWav(data: ByteArray): Boolean {
        if (data.size < WAV_HEADER_SIZE) return false
        val riff = String(data, 0, 4, Charsets.US_ASCII)
        val wave = String(data, 8, 4, Charsets.US_ASCII)
        return riff == "RIFF" && wave == "WAVE"
    }

    private suspend fun streamWav(
        input: InputStream,
        maxChunkBytes: Int,
        onChunk: suspend (ByteArray) -> Unit,
    ): Long {
        // Parse RIFF chunks instead of assuming that 'data' starts at byte 44.
        val header = ByteArray(12)
        check(readAtMost(input, header) == 12 && String(header, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(header, 8, 4, Charsets.US_ASCII) == "WAVE") { "Invalid WAV header" }
        var consumed = 12L
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var foundFormat = false
        while (true) {
            val chunkHeader = ByteArray(8)
            check(readAtMost(input, chunkHeader) == 8) { "WAV data chunk missing" }
            consumed += 8
            val size = ByteBuffer.wrap(chunkHeader, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            require(size >= 0) { "Invalid WAV chunk size" }
            when (String(chunkHeader, 0, 4, Charsets.US_ASCII)) {
                "fmt " -> {
                    require(size >= 16 && size <= 65536) { "Unsupported WAV fmt chunk" }
                    val fmt = ByteArray(size)
                    check(readAtMost(input, fmt) == size) { "Truncated WAV fmt chunk" }
                    val b = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                    require(b.short.toInt() == 1) { "Only uncompressed PCM WAV is supported" }
                    channels = b.short.toInt()
                    sampleRate = b.int
                    b.int // byte rate
                    b.short // block alignment
                    bitsPerSample = b.short.toInt()
                    require(channels > 0 && sampleRate > 0 && bitsPerSample > 0 && bitsPerSample % 8 == 0)
                    foundFormat = true
                }
                "data" -> {
                    require(foundFormat) { "WAV fmt chunk missing before data" }
                    val frameBytes = channels * bitsPerSample / 8
                    val alignedMax = ((maxChunkBytes - WAV_HEADER_SIZE) / frameBytes) * frameBytes
                    require(alignedMax > 0)
                    var remaining = size.toLong()
                    while (remaining > 0) {
                        val data = ByteArray(minOf(remaining, alignedMax.toLong()).toInt())
                        val read = readAtMost(input, data)
                        check(read == data.size) { "Truncated WAV data" }
                        require(read % frameBytes == 0) { "Unaligned PCM data" }
                        onChunk(AudioEncoder.pcmToWav(data, sampleRate, channels, bitsPerSample))
                        remaining -= read
                    }
                    return consumed + size
                }
                else -> {
                    var remaining = size.toLong()
                    val skipBuffer = ByteArray(DEFAULT_BUFFER_SIZE)
                    while (remaining > 0) {
                        val n = input.read(skipBuffer, 0, minOf(remaining, skipBuffer.size.toLong()).toInt())
                        check(n > 0) { "Truncated WAV chunk" }
                        remaining -= n
                    }
                }
            }
            consumed += size
            if (size % 2 != 0) {
                check(input.read() != -1) { "Truncated WAV padding" }
                consumed++
            }
        }
    }

    private data class WavFormat(
        val channels: Int,
        val sampleRate: Int,
        val bitsPerSample: Int,
        val dataOffset: Int,
        val dataSize: Int,
    )

    private fun parseWav(wav: ByteArray): WavFormat {
        require(isWav(wav)) { "Invalid WAV file" }
        var offset = 12
        var channels = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var foundFormat = false
        while (offset + 8 <= wav.size) {
            val id = String(wav, offset, 4, Charsets.US_ASCII)
            val size = ByteBuffer.wrap(wav, offset + 4, 4).order(ByteOrder.LITTLE_ENDIAN).int
            require(size >= 0 && size.toLong() + offset + 8 <= wav.size.toLong()) { "Invalid WAV chunk" }
            val body = offset + 8
            if (id == "fmt ") {
                require(size >= 16) { "Invalid WAV fmt chunk" }
                val fmt = ByteBuffer.wrap(wav, body, size).order(ByteOrder.LITTLE_ENDIAN)
                require(fmt.short.toInt() == 1) { "Only uncompressed PCM WAV supported" }
                channels = fmt.short.toInt()
                sampleRate = fmt.int
                fmt.int
                fmt.short
                bitsPerSample = fmt.short.toInt()
                require(channels > 0 && sampleRate > 0 && bitsPerSample > 0 && bitsPerSample % 8 == 0)
                foundFormat = true
            } else if (id == "data") {
                require(foundFormat) { "WAV format missing" }
                return WavFormat(channels, sampleRate, bitsPerSample, body, size)
            }
            offset = (body.toLong() + size + (size % 2)).toInt()
        }
        throw IllegalArgumentException("WAV data chunk missing")
    }

    private suspend fun streamOpaque(
        input: InputStream,
        maxChunkBytes: Int,
        onChunk: suspend (ByteArray) -> Unit,
    ): Long {
        val output = ByteArrayOutputStream(minOf(maxChunkBytes, DEFAULT_BUFFER_SIZE))
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var totalBytes = 0L
        while (true) {
            val bytesRead = input.read(buffer)
            if (bytesRead < 0) break
            if (bytesRead == 0) continue
            totalBytes += bytesRead
            if (totalBytes > maxChunkBytes) {
                throw IllegalArgumentException(
                    "Non-WAV audio larger than ${maxChunkBytes / (1024 * 1024)} MB cannot be split safely.",
                )
            }
            output.write(buffer, 0, bytesRead)
        }
        onChunk(output.toByteArray())
        return totalBytes
    }

    private fun readAtMost(input: InputStream, target: ByteArray): Int {
        var totalBytes = 0
        while (totalBytes < target.size) {
            val bytesRead = input.read(target, totalBytes, target.size - totalBytes)
            if (bytesRead < 0) break
            if (bytesRead == 0) continue
            totalBytes += bytesRead
        }
        return totalBytes
    }
}
