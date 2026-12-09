package eu.kanade.tachiyomi.data.sync

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import logcat.LogPriority
import tachiyomi.core.common.util.system.logcat
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket

/**
 * Listens for the other device while the foreground service runs. One exchange per connection, then both sides have
 * each other's changes.
 */
internal class SyncServer(
    private val syncManager: SyncManager,
    private val scope: CoroutineScope,
    private val port: Int = SyncWire.DEFAULT_PORT,
) {

    private var serverSocket: ServerSocket? = null
    private var acceptJob: Job? = null
    private var currentSocket: Socket? = null

    fun start(): Boolean {
        if (serverSocket != null) return true
        return try {
            val socket = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress(port))
            }
            serverSocket = socket
            acceptJob = scope.launch(Dispatchers.IO) {
                while (isActive) {
                    val client = try {
                        socket.accept()
                    } catch (e: Exception) {
                        if (!isActive || socket.isClosed) break
                        logcat(LogPriority.ERROR, e) { "Sync listener stopped" }
                        break
                    }
                    currentSocket = client
                    try {
                        handle(client)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        logcat(LogPriority.WARN, e) { "Sync connection failed" }
                    } finally {
                        currentSocket = null
                        client.closeQuietly()
                    }
                }
            }
            true
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) { "Could not listen for sync" }
            false
        }
    }

    fun stop() {
        currentSocket?.closeQuietly()
        currentSocket = null
        serverSocket?.closeQuietly()
        serverSocket = null
        acceptJob?.cancel()
        acceptJob = null
    }

    private suspend fun handle(socket: Socket) {
        socket.soTimeout = SOCKET_TIMEOUT_MILLIS
        val request = SyncWire.read(socket)
        val response = syncManager.respondToPeer(request)
        SyncWire.write(socket, response)
    }

    private fun Socket.closeQuietly() {
        try {
            close()
        } catch (_: Exception) {
        }
    }

    private fun ServerSocket.closeQuietly() {
        try {
            close()
        } catch (_: Exception) {
        }
    }

    private companion object {
        const val SOCKET_TIMEOUT_MILLIS = 30_000
    }
}
