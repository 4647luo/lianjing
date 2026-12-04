package com.lutcamera.lutcamerapro.network

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** PTP/IP packet framing. Offsets include the eight-byte IP header, not a USB container. */
internal object PtpIpWire {
    /** 整段数据（多包累加）的上限，按相机样张/视频预留。 */
    const val MAX_DATA = 128 * 1024 * 1024
    /** 单帧 PTP/IP 包头声明长度上限：控制/事件/元数据帧都远小于此，异常大包直接拒绝，避免按声明长度一次性分配。 */
    private const val PACKET_MAX = 16 * 1024 * 1024
    fun le(bytes: ByteArray): ByteBuffer = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    fun packet(type: Int, payload: ByteArray = byteArrayOf()): ByteArray =
        ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(8 + payload.size).putInt(type).put(payload).array()

    fun read(input: InputStream, beforeRead: () -> Unit = {}, trace: (String, ByteArray) -> Unit = { _, _ -> }): ByteArray {
        fun fully(bytes: ByteArray, start: Int, end: Int) {
            var pos = start
            while (pos < end) {
                beforeRead()
                val count = try { input.read(bytes, pos, end - pos) } catch (e: IOException) {
                    trace("RX_PARTIAL_ERROR ${e.javaClass.simpleName}: ${e.message}", bytes.copyOf(pos)); throw e
                }
                if (count <= 0) { trace("RX_PARTIAL_EOF", bytes.copyOf(pos)); throw EOFException("PTP/IP connection closed mid-packet") }
                pos += count
            }
        }
        val header = ByteArray(8)
        fully(header, 0, 8)
        val length = le(header).int
        if (length !in 8..PACKET_MAX) { trace("RX_INVALID_HEADER", header); throw IOException("Invalid PTP/IP packet length: $length") }
        return ByteArray(length).also {
            header.copyInto(it)
            fully(it, 8, length)
            trace("RX", it)
        }
    }

    /**
     * 排干命令通道上迟到的事务尾巴，必须按 PTP/IP 包头整包读取/跳过。
     *
     * 不能直接 input.read(buf) 把字节读走：一次 read 可能只取走半个包，剩下的半个包
     * 会被下一条命令当成包头，读出 0x7BCFA931 这类“包长”，命令流从此错位。
     * 这里先读 8 字节包头，再按声明长度跳过包体；只有完整跳过一个包才算排干。
     *
     * @return 已完整丢弃的字节数。包头前 EOF/超时视为没有迟到数据，返回已丢弃量。
     * @throws IOException 包体读到一半超时/EOF，或声明长度非法/包过大：流已错位，调用方必须重连。
     */
    fun drain(input: InputStream, beforeRead: () -> Unit = {}, keepGoing: () -> Boolean = { true },
              trace: (String, ByteArray) -> Unit = { _, _ -> }): Long {
        val header = ByteArray(8)
        val skip = ByteArray(8192)
        var total = 0L
        while (keepGoing()) {
            var got = 0
            while (got < header.size) {
                beforeRead()
                val n = try {
                    input.read(header, got, header.size - got)
                } catch (e: SocketTimeoutException) {
                    if (got == 0) return total
                    throw IOException("PTP/IP drain timeout after $got header bytes", e)
                }
                if (n < 0) {
                    if (got == 0) return total
                    throw EOFException("PTP/IP connection closed mid-packet")
                }
                got += n
            }
            val length = le(header).int
            if (length !in 8..PACKET_MAX) {
                trace("RX_INVALID_HEADER", header)
                throw IOException("Invalid PTP/IP packet length: $length")
            }
            // 迟到包不应是整张原图；超过 512 KB 说明相机还在持续吐数据，排不干净，交给调用方重连。
            if (length > 512 * 1024) throw IOException("PTP/IP drain packet too large: $length")
            var remaining = length - 8
            while (remaining > 0) {
                if (!keepGoing()) throw IOException("PTP/IP drain budget exhausted mid-packet")
                beforeRead()
                val n = try {
                    input.read(skip, 0, minOf(remaining, skip.size))
                } catch (e: SocketTimeoutException) {
                    throw IOException("PTP/IP drain timeout with $remaining payload bytes left", e)
                }
                if (n < 0) throw EOFException("PTP/IP connection closed mid-packet")
                remaining -= n
            }
            total += length
            if (total > 512 * 1024) throw IOException("PTP/IP drain overflow: $total")
            trace("RX_DRAINED", header)
        }
        return total
    }

    fun type(packet: ByteArray): Int {
        if (packet.size < 8 || le(packet).int != packet.size) throw IOException("Invalid PTP/IP header")
        return le(packet).getInt(4)
    }

