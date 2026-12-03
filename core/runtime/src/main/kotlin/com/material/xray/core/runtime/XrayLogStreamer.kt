package com.material.xray.core.runtime

import android.os.FileObserver
import android.system.Os
import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.common.log.LogSource
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.RandomAccessFile
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

class XrayLogStreamer internal constructor(
    private val logFile: File,
    private val logBuffer: LogBuffer,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val startFileWatcher: (File, (Boolean) -> Unit) -> AutoCloseable,
) {
    constructor(
        logFile: File,
        logBuffer: LogBuffer,
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    ) : this(
        logFile = logFile,
        logBuffer = logBuffer,
        ioDispatcher = ioDispatcher,
        startFileWatcher = ::startAndroidFileObserver,
    )

    private val signals = Channel<Unit>(Channel.CONFLATED)
    private val readMutex = Mutex()
    private val resetRequested = AtomicBoolean(false)
    private val historyRequested = AtomicBoolean(false)
    private val catchUpLimitRequested = AtomicBoolean(false)
    private var job: Job? = null
    private var watcher: AutoCloseable? = null
    private var offset = 0L
    private var fileInode: Long? = null

    @Volatile
    private var initialized = false

    @Volatile
    private var closed = false

    @Volatile
    private var active = false

    @Synchronized
    fun start(scope: CoroutineScope) {
        if (closed || active) return

        active = true
        catchUpLimitRequested.set(true)
        if (!initialized) {
            // Whatever the file already holds was written by a core that may be long gone, even
            // before the last reboot, so only lines written from now on are streamed unless
            // showRecentHistory() says that core is still running.
            offset = logFile.length().takeIf { logFile.isFile } ?: 0L
            fileInode = logFile.inodeOrNull()
            initialized = true
        }
        if (job?.isActive != true) {
            job = scope.launch(ioDispatcher) { processSignals() }
        }
        watcher?.close()
        watcher = startFileWatcher(logFile) { reset ->
            if (reset) resetRequested.set(true)
            signals.trySend(Unit)
        }
        signals.trySend(Unit)
    }

    /** Replaces the Xray entries with the recent tail of the file, for a core that outlived this service. */
    fun showRecentHistory() {
        historyRequested.set(true)
        resetRequested.set(true)
        signals.trySend(Unit)
    }

    /**
     * Drains any unread lines from [logFile], runs [truncate], and resets the reader offset under
     * the same lock so neither the dying core's final lines nor the next core's startup are skipped.
     */
    suspend fun drainAndReset(truncate: suspend () -> Unit) {
        if (closed) {
            truncate()
            return
        }
        withContext(ioDispatcher) {
            readMutex.withLock {
                if (active && !closed) {
                    readAvailableLinesSafely(includeTrailingPartial = true)
                }
                var truncated = false
                try {
                    truncate()
                    truncated = true
                } finally {
                    if (truncated) {
                        offset = 0L
                        fileInode = logFile.inodeOrNull()
                        initialized = true
                        resetRequested.set(false)
                        historyRequested.set(false)
                        catchUpLimitRequested.set(false)
                        signals.tryReceive()
                    }
                }
            }
        }
    }

    @Synchronized
    fun stop() {
        active = false
        watcher?.close()
        watcher = null
    }

    @Synchronized
    fun close() {
        stop()
        closed = true
        job?.cancel()
        job = null
    }

    private suspend fun processSignals() {
        while (currentCoroutineContext().isActive) {
            signals.receive()
            if (!active) continue
            readMutex.withLock {
                if (!active) return@withLock
                readAvailableLinesSafely()
            }
        }
    }

    private fun readAvailableLinesSafely(includeTrailingPartial: Boolean = false) {
        try {
            readAvailableLines(
                forceReset = resetRequested.getAndSet(false),
                limitCatchUp = catchUpLimitRequested.getAndSet(false),
                includeTrailingPartial = includeTrailingPartial,
            )
        } catch (_: IOException) {
            resetRequested.set(true)
        } catch (_: SecurityException) {
            resetRequested.set(true)
        }
    }

    private fun readAvailableLines(
        forceReset: Boolean,
        limitCatchUp: Boolean,
        includeTrailingPartial: Boolean = false,
    ) {
        val currentInode = logFile.inodeOrNull()
        val length = logFile.length().takeIf { logFile.isFile } ?: 0L
        val shouldReset = forceReset || currentInode != fileInode || length < offset
        if (shouldReset) {
            if (historyRequested.getAndSet(false)) logBuffer.clear(LogSource.XRAY)
            offset = if (length > 0L) findLogTailOffset(logFile, LogBuffer.XRAY_TAIL_SIZE) else 0L
            fileInode = currentInode
        } else if (length > offset && (limitCatchUp || length - offset > TAIL_SKIP_THRESHOLD_BYTES)) {
            offset = maxOf(offset, findLogTailOffset(logFile, LogBuffer.XRAY_TAIL_SIZE))
        }
        if (!active || length <= offset) return

        val result = readCompleteLogLines(logFile, offset, includeTrailingPartial = includeTrailingPartial)
        if (!active) return
        result.lines.chunked(LOG_BATCH_SIZE).forEach { messages ->
            logBuffer.appendAll(LogSource.XRAY, messages)
        }
        offset = result.nextOffset
    }

    internal companion object {
        const val WATCH_EVENTS = FileObserver.CREATE or FileObserver.MODIFY or FileObserver.CLOSE_WRITE or
            FileObserver.MOVED_TO or FileObserver.DELETE or FileObserver.MOVED_FROM
        const val RESET_EVENTS = FileObserver.MOVED_TO or FileObserver.DELETE or FileObserver.MOVED_FROM
        const val LOG_BATCH_SIZE = 256
        const val TAIL_SKIP_THRESHOLD_BYTES = 256 * 1024L
    }
}

