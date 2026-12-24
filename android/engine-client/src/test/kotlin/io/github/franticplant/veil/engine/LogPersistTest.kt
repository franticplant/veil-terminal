package io.github.franticplant.veil.engine

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogPersistTest {
    private fun dir(): File = Files.createTempDirectory("veil-log").toFile()

    private fun sink(dir: File = dir(), maxBytes: Long = 1_000_000) =
        FileLogSink(File(dir, "app.log"), maxBytes)

    @Test
    fun appendsAndTailsInOrder() {
        val sink = sink()
        sink.append("""{"seq":1}""")
        sink.append("""{"seq":2}""")
        sink.append("""{"seq":3}""")
        assertEquals(listOf("""{"seq":2}""", """{"seq":3}"""), sink.tail(2))
        assertEquals(3, sink.tail(10).size)
        sink.clear()
        assertTrue(sink.tail(10).isEmpty())
    }

    @Test
    fun ringPersistsEveryEntry() {
        val sink = sink()
        val ring = LogRing(capacity = 10, logcat = false, persist = sink)
        ring.info("net", "hello", sessionId = 7)
        ring.warn("auth", "bad")
        val lines = sink.tail(10)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("\"level\":\"INFO\""))
        assertTrue(lines[1].contains("\"message\":\"bad\""))
    }

    @Test
    fun rotationKeepsOnePreviousFileBoundedByMaxBytes() {
        val log = File(dir(), "app.log")
        val maxBytes = 120L
        val sink = FileLogSink(log, maxBytes)
        repeat(20) { sink.append("""{"seq":$it,"message":"${"x".repeat(60)}"}""") }

        assertTrue(log.isFile)
        assertTrue(log.length() <= maxBytes)
        val previous = File(log.path + ".1")
        assertTrue(previous.isFile)
        assertTrue(previous.length() <= maxBytes)
        assertFalse(File(log.path + ".2").exists())
        assertEquals(listOf("18", "19"), sink.tail(2).map { seqOf(it) })
        assertEquals(listOf("19"), sink.tail(1).map { seqOf(it) })
    }

    private fun seqOf(line: String): String =
        line.substringAfter("\"seq\":").substringBefore(',').substringBefore('}')

    @Test
    fun exportTextIsOrderedAndFormatted() {
        val ring = LogRing(capacity = 10, logcat = false)
        ring.info("net", "hello", sessionId = 7)
        ring.warn("auth", "bad")

        val lines = ring.exportText().lines()
        assertEquals(2, lines.size)
        assertTrue(lines[0].matches(Regex("""\d{2}:\d{2}:\d{2}\.\d{3} INFO net \[7\] hello""")))
        assertTrue(lines[1].endsWith("WARN auth [0] bad"))
        assertEquals(listOf(lines[1]), ring.exportText(maxLines = 1).lines())

        val one = LogRing(capacity = 10, logcat = false)
        one.info("net", "only")
        assertEquals(1, one.exportText().lines().size)
        assertEquals("", LogRing(capacity = 10, logcat = false).exportText())
    }

    @Test
    fun restoreRepopulatesAndContinuesSeq() {
        val sink = sink()
        val first = LogRing(capacity = 10, logcat = false, persist = sink)
        first.info("net", "one")
        first.warn("net", "two")

        val second = LogRing(capacity = 10, logcat = false)
        second.restoreFrom(sink)
        val batch = second.read(0, 10)
        assertEquals(listOf("one", "two"), batch.entries.map { it.message })
        assertEquals(listOf(1L, 2L), batch.entries.map { it.seq })
        assertEquals(2L, second.lastSeq)

        second.info("net", "three")
        assertEquals(3L, second.lastSeq)
        assertEquals(listOf("three"), second.read(2, 10).entries.map { it.message })

        // One-shot: a second restore must not duplicate the history.
        second.restoreFrom(sink)
        assertEquals(3, second.read(0, 10).entries.size)

        val bounded = LogRing(capacity = 10, logcat = false)
        bounded.restoreFrom(sink, maxLines = 1)
        assertEquals(listOf("two"), bounded.read(0, 10).entries.map { it.message })

        // Restoring must not write the history back into the sink.
        val before = sink.tail(1000).size
        val reloaded = LogRing(capacity = 10, logcat = false, persist = sink)
        reloaded.restoreFrom(sink)
        assertEquals(before, sink.tail(1000).size)
        assertEquals(2L, reloaded.lastSeq)
    }

    @Test
    fun escapesSurviveTheRoundTrip() {
        val sink = sink()
        val first = LogRing(capacity = 10, logcat = false, persist = sink)
        val tricky = "tab\there, \"quoted\", back\\slash\u0001"
        first.info("net", tricky, sessionId = 42)

        val second = LogRing(capacity = 10, logcat = false)
        second.restoreFrom(sink)
        val entry = second.read(0, 10).entries.single()
        assertEquals(tricky, entry.message)
        assertEquals("net", entry.component)
        assertEquals(42L, entry.sessionId)
    }

    @Test
    fun malformedLinesAreSkipped() {
        val log = File(dir(), "app.log")
        val sink = FileLogSink(log)
        val first = LogRing(capacity = 10, logcat = false, persist = sink)
        first.info("net", "kept one")
        first.warn("auth", "kept two")

        log.appendText("not a record\n")
        log.appendText("{\"seq\":99}\n")
        log.appendText("{\"seq\":\"x\",\"unixMs\":0,\"level\":\"INFO\"}\n")
        log.appendText("\n")

        val second = LogRing(capacity = 10, logcat = false)
        second.restoreFrom(sink)
        assertEquals(listOf("kept one", "kept two"), second.read(0, 10).entries.map { it.message })
    }

    @Test
    fun concurrentAppendsStayWhole() {
        val sink = sink()
        val threads =
            (0 until 4).map { t ->
                Thread {
                    repeat(50) { i -> sink.append("""{"t":$t,"i":$i}""") }
                }
            }
        threads.forEach { it.start() }
        threads.forEach { it.join() }

        val lines = sink.tail(1000)
        assertEquals(200, lines.size)
        assertTrue(lines.all { it.startsWith("{") && it.endsWith("}") })
    }
}
