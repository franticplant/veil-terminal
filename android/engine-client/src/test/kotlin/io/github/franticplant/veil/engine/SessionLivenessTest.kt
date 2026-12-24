package io.github.franticplant.veil.engine

import io.github.franticplant.veil.engine.proto.Ack
import io.github.franticplant.veil.engine.proto.ClientMsg
import io.github.franticplant.veil.engine.proto.Cursor
import io.github.franticplant.veil.engine.proto.EngineMsg
import io.github.franticplant.veil.engine.proto.Frame
import io.github.franticplant.veil.engine.proto.HelloAck
import io.github.franticplant.veil.engine.proto.SessionOpened
import io.github.franticplant.veil.engine.proto.SessionPhase
import io.github.franticplant.veil.engine.proto.TermSize
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** An engine that gives each opened session a fresh id and acknowledges everything else. */
private class FakeEngine : MessagePipe {
    private val out = LinkedBlockingQueue<ByteArray>()
    private val nextId = AtomicLong(0)

    override fun send(msg: ByteArray) {
        val m = ClientMsg.parseFrom(msg)
        val reply = EngineMsg.newBuilder().setRequestId(m.requestId)
        when (m.bodyCase) {
            ClientMsg.BodyCase.HELLO ->
                reply.setHelloAck(HelloAck.newBuilder().setProtocolVersion(1))
            ClientMsg.BodyCase.OPEN_SESSION ->
                reply.setSessionOpened(
                    SessionOpened.newBuilder().setSessionId(nextId.incrementAndGet())
                )
            else -> reply.setAck(Ack.getDefaultInstance())
        }
        out.put(reply.build().toByteArray())
    }

    override fun recv(timeoutMs: Int): ByteArray? =
        out.poll(timeoutMs.toLong(), TimeUnit.MILLISECONDS)

    override fun close() {}
}

class SessionLivenessTest {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @After fun tearDown() = scope.cancel()

    private fun newRegistry(): SessionRegistry {
        val pipe = FakeEngine()
        val backend =
            object : EngineBackend {
                override val kind = "fake"

                override suspend fun connect(clientName: String, scope: CoroutineScope) =
                    EngineConnection.open(pipe, clientName, scope)
            }
        return SessionRegistry(backend, scope, LogRing(logcat = false))
    }

    private fun frame(sessionId: Long, seq: Long) =
        Frame.newBuilder()
            .setSessionId(sessionId)
            .setSeq(seq)
            .setFull(true)
            .setSize(TermSize.newBuilder().setCols(10).setRows(3))
            .setCursor(Cursor.newBuilder().setRow(0).setCol(0))
            .build()

    @Test
    fun unseenOutputCountsOnlyWhileNotForeground() = runBlocking {
        val registry = newRegistry()
        val a = registry.open(Target("a", 22, "u"), 80, 24)
        val b = registry.open(Target("b", 22, "u"), 80, 24)

        // No foreground session: every screen update is unseen.
        a.onFrame(frame(a.id, 1))
        b.onFrame(frame(b.id, 1))
        b.onFrame(frame(b.id, 2))
        assertEquals(1L, a.unseenOutput.value)
        assertEquals(2L, b.unseenOutput.value)

        // Bells, clipboard offers and phase changes are not content updates.
        a.onBell()
        a.onClipboard(ClipboardOffer("copied", false))
        a.onState(SessionPhase.SESSION_PHASE_OPEN, "")
        assertEquals(1L, a.unseenOutput.value)

        // The foreground session's counter is reset and stays 0.
        registry.setForeground(b.id)
        assertEquals(b.id, registry.foreground.value)
        assertEquals(0L, b.unseenOutput.value)
        b.onFrame(frame(b.id, 3))
        assertEquals(0L, b.unseenOutput.value)

        // Background sessions keep counting.
        a.onFrame(frame(a.id, 2))
        assertEquals(2L, a.unseenOutput.value)

        // Switching foreground clears the count it had while in the background.
        registry.setForeground(a.id)
        assertEquals(0L, a.unseenOutput.value)
        assertEquals(0L, b.unseenOutput.value)

        // Leaving the foreground makes a session accumulate again.
        registry.setForeground(null)
        b.onFrame(frame(b.id, 4))
        assertEquals(1L, b.unseenOutput.value)
    }

    @Test
    fun lastActivityMovesOnContentAndPhaseChanges() = runBlocking {
        val registry = newRegistry()
        val s = registry.open(Target("h", 22, "u"), 80, 24)
        val created = s.lastActivityMs.value
        assertTrue("a fresh session has an activity time", created > 0)

        s.onState(SessionPhase.SESSION_PHASE_OPEN, "")
        val afterPhase = s.lastActivityMs.value
        assertTrue(afterPhase >= created)

        delay(5)
        s.onFrame(frame(s.id, 1))
        assertTrue(s.lastActivityMs.value > afterPhase)
    }

    @Test
    fun orderedIsPinnedFirstThenActiveThenClosedLast() = runBlocking {
        val registry = newRegistry()
        val a = registry.open(Target("a", 22, "u"), 80, 24)
        delay(5)
        val b = registry.open(Target("b", 22, "u"), 80, 24)
        delay(5)
        val c = registry.open(Target("c", 22, "u"), 80, 24)
        registry.setForeground(c.id)

        // Most recent activity first.
        assertEquals(listOf(c, b, a), registry.ordered.value)
        // ordered is a view: the open order of sessions is unchanged.
        assertEquals(listOf(a, b, c), registry.sessions.value)

        // Content from a background session moves it up.
        delay(5)
        a.onFrame(frame(a.id, 1))
        assertEquals(listOf(a, c, b), registry.ordered.value)

        // Pinning moves a session to the front, ahead of fresher activity.
        b.pinned = true
        assertEquals(listOf(b, a, c), registry.ordered.value)
        b.pinned = false
        assertEquals(listOf(a, c, b), registry.ordered.value)

        // A closed session sorts last, pinned or not.
        a.onState(SessionPhase.SESSION_PHASE_CLOSED, "closed")
        assertEquals(listOf(c, b, a), registry.ordered.value)
        a.pinned = true
        assertEquals(listOf(c, b, a), registry.ordered.value)
    }

    @Test
    fun connectAndCloseTimestampsAreRecordedOnce() = runBlocking {
        val registry = newRegistry()
        val s = registry.open(Target("h", 22, "u"), 80, 24)
        assertEquals(0L, s.status.value.connectedAtMs)
        assertEquals(0L, s.status.value.closedAtMs)

        s.onState(SessionPhase.SESSION_PHASE_OPEN, "")
        val connected = s.status.value.connectedAtMs
        assertTrue("connect time was recorded", connected > 0)
        assertEquals(0L, s.status.value.closedAtMs)

        s.onState(SessionPhase.SESSION_PHASE_CLOSED, "closed")
        val closed = s.status.value.closedAtMs
        assertTrue("close time was recorded", closed >= connected)
        assertEquals("connect time is not rewritten", connected, s.status.value.connectedAtMs)
        assertEquals(closed, s.lastActivityMs.value)
        assertTrue(s.closed)
    }
}
