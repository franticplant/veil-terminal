package io.github.franticplant.veil.devd

import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject

/** devd's persistent, append-only journal: its log lines and every API call (the access log). */

class Journal(
    private val dir: File,
    private val segmentBytes: Long = 2L * 1024 * 1024,
    private val keepSegments: Int = 16,
) {
    private var out: RandomAccessFile? = null
    private var outSize = 0L
    private var lastSeq = 0L
    private val _version = MutableStateFlow(0L)

    /** Changes on every append: observe it to refresh views. */
    val version: StateFlow<Long> = _version

    init {
        dir.mkdirs()
        recover()
    }

    /** Appends an entry with [fields] (kind, level, component, message, ...). Returns it. */
    @Synchronized
    fun append(fields: JSONObject): JSONObject {
        val e = JSONObject()
        e.put("seq", lastSeq + 1)
        e.put("unixMs", System.currentTimeMillis())
        for (k in fields.keys()) e.put(k, fields.get(k))
        val line = (e.toString() + "\n").toByteArray(Charsets.UTF_8)
        if (out == null || outSize + line.size > segmentBytes) rotate(e.getLong("seq"))
        out!!.write(line)
        outSize += line.size
        lastSeq = e.getLong("seq")
        _version.value = lastSeq
        return e
    }

    /**
     * Entries with seq > [after], oldest first, at most [max], that pass [filter]. Also returns the
     * seq to continue from (it advances past filtered-out entries).
     */
    fun read(after: Long, max: Int, filter: (JSONObject) -> Boolean = { true }): JSONObject {
        val files = segments()
        val out = JSONArray()
        var next = after
        // Start in the last segment whose first seq is <= after + 1.
        val start = files.indexOfLast { firstSeqOf(it) <= after + 1 }.coerceAtLeast(0)
        loop@ for (f in files.drop(start)) {
            f.bufferedReader().useLines { lines ->
                for (line in lines) {
                    val e = parse(line) ?: continue
                    val seq = e.getLong("seq")
                    if (seq <= after) continue
                    if (out.length() >= max) return@useLines
                    next = seq
                    if (filter(e)) out.put(e)
                }
            }
            if (out.length() >= max) break@loop
        }
        val oldest = files.firstOrNull()?.let { firstSeqOf(it) } ?: (lastSeq + 1)
        return JSONObject()
            .put("entries", out)
            .put("nextSeq", next)
            .put("dropped", (oldest - after - 1).coerceAtLeast(0))
    }

    /**
     * The newest [max] entries passing [filter], oldest first (for a viewer opening at the end).
     */
    fun tail(max: Int, filter: (JSONObject) -> Boolean = { true }): JSONArray {
        // Newest segment first, each read backwards, stopping once [max] entries passed the
        // filter: memory stays proportional to [max], not to the journal.
        val picked = ArrayList<JSONObject>(max)
        for (f in segments().asReversed()) {
            val lines = f.readLines()
            for (k in lines.indices.reversed()) {
                val e = parse(lines[k]) ?: continue
                if (!filter(e)) continue
                picked.add(e)
                if (picked.size == max) break
            }
            if (picked.size == max) break
        }
        picked.reverse()
        return JSONArray(picked)
    }

    private fun segments(): List<File> =
        dir.listFiles { f -> f.name.endsWith(".jsonl") }.orEmpty().sortedBy { firstSeqOf(it) }

    private fun firstSeqOf(f: File) = f.name.removeSuffix(".jsonl").toLongOrNull() ?: 0L

    private fun rotate(firstSeq: Long) {
        out?.close()
        val f = File(dir, "%016d.jsonl".format(firstSeq))
        out = RandomAccessFile(f, "rw").apply { seek(length()) }
        outSize = f.length()
        val all = segments()
        if (all.size > keepSegments) all.take(all.size - keepSegments).forEach { it.delete() }
    }

    /** Reads the newest segment's last complete entry; drops a torn final line from a crash. */
    private fun recover() {
        val last = segments().lastOrNull() ?: return
        val bytes = last.readBytes()
        var end = bytes.size
        if (end > 0 && bytes[end - 1] != '\n'.code.toByte()) {
            end = bytes.lastIndexOf('\n'.code.toByte()) + 1
            RandomAccessFile(last, "rw").use { it.setLength(end.toLong()) }
        }
        val text = String(bytes, 0, end, Charsets.UTF_8)
        text
            .lineSequence()
            .filter { it.isNotBlank() }
            .lastOrNull()
            ?.let { parse(it) }
            ?.let { lastSeq = it.getLong("seq") }
        out = RandomAccessFile(last, "rw").apply { seek(length()) }
        outSize = last.length()
    }

    private fun parse(line: String): JSONObject? =
        try {
            JSONObject(line)
        } catch (e: org.json.JSONException) {
            null
        }
}
