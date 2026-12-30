package com.navil.android.service

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothSocket
import com.navil.android.protocol.MiWearProtocol
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Low-level RFCOMM channel 5 transport for Xiaomi Smart Band 9 (vela-v5).
 * Owns socket lifecycle, synchronized writes, sequence counter, reader thread, and auto-ACK.
 */
internal class MiBandSppTransport {
    private val sppUuid = UUID.fromString("00001101-0000-1000-8000-00805f9b34fb")
    private val writeLock = Any()
    private val frameQueue = LinkedBlockingQueue<MiWearProtocol.Frame>()

    private var socket: BluetoothSocket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null
    private var rxBuffer: ByteArray = ByteArray(0)
    private var readerThread: Thread? = null
    private val txSeq = AtomicInteger(2)

    @Volatile var autoAckEnabled: Boolean = false
    @Volatile var onIncomingData: ((MiWearProtocol.DataPayload) -> Unit)? = null

    val isConnected: Boolean
        get() = socket?.isConnected == true

    @SuppressLint("MissingPermission")
    fun open(adapter: BluetoothAdapter, device: BluetoothDevice, onLog: (String) -> Unit) {
        val sock = openRfcommSocket(device)
        try {
            adapter.cancelDiscovery()
            sock.connect()
        } catch (e: Exception) {
            runCatching { sock.close() }
            throw e
        }
        socket = sock
        input = sock.inputStream
        output = sock.outputStream
        txSeq.set(2)
        startReaderLoop(sock.inputStream, onLog)
    }

    fun nextSeq(): Int = txSeq.getAndUpdate { (it + 1) and 0xFF } and 0xFF

    fun writeRaw(bytes: ByteArray) {
        synchronized(writeLock) {
            output?.write(bytes)
            output?.flush()
        }
    }

    fun sendEncrypted(keys: MiWearProtocol.SessionKeys, plainPayload: ByteArray) {
        synchronized(writeLock) {
            val frame = MiWearProtocol.encodeDataFrame(
                seq = nextSeq(),
                channel = MiWearProtocol.CH_PB,
                opcode = MiWearProtocol.OP_ENCRYPTED,
                payload = MiWearProtocol.aes128Ctr(keys.encKey, plainPayload)
            )
            output?.write(frame)
            output?.flush()
        }
    }

    fun readNextFrame(timeoutMs: Long): MiWearProtocol.Frame? {
        return frameQueue.poll(timeoutMs, TimeUnit.MILLISECONDS)
    }

    fun readNextDataFrame(timeoutMs: Long, onLog: (String) -> Unit): MiWearProtocol.DataPayload? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(100)
            val frame = readNextFrame(remaining) ?: return null
            if (frame.type == MiWearProtocol.PKT_ACK) continue
            if (frame.type == MiWearProtocol.PKT_DATA) {
                if (!autoAckEnabled) {
                    writeRaw(MiWearProtocol.encodeAck(frame.seq))
                }
                val data = MiWearProtocol.unpackData(frame.body)
                if (data != null) return data
            } else {
                onLog("SPP: skip frame type=${frame.type} seq=${frame.seq}")
            }
        }
        return null
    }

    /**
     * Reads data frames until [timeoutMs] expires, decrypting encrypted payloads and returning
     * the first non-null result produced by [match].
     */
    fun <T : Any> awaitCommand(
        keys: MiWearProtocol.SessionKeys,
        timeoutMs: Long,
        onLog: (String) -> Unit,
        match: (cmd: MiWearProtocol.PbMessage, decoded: ByteArray) -> T?
    ): T? {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val remaining = (deadline - System.currentTimeMillis()).coerceAtLeast(100)
            val resp = readNextDataFrame(remaining, onLog) ?: return null
            val decoded = if (resp.opcode == MiWearProtocol.OP_ENCRYPTED) {
                MiWearProtocol.aes128Ctr(keys.decKey, resp.payload)
            } else {
                resp.payload
            }
            val cmd = MiWearProtocol.parsePb(decoded)
            val result = match(cmd, decoded)
            if (result != null) return result
        }
        return null
    }

    fun close() {
        autoAckEnabled = false
        readerThread?.interrupt()
        readerThread = null
        frameQueue.clear()
        runCatching { input?.close() }
        runCatching { output?.close() }
        runCatching { socket?.close() }
        input = null
        output = null
        socket = null
    }

    @SuppressLint("MissingPermission")
    private fun openRfcommSocket(device: BluetoothDevice): BluetoothSocket {
        // Prefer direct insecure RFCOMM channel 5 (matches Mi Band 9 vela-v5), fallback to standard UUID.
        return runCatching {
            val method = device.javaClass.getMethod("createInsecureRfcommSocket", Int::class.javaPrimitiveType)
            method.invoke(device, 5) as BluetoothSocket
        }.getOrElse {
            device.createInsecureRfcommSocketToServiceRecord(sppUuid)
        }
    }

    private fun startReaderLoop(inp: InputStream, onLog: (String) -> Unit) {
        readerThread?.interrupt()
        frameQueue.clear()
        rxBuffer = ByteArray(0)
        readerThread = Thread {
            val tmp = ByteArray(2048)
            try {
                while (!Thread.currentThread().isInterrupted) {
                    val n = inp.read(tmp)
                    if (n < 0) {
                        onLog("SPP RX: remote closed (EOF)")
                        break
                    }
                    if (n > 0) {
                        val merged = ByteArray(rxBuffer.size + n)
                        System.arraycopy(rxBuffer, 0, merged, 0, rxBuffer.size)
                        System.arraycopy(tmp, 0, merged, rxBuffer.size, n)
                        val (frames, rawTail) = MiWearProtocol.parseFrames(merged)
                        rxBuffer = capRxBuffer(rawTail)
                        if (frames.isEmpty()) {
                            onLog("SPP RX raw (${n}B): ${MiWearProtocol.bytesToHex(tmp.copyOf(minOf(n, 24)))}")
                        }
                        for (f in frames) {
                            if (f.type == MiWearProtocol.PKT_DATA && autoAckEnabled) {
                                // ACK immediately so the band does not flood retries.
                                runCatching { writeRaw(MiWearProtocol.encodeAck(f.seq)) }
                                MiWearProtocol.unpackData(f.body)?.let { onIncomingData?.invoke(it) }
                            } else if (f.type != MiWearProtocol.PKT_ACK) {
                                onLog("SPP RX frame: type=${f.type} seq=${f.seq} len=${f.body.size}")
                            }
                            frameQueue.offer(f)
                        }
                    }
                }
            } catch (e: Exception) {
                if (!Thread.currentThread().isInterrupted) {
                    onLog("SPP RX stopped: ${e.message}")
                }
            }
        }.apply {
            isDaemon = true
            start()
        }
    }

    private fun capRxBuffer(tail: ByteArray): ByteArray {
        if (tail.size <= MAX_RX_BUFFER_BYTES) return tail
        val magic = MiWearProtocol.MAGIC
        for (i in tail.size - 2 downTo 0) {
            if (tail[i] == magic[0] && tail[i + 1] == magic[1]) {
                return tail.copyOfRange(i, tail.size)
            }
        }
        return ByteArray(0)
    }

    private companion object {
        const val MAX_RX_BUFFER_BYTES = 64 * 1024
    }
}