    data class Response(val code: Int, val transaction: Int, val parameters: IntArray)
    fun response(packet: ByteArray, expectedType: Int = 7): Response {
        if (type(packet) != expectedType || packet.size < 14 || (packet.size - 14) % 4 != 0)
            throw IOException("Malformed PTP/IP response/event")
        val b = le(packet)
        return Response(b.getShort(8).toInt() and 0xffff, b.getInt(10),
            IntArray((packet.size - 14) / 4) { b.getInt(14 + it * 4) })
    }

    data class Result(val response: Response, val data: ByteArray)

    /** One complete transaction; the caller must serialize access and close on framing/IO errors. */
    fun transaction(input: InputStream, output: OutputStream, id: Int, opcode: Int,
                    params: IntArray = intArrayOf(), outgoing: ByteArray? = null,
                    maxData: Int = MAX_DATA, trace: (String, ByteArray) -> Unit = { _, _ -> },
                    onDataProgress: (copied: Long, total: Long) -> Unit = { _, _ -> },
                    beforeRead: () -> Unit = {},
                    /** 非空时数据包直接写入这个流，不在内存里攒整份文件；此时 Result.data 为空。 */
                    dataSink: OutputStream? = null): Result {
        fun send(bytes: ByteArray) {
            trace("TX_ATTEMPT", bytes)
            output.write(bytes)
            trace("TX_WRITTEN", bytes)
        }
        val request = ByteBuffer.allocate(10 + 4 * params.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(if (outgoing == null) 1 else 2).putShort(opcode.toShort()).putInt(id)
        params.forEach { request.putInt(it) }
        send(packet(6, request.array()))
        if (outgoing != null) {
            send(packet(9, ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(id).putLong(outgoing.size.toLong()).array()))
            send(packet(12, ByteBuffer.allocate(4 + outgoing.size).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(id).put(outgoing).array()))
        }
        output.flush()
        val data = ByteArrayOutputStream()
        var copied = 0L
        var expected: Long? = null
        var ended = false
        while (true) {
            val p = read(input, beforeRead, trace)
            val b = le(p)
            when (type(p)) {
                7 -> {
                    val r = response(p)
                    if (r.transaction != id) throw IOException("PTP/IP transaction mismatch")
                    // Z30 may send StartData(0), then an error response without EndData.
                    val emptyError = r.code != 0x2001 && expected == 0L && copied == 0L
                    if (expected != null && !emptyError && (!ended || copied != expected))
                        throw IOException("Incomplete PTP/IP data phase")
                    return Result(r, if (dataSink == null) data.toByteArray() else ByteArray(0))
                }
                9 -> {
                    if (p.size != 20 || b.getInt(8) != id || expected != null)
                        throw IOException("Invalid PTP/IP StartData")
                    val size = b.getLong(12)
                    if (size < 0 || size > maxData) throw IOException("PTP/IP data exceeds limit: $size")
                    expected = size
                }
                10, 12 -> {
                    if (p.size < 12 || b.getInt(8) != id || expected == null || ended)
                        throw IOException("Invalid PTP/IP data packet")
                    val chunk = p.size - 12
                    if (copied + chunk > expected)
                        throw IOException("PTP/IP data exceeds declared length")
                    if (dataSink != null) dataSink.write(p, 12, chunk) else data.write(p, 12, chunk)
                    copied += chunk
                    ended = type(p) == 12
                    onDataProgress(copied, expected ?: 0L)
                }
                13 -> { send(packet(14)); output.flush() }
                else -> throw IOException("Unexpected PTP/IP packet type ${type(p)}")
            }
        }
    }

    fun remainingMillis(deadlineNanos: Long): Int {
        val left = deadlineNanos - System.nanoTime()
        if (left <= 0) throw SocketTimeoutException("PTP/IP transaction deadline exceeded")
        return ((left + 999_999) / 1_000_000).coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
    }

    data class NumericProperty(val code: Int, val type: Int, val writable: Boolean,
                               val current: Long, val values: LongArray,
                               val min: Long, val max: Long, val step: Long)
    fun numericProperty(data: ByteArray): NumericProperty {
        if (data.size < 5) throw IOException("Truncated property descriptor")
        val b = le(data)
        val code = b.short.toInt() and 0xffff
        val type = b.short.toInt() and 0xffff
        val writable = b.get().toInt() == 1
        fun value(): Long = when (type) {
            1 -> b.get().toLong()
            2 -> b.get().toLong() and 0xff
            3 -> b.short.toLong()
            4 -> b.short.toLong() and 0xffff
            5 -> b.int.toLong()
            6 -> b.int.toLong() and 0xffffffffL
            7, 8 -> b.long
            else -> throw IOException("Non-numeric/unsupported property type: $type")
        }
        try {
            value() // factory default
            val current = value()
            var values = longArrayOf()
            var min = 0L; var max = 0L; var step = 0L
            when (b.get().toInt()) {
                0 -> Unit
                1 -> { min = value(); max = value(); step = value() }
                2 -> { val count = b.short.toInt() and 0xffff; values = LongArray(count) { value() } }
                else -> throw IOException("Unknown property form")
            }
            return NumericProperty(code, type, writable, current, values, min, max, step)
        } catch (e: java.nio.BufferUnderflowException) {
            throw IOException("Truncated property descriptor", e)
        }
    }

    data class DeviceInfo(val manufacturer: String, val model: String, val firmware: String,
                          val serial: String, val operations: Set<Int>, val properties: Set<Int>)

    /**
     * 受限会话的两种形态，不能混为一谈：
     * - COMPUTER：相机停在「连接至计算机」向导里，能读图但拒绝删除/写入/控制；
     * - PAIRING：相机只公布 0x952B/0x935A 这一小组命令，在等用户确认配对。
     */
    enum class RestrictedKind { NONE, COMPUTER, PAIRING }

    /** Computer 受限会话里实测可用的读取/查询命令；写入、删除、拍摄都不在其中。 */
    private val COMPUTER_READ_OPS = setOf(
        0x1004, // GetStorageIDs
        0x1005, // GetStorageInfo
        0x1006, // GetNumObjects
        0x1007, // GetObjectHandles
        0x1008, // GetObjectInfo
        0x1009, // GetObject
        0x100A, // GetThumb
        0x1014, // GetDevicePropDesc
        0x1015, // GetDevicePropValue
        0x101B, // GetPartialObject
        0x90C4  // Nikon 大缩略图
    )

    /** 任何受限会话都允许的会话管理/配对命令。 */
    private val SESSION_OPS = setOf(0x1001, 0x1002, 0x1003, 0x952B, 0x935A, 0x9435, 0x9439)

    // Observed on Z30 V1.20 before full control is available. Do not infer unknown opcode semantics.
    fun restrictedNikonProfile(operations: Set<Int>): Boolean =
        restrictedKind(operations) != RestrictedKind.NONE

    /**
     * 仅凭操作码区分「电脑会话」和「待配对」：
     * 电脑会话会公布一批媒体读取命令；待配对态不会。阈值取得保守，
     * 认不出来时按待配对处理，仍可走原有配对流程。
     */
    fun restrictedKind(operations: Set<Int>): RestrictedKind {
        val looksRestricted = 0x952b in operations && 0x935a in operations &&
            0x9201 !in operations && 0x9203 !in operations
        if (!looksRestricted) return RestrictedKind.NONE
        val readHits = operations.count { it in COMPUTER_READ_OPS }
        return if (readHits >= 2) RestrictedKind.COMPUTER else RestrictedKind.PAIRING
    }

    /** 受限会话里哪些操作可以放行；Computer 会放行只读媒体路径。 */
    fun restrictedAllows(kind: RestrictedKind, opcode: Int): Boolean = when (kind) {
        RestrictedKind.NONE -> true
        RestrictedKind.PAIRING -> opcode in SESSION_OPS
        RestrictedKind.COMPUTER -> opcode in SESSION_OPS || opcode in COMPUTER_READ_OPS
    }

    fun pairingCode(data: ByteArray): String {
        if (data.size < 4) throw IOException("配对回复缺少四位验证码")
        val digits = data.takeLast(4).map { it.toInt() and 255 }
        if (digits.any { it !in 0..9 }) throw IOException("配对验证码格式与已知协议不符，已停止")
        return digits.joinToString("")
    }
    fun deviceInfo(data: ByteArray): DeviceInfo {
        val b = le(data)
        fun string(): String {
            val count = b.get().toInt() and 0xff
            if (count == 0) return ""
            val chars = CharArray(count) { b.short.toInt().toChar() }
            return String(chars).trimEnd('\u0000')
        }
        fun array(): Set<Int> {
            val count = b.int
            if (count < 0 || count > b.remaining()/2) throw IOException("Invalid device capability array")
            return (0 until count).map { b.short.toInt() and 0xffff }.toSet()
        }
        try {
            b.short; b.int; b.short; string(); b.short
            val ops = array(); array(); val props = array(); array(); array()
            return DeviceInfo(string(), string(), string(), string(), ops, props)
        } catch (e: java.nio.BufferUnderflowException) { throw IOException("Truncated device info", e) }
    }
}
