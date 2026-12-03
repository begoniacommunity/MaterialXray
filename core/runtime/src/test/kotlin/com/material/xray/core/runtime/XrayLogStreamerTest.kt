package com.material.xray.core.runtime

import com.material.xray.core.common.log.LogBuffer
import com.material.xray.core.common.log.LogSource
import java.io.File
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class XrayLogStreamerTest {
    @Test
    fun `tail offset retains requested complete lines`() {
        withLogFile("one\ntwo\nthree\nfour\n") { file ->
            val offset = findLogTailOffset(file, maxLines = 2)

            assertEquals("three\nfour\n", file.readText().substring(offset.toInt()))
        }
    }

    @Test
    fun `tail offset counts an unterminated final line`() {
        withLogFile("one\ntwo\nthree") { file ->
            val offset = findLogTailOffset(file, maxLines = 2)

            assertEquals("two\nthree", file.readText().substring(offset.toInt()))
        }
    }

    @Test
    fun `tail offset scans across multiple blocks`() {
        val lines = (0 until 3_000).map { index -> "$index-${"x".repeat(16)}" }
        withLogFile(lines.joinToString(separator = "\n", postfix = "\n")) { file ->
            val offset = findLogTailOffset(file, maxLines = 100)
            val tail = file.readText().substring(offset.toInt()).lineSequence().filter(String::isNotEmpty).toList()

            assertEquals(lines.takeLast(100), tail)
        }
    }

    @Test
    fun `complete line reader retries an unfinished trailing line`() {
        withLogFile("one\npartial") { file ->
            val first = readCompleteLogLines(file, startOffset = 0L)
            assertEquals(listOf("one"), first.lines)
            assertEquals(4L, first.nextOffset)

            file.appendText(" line\n")
            val second = readCompleteLogLines(file, startOffset = first.nextOffset)

            assertEquals(listOf("partial line"), second.lines)
            assertEquals(file.length(), second.nextOffset)
        }
    }

    @Test
    fun `complete line reader decodes UTF-8 and strips carriage returns`() {
        withLogFile("привет\r\n") { file ->
            val result = readCompleteLogLines(file, startOffset = 0L)

            assertEquals(listOf("привет"), result.lines)
            assertEquals(file.length(), result.nextOffset)
        }
    }

    @Test
    fun `drainAndReset flushes final lines before truncation and reads the next run from the start`() = runTest {
        withLogFile("") { file ->
            val dispatcher = StandardTestDispatcher(testScheduler)
            val buffer = LogBuffer()
            var notifyFileChanged: ((Boolean) -> Unit)? = null
            val streamer = XrayLogStreamer(
                logFile = file,
                logBuffer = buffer,
                ioDispatcher = dispatcher,
                startFileWatcher = { _, onEvent ->
                    notifyFileChanged = onEvent
                    AutoCloseable { notifyFileChanged = null }
                },
            )
            streamer.start(backgroundScope)
            runCurrent()

            // Final lines written just before a crash/restart without a watcher callback firing yet,
            // including an unterminated trailing crash line.
            file.appendText("panic: old core died\nfinal partial stderr")

            streamer.drainAndReset {
                file.writeText("")
            }

            // Next run writes more bytes than the previous run before the watcher wakes up.
            file.writeText("new run line 1 (longer than old run)\nnew run line 2\n")
            notifyFileChanged?.invoke(false)
            runCurrent()

            assertEquals(
                listOf(
                    "panic: old core died",
                    "final partial stderr",
                    "new run line 1 (longer than old run)",
                    "new run line 2",
                ),
                buffer.entries.value.filter { it.source == LogSource.XRAY }.map { it.message },
            )
            streamer.close()
        }
    }

    @Test
    fun `failed truncation in drainAndReset does not duplicate already drained lines`() = runTest {
        withLogFile("") { file ->
            val dispatcher = StandardTestDispatcher(testScheduler)
            val buffer = LogBuffer()
            var notifyFileChanged: ((Boolean) -> Unit)? = null
            val streamer = XrayLogStreamer(
                logFile = file,
                logBuffer = buffer,
                ioDispatcher = dispatcher,
                startFileWatcher = { _, onEvent ->
                    notifyFileChanged = onEvent
                    AutoCloseable { notifyFileChanged = null }
                },
            )
            streamer.start(backgroundScope)
            runCurrent()

            file.appendText("already drained line\n")
            runCatching {
                streamer.drainAndReset {
                    error("truncation failed")
                }
            }

            file.appendText("later line\n")
            notifyFileChanged?.invoke(false)
            runCurrent()

            assertEquals(
                listOf("already drained line", "later line"),
                buffer.entries.value.filter { it.source == LogSource.XRAY }.map { it.message },
            )
            streamer.close()
        }
    }

    @Test
    fun `drainAndReset after close still runs truncate`() = runTest {
        withLogFile("stale line\n") { file ->
            val dispatcher = StandardTestDispatcher(testScheduler)
            val buffer = LogBuffer()
            val streamer = XrayLogStreamer(
                logFile = file,
                logBuffer = buffer,
                ioDispatcher = dispatcher,
                startFileWatcher = { _, _ -> AutoCloseable { } },
            )
            streamer.close()

            streamer.drainAndReset {
                file.writeText("")
            }

            assertEquals("", file.readText())
            assertEquals(emptyList<String>(), buffer.entries.value.map { it.message })
        }
    }

    @Test
    fun `large unread burst clamps to the retained Xray tail instead of reading everything`() = runTest {
        withLogFile("") { file ->
            val dispatcher = StandardTestDispatcher(testScheduler)
            val buffer = LogBuffer()
            var notifyFileChanged: ((Boolean) -> Unit)? = null
            val streamer = XrayLogStreamer(
                logFile = file,
                logBuffer = buffer,
                ioDispatcher = dispatcher,
                startFileWatcher = { _, onEvent ->
                    notifyFileChanged = onEvent
                    AutoCloseable { notifyFileChanged = null }
                },
            )
            streamer.start(backgroundScope)
            runCurrent()

            // Exceed TAIL_SKIP_THRESHOLD_BYTES (256 KiB) with > XRAY_TAIL_SIZE lines in one burst.
            val lines = (0 until 5_000).map { index -> "burst-$index-${"x".repeat(64)}" }
            file.writeText(lines.joinToString(separator = "\n", postfix = "\n"))
            checkNotNull(notifyFileChanged) { "watcher callback was never registered" }.invoke(false)
            runCurrent()

            val streamed = buffer.entries.value.filter { it.source == LogSource.XRAY }.map { it.message }
            assertEquals(LogBuffer.XRAY_TAIL_SIZE, streamed.size)
            assertEquals(lines.takeLast(LogBuffer.XRAY_TAIL_SIZE), streamed)
            streamer.close()
        }
    }

    private inline fun withLogFile(content: String, block: (File) -> Unit) {
        val file = kotlin.io.path.createTempFile("xray-log", ".txt").toFile()
        try {
            file.writeText(content)
            block(file)
        } finally {
            file.delete()
        }
    }
}
