package eu.kanade.tachiyomi.data.sync

import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.assertThrows
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

class SyncWireTest {

    @Test
    fun `exchanges a frame over a socket`() {
        val payload = ByteArray(4096) { (it % 251).toByte() }
        val serverSocket = ServerSocket(0)
        val server = thread {
            serverSocket.accept().use { socket ->
                val request = SyncWire.read(socket)
                SyncWire.write(socket, request.reversedArray())
            }
        }

        val response = Socket("127.0.0.1", serverSocket.localPort).use { socket ->
            SyncWire.write(socket, payload)
            SyncWire.read(socket)
        }

        server.join(5_000)
        serverSocket.close()
        response shouldBe payload.reversedArray()
    }

    @Test
    fun `rejects an unknown frame`() {
        assertThrows<IllegalArgumentException> {
            SyncWire.readFrame(ByteArrayInputStream(ByteArray(8)))
        }
    }

    @Test
    fun `round trips a frame in memory`() {
        val payload = "sync".toByteArray()
        val encoded = ByteArrayOutputStream().also { SyncWire.writeFrame(it, payload) }

        SyncWire.readFrame(ByteArrayInputStream(encoded.toByteArray())) shouldBe payload
    }
}