@Suppress("DEPRECATION")
private fun startAndroidFileObserver(
    logFile: File,
    onEvent: (reset: Boolean) -> Unit,
): AutoCloseable {
    val parent = requireNotNull(logFile.parentFile) { "Xray log file must have a parent directory" }
    val observer = object : FileObserver(parent.absolutePath, XrayLogStreamer.WATCH_EVENTS) {
        override fun onEvent(event: Int, path: String?) {
            if (path != logFile.name) return
            onEvent(event and XrayLogStreamer.RESET_EVENTS != 0)
        }
    }
    observer.startWatching()
    return AutoCloseable { observer.stopWatching() }
}

internal data class LogReadResult(
    val lines: List<String>,
    val nextOffset: Long,
)

internal fun readCompleteLogLines(
    file: File,
    startOffset: Long,
    includeTrailingPartial: Boolean = false,
): LogReadResult {
    require(startOffset >= 0L) { "startOffset must not be negative" }
    FileInputStream(file).use { input ->
        val readableLength = input.channel.size()
        if (startOffset >= readableLength) return LogReadResult(emptyList(), 0L)
        input.channel.position(startOffset)

        val lines = mutableListOf<String>()
        val line = ByteArrayOutputStream()
        val block = ByteArray(LOG_READ_BLOCK_SIZE)
        var consumed = 0L
        var committedOffset = startOffset
        while (startOffset + consumed < readableLength) {
            val remaining = (readableLength - startOffset - consumed).coerceAtMost(block.size.toLong()).toInt()
            val read = input.read(block, 0, remaining)
            if (read <= 0) break
            for (index in 0 until read) {
                consumed++
                val byte = block[index]
                if (byte == '\n'.code.toByte()) {
                    lines += line.toUtf8String()
                    line.reset()
                    committedOffset = startOffset + consumed
                } else {
                    line.write(byte.toInt())
                }
            }
        }
        if (includeTrailingPartial && line.size() > 0) {
            lines += line.toUtf8String()
            committedOffset = startOffset + consumed
        }
        return LogReadResult(lines, committedOffset)
    }
}

internal fun findLogTailOffset(file: File, maxLines: Int): Long {
    require(maxLines > 0) { "maxLines must be positive" }
    RandomAccessFile(file, "r").use { input ->
        var position = input.length()
        var newlineCount = if (position > 0L) {
            input.seek(position - 1L)
            if (input.readByte() == '\n'.code.toByte()) 0 else 1
        } else {
            0
        }
        val block = ByteArray(TAIL_SCAN_BLOCK_SIZE)
        while (position > 0L) {
            val blockStart = (position - block.size).coerceAtLeast(0L)
            val blockSize = (position - blockStart).toInt()
            input.seek(blockStart)
            input.readFully(block, 0, blockSize)
            for (index in blockSize - 1 downTo 0) {
                if (block[index] == '\n'.code.toByte() && ++newlineCount > maxLines) {
                    return blockStart + index + 1L
                }
            }
            position = blockStart
        }
    }
    return 0L
}

private fun ByteArrayOutputStream.toUtf8String(): String {
    val bytes = toByteArray()
    val length = if (bytes.lastOrNull() == '\r'.code.toByte()) bytes.size - 1 else bytes.size
    return String(bytes, 0, length, Charsets.UTF_8)
}

private fun File.inodeOrNull(): Long? = runCatching { Os.stat(absolutePath).st_ino }.getOrNull()

private const val LOG_READ_BLOCK_SIZE = 8 * 1024
private const val TAIL_SCAN_BLOCK_SIZE = 8 * 1024
