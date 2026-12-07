/*
 * Copyright (c) 2021 Hai Zhang <dreaming.in.code.zh@gmail.com>
 * All Rights Reserved.
 */

package me.zhanghai.android.files.provider.sftp.client

import java8.nio.channels.SeekableByteChannel
import me.zhanghai.android.files.provider.common.ForceableChannel
import me.zhanghai.android.files.util.closeSafe
import me.zhanghai.android.files.util.findCauseByClass
import net.schmizz.concurrent.Promise
import net.schmizz.sshj.sftp.FileAttributes
import net.schmizz.sshj.sftp.PacketType
import net.schmizz.sshj.sftp.RemoteFile
import net.schmizz.sshj.sftp.RemoteFileAccessor
import net.schmizz.sshj.sftp.Response
import net.schmizz.sshj.sftp.SFTPException
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.AsynchronousCloseException
import java.nio.channels.ClosedByInterruptException
import java.nio.channels.ClosedChannelException
import java.nio.channels.NonReadableChannelException
import java.util.concurrent.TimeUnit

// Reads and writes are pipelined like in the OpenSSH client: several requests are kept in flight
// instead of waiting for each response before sending the next request.
class FileByteChannel(
    private val file: RemoteFile,
    private val isAppend: Boolean,
    // Whether a write waits for its acknowledgement, for when the caller can't be told about a
    // failed write later.
    private val isSync: Boolean,
    private val limits: Limits,
    private val sender: RequestSender
) : ForceableChannel, SeekableByteChannel {
    private val engine = RemoteFileAccessor.getRequester(file)

    private val lock = Any()

    @Volatile
    private var isOpen = true

    private var position = 0L

    // Contiguous and ordered by offset. The chunks before readIndex are behind the position, kept
    // so that a short backward seek doesn't need a round trip. The chunk at readIndex, if any,
    // contains the position.
    private val readChunks = ArrayDeque<ReadChunk>()
    private var readIndex = 0

    private var readLength = limits.readLength

    // Requests can't be cancelled, so a seek has to wait for everything in flight to arrive before
    // it gets the data it actually wants. Hence the bytes in flight are limited to what the
    // connection delivers in READ_IN_FLIGHT_MILLIS, or in two round trips if that's longer. With
    // less than a round trip in flight the connection would sit idle part of the time, and the
    // measured rate would only be that of our own requests.
    private var readRate = 0L
    private var readRateBytes = 0L
    private var readRateNanos = 0L
    private var lastObserveNanos = 0L
    private var readRoundTripNanos = 0L

    // Bytes read since the chunks were last cleared. No more than this is kept in flight, so that
    // reading a little after each seek doesn't transfer much more than that.
    private var readSequentialSize = 0L

    private val pendingWrites = ArrayDeque<Promise<Response, SFTPException>>()

    private var pendingWritesEnd = -1L

    private var appendPosition = -1L

    @Throws(IOException::class)
    override fun read(destination: ByteBuffer): Int {
        if (isAppend) {
            throw NonReadableChannelException()
        }
        return io {
            if (!destination.hasRemaining()) {
                return@io 0
            }
            // Not every server handles requests in order.
            awaitWrites(0)
            observeReads()
            val chunk = awaitFirstReadChunk()
            if (chunk == null) {
                // The file may still grow, so don't remember this.
                clearReads()
                return@io -1
            }
            val chunkPosition = (position - chunk.offset).toInt()
            val length = destination.remaining().coerceAtMost(chunk.length - chunkPosition)
            destination.put(chunk.data!!, chunk.dataOffset + chunkPosition, length)
            position += length
            readSequentialSize += length
            if (position == chunk.end) {
                ++readIndex
                trimReads()
            }
            try {
                sendReads()
            } catch (e: IOException) {
                // The bytes are already consumed, so leave this for the next read to run into.
                e.printStackTrace()
            }
            length
        }
    }

    @Throws(IOException::class)
    override fun write(source: ByteBuffer): Int =
        io {
            val remaining = source.remaining()
            if (remaining == 0) {
                return@io 0
            }
            clearReads()
            var offset = if (isAppend) {
                if (appendPosition == -1L) {
                    awaitWrites(0)
                    appendPosition = fetchSize()
                }
                appendPosition
            } else {
                position
            }
            val data: ByteArray
            var dataOffset: Int
            if (source.hasArray()) {
                data = source.array()
                dataOffset = source.arrayOffset() + source.position()
                source.position(source.limit())
            } else {
                data = ByteArray(remaining)
                dataOffset = 0
                source.get(data)
            }
            if (offset != pendingWritesEnd) {
                // Not every server handles requests in order, which matters once writes overlap.
                awaitWrites(0)
            }
            val dataEnd = dataOffset + remaining
            while (dataOffset < dataEnd) {
                awaitWrites(MAX_PENDING_WRITES - 1)
                val length = (dataEnd - dataOffset).coerceAtMost(limits.writeLength)
                pendingWrites += sender.request(
                    RemoteFileAccessor.newRequest(file, PacketType.WRITE)
                        .putUInt64(offset)
                        .putString(data, dataOffset, length)
                )
                dataOffset += length
                offset += length
            }
            pendingWritesEnd = offset
            if (isSync) {
                // The position must stay where it was if the write turns out to have failed.
                awaitWrites(0)
            }
            position = offset
            if (isAppend) {
                appendPosition = offset
            }
            remaining
        }

    @Throws(IOException::class)
    override fun position(): Long =
        io {
            if (isAppend) {
                awaitWrites(0)
                position = fetchSize()
            }
            position
        }

    @Throws(IOException::class)
    override fun position(newPosition: Long): SeekableByteChannel {
        require(newPosition >= 0)
        io {
            if (isAppend) {
                // Ignored.
                return@io
            }
            position = newPosition
            seekReads()
        }
        return this
    }

    @Throws(IOException::class)
    override fun size(): Long =
        io {
            awaitWrites(0)
            fetchSize()
        }

    @Throws(IOException::class)
    override fun truncate(size: Long): SeekableByteChannel {
        require(size >= 0)
        io {
            awaitWrites(0)
            if (size >= fetchSize()) {
                return@io
            }
            clearReads()
            val attributes = FileAttributes.Builder().withSize(size).build()
            val request = RemoteFileAccessor.newRequest(file, PacketType.FSETSTAT)
                .putFileAttributes(attributes)
            sender.request(request).retrieve(timeoutMillis, TimeUnit.MILLISECONDS)
                .ensureStatusPacketIsOK()
            position = position.coerceAtMost(size)
            appendPosition = -1
        }
        return this
    }

    @Throws(IOException::class)
    override fun force(metaData: Boolean) {
        io {
            awaitWrites(0)
            if (engine.supportsServerExtension("fsync", "openssh.com")) {
                val request = engine.newExtendedRequest("fsync@openssh.com")
                    .putString(RemoteFileAccessor.getHandle(file))
                sender.request(request).retrieve(timeoutMillis, TimeUnit.MILLISECONDS)
                    .ensureStatusPacketIsOK()
            }
        }
    }

    override fun isOpen(): Boolean = isOpen

    @Throws(IOException::class)
    override fun close() {
        synchronized(lock) {
            if (!isOpen) {
                return
            }
            isOpen = false
            clearReads()
            var exception: IOException? = null
            try {
                awaitWrites(0)
            } catch (e: IOException) {
                exception = e
            }
            try {
                // The handle has to be closed even if this thread is interrupted.
                sender.request(RemoteFileAccessor.newRequest(file, PacketType.CLOSE), false)
                    .retrieve(timeoutMillis, TimeUnit.MILLISECONDS)
                    .ensureStatusPacketIsOK()
            } catch (e: IOException) {
                // NO_SUCH_FILE is returned when canceling an in-progress copy to SFTP server.
                if (!(e is SFTPException && e.statusCode == Response.StatusCode.NO_SUCH_FILE)) {
                    exception?.let { e.addSuppressed(it) }
                    exception = e
                }
            }
            exception?.let { throw it }
        }
    }

    // Parses the responses that have arrived since the last call and updates the read rate.
    @Throws(IOException::class)
    private fun observeReads(wasAwaited: Boolean = false) {
        val nanos = System.nanoTime()
        var arrivedBytes = 0L
        var isInFlight = false
        var index = 0
        while (index < readChunks.size) {
            val chunk = readChunks[index]
            ++index
            if (chunk.isResolved) {
                continue
            }
            if (!chunk.promise.isFulfilled) {
                isInFlight = true
                continue
            }
            val requestedLength = chunk.length
            chunk.resolve()
            arrivedBytes += chunk.length
            if (chunk.shortLength != 0 && chunk.length > 0) {
                // The read before this one was short even though it wasn't at the end of file, so
                // the server doesn't return as much as we ask for.
                readLength = readLength.coerceAtMost(chunk.shortLength)
                    .coerceAtLeast(MIN_READ_LENGTH)
            }
            if (index <= readIndex) {
                if (chunk.length != requestedLength || chunk.exception != null) {
                    // Nothing before the position is worth another request, so drop what is no
                    // longer contiguous with the rest.
                    repeat(index) { readChunks.removeFirst() }
                    readIndex -= index
                    index = 0
                }
            } else if (chunk.length in 1 until requestedLength) {
                // Read the rest so that the chunks stay contiguous.
                val restChunk = try {
                    sendRead(chunk.end, requestedLength - chunk.length, chunk.length, false)
                } catch (e: IOException) {
                    clearReads()
                    throw e
                }
                readChunks.add(index, restChunk)
            }
        }
        // A rate can only be measured while the connection is kept busy the entire time, which is
        // known to be the case if a response had to be waited for, or if something that was
        // requested earlier is still in flight.
        if ((wasAwaited || isInFlight) && lastObserveNanos != 0L) {
            readRateBytes += arrivedBytes
            readRateNanos += nanos - lastObserveNanos
            if (readRateNanos >= READ_RATE_INTERVAL_NANOS && readRateBytes > 0) {
                val rate = readRateBytes * 1_000_000_000 / readRateNanos
                readRate = if (rate > readRate) rate else (3 * readRate + rate) / 4
                readRateBytes = 0
                readRateNanos = 0
            }
        } else {
            readRateBytes = 0
            readRateNanos = 0
        }
        lastObserveNanos = nanos
    }

    // Returns the chunk with the data at the position, or null on end of file.
    @Throws(IOException::class)
    private fun awaitFirstReadChunk(): ReadChunk? {
        while (true) {
            sendReads()
            val chunk = readChunks[readIndex]
            if (!chunk.isResolved) {
                val isAwaited = !chunk.promise.isFulfilled
                try {
                    chunk.promise.retrieve(timeoutMillis, TimeUnit.MILLISECONDS)
                } catch (e: SFTPException) {
                    if (!chunk.promise.inError()) {
                        // Timed out or interrupted.
                        clearReads()
                        throw e
                    }
                }
                if (isAwaited && chunk.roundTripStartNanos != 0L) {
                    // Anything else on the connection only makes this longer, so the shortest one
                    // is the closest.
                    val roundTripNanos = System.nanoTime() - chunk.roundTripStartNanos
                    if (readRoundTripNanos == 0L || roundTripNanos < readRoundTripNanos) {
                        readRoundTripNanos = roundTripNanos
                    }
                }
                observeReads(isAwaited)
            }
            chunk.exception?.let {
                clearReads()
                throw it
            }
            when {
                // Only possible if the file was truncated by someone else while being read.
                position < chunk.offset -> clearReads()
                chunk.length == 0 -> return null
                // Skipped by a seek before the response arrived, and then it turned out to be
                // short.
                position >= chunk.end -> {
                    ++readIndex
                    trimReads()
                }
                else -> return chunk
            }
        }
    }

    @Throws(IOException::class)
    private fun sendReads() {
        val inFlightMillis = (2 * readRoundTripNanos / 1_000_000)
            .coerceAtLeast(READ_IN_FLIGHT_MILLIS.toLong())
        val rateInFlightSize = readRate * inFlightMillis / 1000
        val length = if (readRate > 0) {
            readLength.toLong().coerceAtMost(rateInFlightSize / 2)
                .coerceAtLeast(MIN_READ_LENGTH.toLong()).toInt()
        } else {
            readLength
        }
        val maxInFlightSize = rateInFlightSize.coerceAtMost(readSequentialSize)
            .coerceIn(2L * length, MAX_READ_AHEAD_SIZE)
        var inFlightSize = 0L
        for (chunk in readChunks) {
            if (!chunk.isResolved) {
                inFlightSize += chunk.length
            }
        }
        var end = if (readIndex == readChunks.size) position else readChunks.last().end
        while (readIndex == readChunks.size
            || (end - position < MAX_READ_AHEAD_SIZE && inFlightSize < maxInFlightSize)) {
            // A small request that is waited for with nothing else in flight takes about a round
            // trip.
            val isRoundTrip = readIndex == readChunks.size && inFlightSize == 0L
            val chunk = sendRead(end, if (isRoundTrip) MIN_READ_LENGTH else length, 0, isRoundTrip)
            readChunks.addLast(chunk)
            inFlightSize += chunk.length
            end = chunk.end
        }
    }

    @Throws(IOException::class)
    private fun sendRead(
        offset: Long,
        length: Int,
        shortLength: Int,
        isRoundTrip: Boolean
    ): ReadChunk {
        val request = RemoteFileAccessor.newRequest(file, PacketType.READ)
            .putUInt64(offset)
            .putUInt32FromInt(length)
        val roundTripStartNanos = if (isRoundTrip) System.nanoTime() else 0
        return ReadChunk(
            offset, length, shortLength, roundTripStartNanos, sender.request(request)
        )
    }

    @Throws(IOException::class)
    private fun fetchSize(): Long =
        sender.request(RemoteFileAccessor.newRequest(file, PacketType.FSTAT))
            .retrieve(timeoutMillis, TimeUnit.MILLISECONDS)
            .ensurePacketTypeIs(PacketType.ATTRS)
            .readFileAttributes()
            .size

    private fun seekReads() {
        if (readChunks.isEmpty() || position < readChunks.first().offset
            || position >= readChunks.last().end) {
            clearReads()
            return
        }
        while (readIndex < readChunks.size && readChunks[readIndex].end <= position) {
            ++readIndex
        }
        while (readIndex > 0 && readChunks[readIndex - 1].end > position) {
            --readIndex
        }
        trimReads()
    }

    private fun trimReads() {
        while (readIndex > 0 && readChunks.first().end <= position - READ_BACK_SIZE) {
            readChunks.removeFirst()
            --readIndex
        }
    }

    private fun clearReads() {
        readChunks.clear()
        readIndex = 0
        readSequentialSize = 0
    }

    // Waits until at most maxPendingWrites writes are unacknowledged. An error from a write is
    // only reported here, which may be during a later operation.
    @Throws(IOException::class)
    private fun awaitWrites(maxPendingWrites: Int) {
        while (pendingWrites.isNotEmpty()
            && (pendingWrites.size > maxPendingWrites || pendingWrites.first().isFulfilled)) {
            val promise = pendingWrites.removeFirst()
            try {
                promise.retrieve(timeoutMillis, TimeUnit.MILLISECONDS).ensureStatusPacketIsOK()
            } catch (e: IOException) {
                pendingWrites.clear()
                appendPosition = -1
                throw e
            }
        }
    }

    private val timeoutMillis: Long
        get() = engine.timeoutMs.toLong()

    @Throws(IOException::class)
    private inline fun <R> io(block: () -> R): R =
        synchronized(lock) {
            if (!isOpen) {
                throw ClosedChannelException()
            }
            try {
                block()
            } catch (e: IOException) {
                throw e.maybeToSpecificException()
            }
        }

    private fun IOException.maybeToSpecificException(): IOException =
        when {
            this is SFTPException && statusCode == Response.StatusCode.INVALID_HANDLE -> {
                isOpen = false
                AsynchronousCloseException().apply { initCause(this@maybeToSpecificException) }
            }
            findCauseByClass<InterruptedException>() != null -> {
                closeSafe()
                ClosedByInterruptException().apply { initCause(this@maybeToSpecificException) }
            }
            else -> this
        }

    private class ReadChunk(
        val offset: Long,
        // The requested length until resolved, and the length of the data afterwards.
        var length: Int,
        // If this reads the rest of a short read, the length of that read.
        val shortLength: Int,
        // When this was sent if it measures the round trip time, or 0.
        val roundTripStartNanos: Long,
        val promise: Promise<Response, SFTPException>
    ) {
        var isResolved = false
            private set
        var data: ByteArray? = null
            private set
        var dataOffset = 0
            private set
        var exception: IOException? = null
            private set

        val end: Long
            get() = offset + length

        // Must only be called once the promise is fulfilled.
        fun resolve() {
            isResolved = true
            try {
                val response = promise.retrieve()
                when (response.type) {
                    PacketType.STATUS -> {
                        response.ensureStatusIs(Response.StatusCode.EOF)
                        length = 0
                    }
                    PacketType.DATA -> {
                        val dataLength = response.readUInt32AsInt()
                        if (dataLength !in 0..response.available()) {
                            throw SFTPException("Invalid data length $dataLength")
                        }
                        length = dataLength.coerceAtMost(length)
                        data = response.array()
                        dataOffset = response.rpos()
                    }
                    else -> throw SFTPException("Unexpected packet type ${response.type}")
                }
            } catch (e: IOException) {
                exception = e
            }
        }
    }

    companion object {
        private const val MIN_READ_LENGTH = 32 * 1024
        private const val MAX_READ_AHEAD_SIZE = 4L * 1024 * 1024
        private const val READ_BACK_SIZE = 512 * 1024
        private const val READ_IN_FLIGHT_MILLIS = 300
        private const val READ_RATE_INTERVAL_NANOS = 200_000_000L

        // Same as the OpenSSH client.
        private const val MAX_PENDING_WRITES = 64
    }
}
