package dev.isachivka.agtermremote.agterm

import dev.isachivka.agtermremote.pairing.ConnectionProfile
import dev.isachivka.agtermremote.pairing.PairedLaptop
import dev.isachivka.agtermremote.pairing.StreamKind
import dev.isachivka.agtermremote.wire.WireException
import dev.isachivka.agtermremote.wire.WireFailure
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * A laptop unpaired, moved or disconnected while a connection to it is still being made. Whatever that
 * connection comes to, nothing of it may reach the screen or be used afterwards.
 */
class PairingChangedMidFlightTest {

    @get:Rule val folder = TemporaryFolder()

    private val started = CountDownLatch(1)
    private val finish = CountDownLatch(1)
    private val oldClosed = AtomicBoolean(false)

    /** What the store holds: the laptop to dial, or null when there is none. */
    @Volatile private var laptop: String? = "old"
    @Volatile private var oldFails = false

    private val sessions = AgtermSessions(
        connect = {
            when (val dialled = laptop) {
                null -> null
                "old" -> {
                    started.countDown()
                    finish.await(5, TimeUnit.SECONDS)
                    if (oldFails) throw IOException("the old laptop hung up")
                    bridge(dialled) { oldClosed.set(true) }
                }
                else -> bridge(dialled) {}
            }
        },
        scope = CoroutineScope(Dispatchers.Unconfined),
        io = Dispatchers.IO,
    )

    /** Answers every listing with one session named after the laptop. */
    private fun bridge(name: String, onClose: () -> Unit): BridgeConnection {
        val reply = """{"ok":true,"sessions":[{"id":"$name","name":"$name","title":"","workspace":"w","workspace_id":"w"}]}"""
        val input = ByteArrayInputStream("$reply\n$reply\n$reply\n".toByteArray())
        return BridgeConnection.ofStreams(input, ByteArrayOutputStream(), onClose)
    }

    /** The other way of dialling the same address answers late, and what it answered is remembered on disk. */
    private fun lateFallback(change: (PairedLaptop) -> Unit): ConnectionProfile? {
        val store = PairedLaptop(folder.root)
        store.write(ConnectionProfile(StreamKind.DirectTls, "old.example", 8443, ByteArray(385)))
        val opened = CoroutineScope(Dispatchers.IO).async {
            connectToPaired(store) {
                if (it.kind == StreamKind.DirectTls) throw WireException(WireFailure.NotTls)
                started.countDown()
                finish.await(5, TimeUnit.SECONDS)
                bridge(it.host) {}
            }
        }
        assertTrue("the fallback never started", started.await(5, TimeUnit.SECONDS))
        // Another instance, as in the app.
        change(PairedLaptop(folder.root))
        finish.countDown()
        runBlocking { opened.await() }
        return store.read()
    }

    @Test
    fun `a late fallback is remembered while the laptop is the same`() {
        assertEquals(StreamKind.DirectTcp, lateFallback {}?.kind)
    }

    @Test
    fun `a late fallback does not bring back the old address`() {
        val stored = lateFallback { it.setAddress("new.example", 9443) }
        assertEquals("new.example", stored?.host)
        assertEquals(9443, stored?.port)
    }

    @Test
    fun `a late fallback does not bring back a forgotten laptop`() {
        assertNull(lateFallback { it.clear() })
    }

    private fun connecting(): Job = sessions.refresh().also {
        assertTrue("the first connection never started", started.await(5, TimeUnit.SECONDS))
    }

    private fun shown() = (sessions.state.value as? AgtermUiState.Sessions)?.sessions?.map { it.id }

    @Test
    fun `a laptop forgotten while connecting is not connected to`() = runBlocking {
        val first = connecting()
        laptop = null
        sessions.disconnect()
        sessions.refresh().join()
        assertEquals(AgtermUiState.NotPaired, sessions.state.value)

        finish.countDown()
        first.join()
        assertEquals(AgtermUiState.NotPaired, sessions.state.value)
        assertTrue("the late connection was left open", oldClosed.get())
        sessions.refresh().join()
        assertEquals(AgtermUiState.NotPaired, sessions.state.value)
    }

    @Test
    fun `the new laptop is asked at once and its answer stays`() = runBlocking {
        val first = connecting()
        laptop = "new"
        sessions.disconnect()
        sessions.refresh().join()
        assertEquals(listOf("new"), shown())

        finish.countDown()
        first.join()
        assertEquals(listOf("new"), shown())
        sessions.refresh().join()
        assertEquals(listOf("new"), shown())
    }

    @Test
    fun `a disconnect while connecting holds`() = runBlocking {
        val first = connecting()
        sessions.disconnect()
        finish.countDown()
        first.join()
        assertEquals(AgtermUiState.Disconnected, sessions.state.value)
    }

    @Test
    fun `a late failure does not replace a disconnect`() = runBlocking {
        oldFails = true
        val first = connecting()
        sessions.disconnect()
        finish.countDown()
        first.join()
        assertEquals(AgtermUiState.Disconnected, sessions.state.value)
    }
}
