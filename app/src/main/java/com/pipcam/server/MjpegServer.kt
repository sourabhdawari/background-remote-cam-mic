package com.pipcam.server

import android.util.Log
import java.io.*
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class MjpegServer(private val port: Int) {

    companion object {
        private const val TAG = "MjpegServer"
        private const val BOUNDARY = "mjpegframe"
        private const val MAX_FRAME_QUEUE = 3
        private const val MAX_AUDIO_QUEUE = 10
    }

    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    private val videoClients = CopyOnWriteArrayList<VideoClient>()
    private val audioClients = CopyOnWriteArrayList<AudioClient>()

    @Volatile private var running = false
    @Volatile private var latestFrame: ByteArray? = null

    fun start() {
        running = true
        executor.submit { acceptLoop() }
        Log.i(TAG, "MJPEG server started on port $port")
    }

    fun stop() {
        running = false
        try { serverSocket?.close() } catch (e: Exception) { /* ignore */ }
        videoClients.forEach { it.close() }
        audioClients.forEach { it.close() }
        executor.shutdown()
    }

    fun pushFrame(jpegBytes: ByteArray) {
        latestFrame = jpegBytes
        val deadClients = mutableListOf<VideoClient>()
        videoClients.forEach { client ->
            if (!client.offer(jpegBytes)) {
                deadClients.add(client)
            }
        }
        deadClients.forEach { client ->
            videoClients.remove(client)
            client.close()
        }
    }

    fun pushAudio(pcmBytes: ByteArray, length: Int) {
        val data = pcmBytes.copyOf(length)
        val deadClients = mutableListOf<AudioClient>()
        audioClients.forEach { client ->
            if (!client.offer(data)) {
                deadClients.add(client)
            }
        }
        deadClients.forEach { client ->
            audioClients.remove(client)
            client.close()
        }
    }


    fun pushBlackFrame() {
        // Push a 1x1 black JPEG when camera is disabled
        val blackJpeg = byteArrayOf(
            0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte(), 0xE0.toByte(),
            0x00.toByte(), 0x10.toByte(), 0x4A.toByte(), 0x46.toByte(),
            0x49.toByte(), 0x46.toByte(), 0x00.toByte(), 0x01.toByte(),
            0x01.toByte(), 0x00.toByte(), 0x00.toByte(), 0x01.toByte(),
            0x00.toByte(), 0x01.toByte(), 0x00.toByte(), 0x00.toByte(),
            0xFF.toByte(), 0xDB.toByte(), 0x00.toByte(), 0x43.toByte(),
            0x00.toByte(), 0x08.toByte(), 0x06.toByte(), 0x06.toByte(),
            0x07.toByte(), 0x06.toByte(), 0x05.toByte(), 0x08.toByte(),
            0xFF.toByte(), 0xD9.toByte()
        )
        pushFrame(blackJpeg)
    }

    private fun acceptLoop() {
        try {
            serverSocket = ServerSocket(port).also { it.reuseAddress = true }
            Log.i(TAG, "Listening on port $port")
            while (running) {
                try {
                    val socket = serverSocket!!.accept()
                    socket.soTimeout = 5000
                    executor.submit { handleClient(socket) }
                } catch (e: SocketException) {
                    if (running) Log.e(TAG, "Accept error", e)
                }
            }
        } catch (e: Exception) {
            if (running) Log.e(TAG, "Server error", e)
        }
    }

    private fun handleClient(socket: Socket) {
        try {
            val input = BufferedReader(InputStreamReader(socket.getInputStream()))
            val requestLine = input.readLine() ?: return

            Log.i(TAG, "Request: $requestLine from ${socket.inetAddress.hostAddress}")

            val headers = mutableMapOf<String, String>()
            var line = input.readLine()
            while (!line.isNullOrBlank()) {
                val idx = line.indexOf(':')
                if (idx > 0) {
                    headers[line.substring(0, idx).trim().lowercase()] = line.substring(idx + 1).trim()
                }
                line = input.readLine()
            }

            val parts = requestLine.split(" ")
            if (parts.size < 2) { socket.close(); return }
            val path = parts[1].split("?")[0].lowercase()

            socket.soTimeout = 0

            when {
                path == "/video" || path == "/mjpeg" || path == "/" -> serveVideo(socket)
                path == "/audio" || path == "/audio.wav" || path == "/audio.pcm" -> serveAudio(socket)
                path == "/info" -> serveInfo(socket)
                else -> serveNotFound(socket)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Client handler error: ${e.message}")
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun serveVideo(socket: Socket) {
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 65536))
        try {
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: multipart/x-mixed-replace; boundary=$BOUNDARY\r\n")
                append("Cache-Control: no-cache, no-store, must-revalidate\r\n")
                append("Pragma: no-cache\r\n")
                append("Expires: 0\r\n")
                append("Connection: keep-alive\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.flush()

            val client = VideoClient(MAX_FRAME_QUEUE)
            videoClients.add(client)

            latestFrame?.let { client.offer(it) }

            try {
                while (running && !socket.isClosed) {
                    val frame = client.poll(2000) ?: continue

                    val partHeader = buildString {
                        append("--$BOUNDARY\r\n")
                        append("Content-Type: image/jpeg\r\n")
                        append("Content-Length: ${frame.size}\r\n")
                        append("\r\n")
                    }
                    output.write(partHeader.toByteArray(Charsets.US_ASCII))
                    output.write(frame)
                    output.write("\r\n".toByteArray(Charsets.US_ASCII))
                    output.flush()
                }
            } finally {
                videoClients.remove(client)
                client.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Video stream ended: ${e.message}")
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun serveAudio(socket: Socket) {
        val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream(), 16384))
        try {
            val header = buildString {
                append("HTTP/1.1 200 OK\r\n")
                append("Content-Type: audio/L16; rate=16000; channels=1\r\n")
                append("Cache-Control: no-cache\r\n")
                append("Connection: keep-alive\r\n")
                append("Access-Control-Allow-Origin: *\r\n")
                append("\r\n")
            }
            output.write(header.toByteArray(Charsets.US_ASCII))
            output.flush()

            val client = AudioClient(MAX_AUDIO_QUEUE)
            audioClients.add(client)

            try {
                while (running && !socket.isClosed) {
                    val data = client.poll(2000) ?: continue
                    output.write(data)
                    output.flush()
                }
            } finally {
                audioClients.remove(client)
                client.close()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Audio stream ended: ${e.message}")
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun serveInfo(socket: Socket) {
        val body = """{"service":"PiPCam","version":"1.0","video":"/video","audio":"/audio","width":640,"height":480,"fps":25,"sampleRate":16000}"""
        val response = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: application/json\r\n")
            append("Content-Length: ${body.length}\r\n")
            append("Access-Control-Allow-Origin: *\r\n")
            append("\r\n")
            append(body)
        }
        try {
            socket.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
        } finally {
            socket.close()
        }
    }

    private fun serveNotFound(socket: Socket) {
        val body = "404 Not Found\n/video - MJPEG stream\n/audio - PCM audio stream\n/info - JSON info"
        val response = buildString {
            append("HTTP/1.1 404 Not Found\r\n")
            append("Content-Type: text/plain\r\n")
            append("Content-Length: ${body.length}\r\n")
            append("\r\n")
            append(body)
        }
        try {
            socket.getOutputStream().write(response.toByteArray(Charsets.UTF_8))
            socket.getOutputStream().flush()
        } finally {
            socket.close()
        }
    }

    inner class VideoClient(private val maxSize: Int) {
        private val queue = LinkedBlockingQueue<ByteArray>(maxSize)
        @Volatile var closed = false

        fun offer(frame: ByteArray): Boolean {
            if (closed) return false
            if (queue.remainingCapacity() == 0) {
                queue.poll()
            }
            return queue.offer(frame)
        }

        fun poll(timeoutMs: Long): ByteArray? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)

        fun close() {
            closed = true
            queue.clear()
        }
    }

    inner class AudioClient(private val maxSize: Int) {
        private val queue = LinkedBlockingQueue<ByteArray>(maxSize)
        @Volatile var closed = false

        fun offer(data: ByteArray): Boolean {
            if (closed) return false
            if (queue.remainingCapacity() == 0) {
                queue.poll()
            }
            return queue.offer(data)
        }

        fun poll(timeoutMs: Long): ByteArray? = queue.poll(timeoutMs, TimeUnit.MILLISECONDS)

        fun close() {
            closed = true
            queue.clear()
        }
    }
}