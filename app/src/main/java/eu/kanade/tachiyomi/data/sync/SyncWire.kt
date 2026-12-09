package eu.kanade.tachiyomi.data.sync

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.Socket

/**
 * One encrypted pack per connection, framed so the receiver knows when it ends. No plaintext beyond the frame header.
 */
internal object SyncWire {

    const val DEFAULT_PORT = 53317

    private const val MAGIC = 0x4D485359
    private const val MAX_FRAME_BYTES = 64 * 1024 * 1024

    fun write(socket: Socket, payload: ByteArray) {
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
        writeFrame(output, payload)
        output.flush()
    }

    fun read(socket: Socket): ByteArray {
        val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
        return readFrame(input)
    }

    internal fun writeFrame(output: OutputStream, payload: ByteArray) {
        val data = DataOutputStream(output)
        data.writeInt(MAGIC)
        data.writeInt(payload.size)
        data.write(payload)
        data.flush()
    }

    internal fun readFrame(input: InputStream): ByteArray {
        val data = DataInputStream(input)
        require(data.readInt() == MAGIC) { "Not a sync connection" }
        val length = data.readInt()
        require(length in 1..MAX_FRAME_BYTES) { "Invalid sync frame size" }
        return ByteArray(length).also(data::readFully)
    }
}
