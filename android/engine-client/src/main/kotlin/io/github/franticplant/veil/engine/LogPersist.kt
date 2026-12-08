package io.github.franticplant.veil.engine

import java.io.File
import java.io.FileOutputStream
import java.nio.charset.StandardCharsets

/**
 * A durable home for log lines, so diagnostics outlive the process that produced them.
 *
 * Implementations must degrade silently: a broken disk or a denied permission may cost a line but
 * must never throw into the code that logs.
 */
interface LogSink {
    /** Appends [line] as one record. */
    fun append(line: String)

    /** The newest [maxLines] records, oldest first. */
    fun tail(maxLines: Int): List<String>

    /** Drops everything this sink holds. */
    fun clear()
}

/**
 * A [LogSink] that keeps one JSON object per line in [file].
 *
 * When an append would push the file past [maxBytes] the file is rotated to `<file>.1` first, so
 * exactly one previous file is kept. Concurrent appends from several threads are serialized on the
 * sink itself.
 */
class FileLogSink(
    private val file: File,
    private val maxBytes: Long = 1_000_000,
) : LogSink {
    private val rotated = File(file.path + ".1")

    @Synchronized
    override fun append(line: String) {
        try {
            file.parentFile?.mkdirs()
            val bytes = (line + "\n").toByteArray(StandardCharsets.UTF_8)
            if (file.isFile && file.length() > 0 && file.length() + bytes.size > maxBytes) rotate()
            FileOutputStream(file, true).use { it.write(bytes) }
        } catch (_: Exception) {
            // Diagnostics are best effort; losing a line is better than failing the caller.
        }
    }

    @Synchronized
    override fun tail(maxLines: Int): List<String> {
        if (maxLines <= 0) return emptyList()
        val out = ArrayList<String>()
        try {
            // The rotated file holds the older half of the history.
            for (source in listOf(rotated, file)) {
                if (!source.isFile) continue
                for (line in source.readLines(StandardCharsets.UTF_8)) {
                    if (line.isNotBlank()) out.add(line)
                }
            }
        } catch (_: Exception) {
            // Keep whatever was read before the failure.
        }
        return if (out.size > maxLines) out.subList(out.size - maxLines, out.size).toList() else out
    }

    @Synchronized
    override fun clear() {
        try {
            file.delete()
            rotated.delete()
        } catch (_: Exception) {
            // Nothing to do: a leftover file is harmless.
        }
    }

    private fun rotate() {
        try {
            rotated.delete()
            file.renameTo(rotated)
        } catch (_: Exception) {
            // Fall through to appending to the current file.
        }
    }
}

/** The on-disk shape of a persisted [LogEntry]: one flat JSON object per line. */
internal object LogJson {
    fun encode(e: LogEntry): String =
        buildString(160) {
            append("{\"seq\":").append(e.seq)
            append(",\"unixMs\":").append(e.unixMs)
            append(",\"level\":\"").append(e.level.name).append('"')
            append(",\"component\":").append(quote(e.component))
            append(",\"sessionId\":").append(e.sessionId)
            append(",\"message\":").append(quote(e.message))
            append('}')
        }

    /** The entry [line] describes, or null when it is not one of our records. Never throws. */
    fun decode(line: String): LogEntry? {
        return try {
            val fields = parseObject(line) ?: return null
            val seq = fields["seq"]?.toLongOrNull() ?: return null
            val unixMs = fields["unixMs"]?.toLongOrNull() ?: return null
            val level =
                fields["level"]?.let { name ->
                    LogRing.Level.entries.firstOrNull { it.name == name }
                } ?: return null
            val component = fields["component"] ?: return null
            val sessionId = fields["sessionId"]?.toLongOrNull() ?: return null
            val message = fields["message"] ?: return null
            LogEntry(seq, unixMs, level, component, sessionId, message)
        } catch (_: Exception) {
            null
        }
    }

    /** A minimal reader for the flat object this file writes; anything else is rejected. */
    private fun parseObject(line: String): Map<String, String>? {
        val out = HashMap<String, String>(8)
        var i = line.indexOf('{')
        if (i < 0) return null
        i++
        while (true) {
            i = skipSpace(line, i)
            if (i >= line.length) return null
            if (line[i] == '}') return out
            if (line[i] != '"') return null
            val (key, afterKey) = readString(line, i + 1) ?: return null
            i = skipSpace(line, afterKey)
            if (i >= line.length || line[i] != ':') return null
            i = skipSpace(line, i + 1)
            if (i >= line.length) return null
            if (line[i] == '"') {
                val (value, afterValue) = readString(line, i + 1) ?: return null
                out[key] = value
                i = afterValue
            } else {
                val start = i
                while (i < line.length && line[i] != ',' && line[i] != '}') i++
                out[key] = line.substring(start, i).trim()
            }
            i = skipSpace(line, i)
            if (i >= line.length) return null
            when (line[i]) {
                ',' -> i++
                '}' -> return out
                else -> return null
            }
        }
    }

    private fun skipSpace(line: String, from: Int): Int {
        var i = from
        while (i < line.length && line[i] == ' ') i++
        return i
    }

    private fun readString(line: String, from: Int): Pair<String, Int>? {
        val sb = StringBuilder()
        var i = from
        while (i < line.length) {
            when (val c = line[i]) {
                '"' -> return sb.toString() to i + 1
                '\\' -> {
                    if (i + 1 >= line.length) return null
                    i++
                    when (val escape = line[i]) {
                        '"',
                        '\\',
                        '/' -> sb.append(escape)
                        'b' -> sb.append('\b')
                        'f' -> sb.append('\u000C')
                        'n' -> sb.append('\n')
                        'r' -> sb.append('\r')
                        't' -> sb.append('\t')
                        'u' -> {
                            if (i + 4 >= line.length) return null
                            val code = line.substring(i + 1, i + 5).toIntOrNull(16) ?: return null
                            sb.append(code.toChar())
                            i += 4
                        }
                        else -> return null
                    }
                }
                else -> sb.append(c)
            }
            i++
        }
        return null
    }

    private fun quote(s: String): String =
        buildString(s.length + 2) {
            append('"')
            for (c in s) {
                when {
                    c == '"' -> append("\\\"")
                    c == '\\' -> append("\\\\")
                    c == '\n' -> append("\\n")
                    c == '\r' -> append("\\r")
                    c == '\t' -> append("\\t")
                    c < ' ' -> append("\\u").append(c.code.toString(16).padStart(4, '0'))
                    else -> append(c)
                }
            }
            append('"')
        }
}
