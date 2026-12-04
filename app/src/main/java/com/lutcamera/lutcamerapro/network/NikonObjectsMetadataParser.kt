package com.lutcamera.lutcamerapro.network

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 解析尼康 0x9434 GetObjectsMetaData 的返回，只取每条记录里的 ObjectHandle。
 *
 * 反编译样本（ImagingConsole i81.E）里有两代布局：
 * - v1：首 4 字节不是 200，记录数在 +4，记录从 +8 开始，固定 16 字节；
 * - v2：首 4 字节是 200，记录长度在 +4（至少 24），记录数在 +8，记录从 +12 开始。
 * 每条记录的前 4 字节都是 ObjectHandle。
 *
 * 这个解析器只用于「0x1007 全存储句柄失败」后的兜底；拿到的句柄仍会逐条走
 * 0x1008 GetObjectInfo 校验，解析偏差不会直接变成图库里的错误条目。
 */
internal object NikonObjectsMetadataParser {
    private const val V2_MARKER = 200
    private const val V1_RECORD_SIZE = 16
    private const val V2_MIN_RECORD_SIZE = 24

    fun handles(packet: ByteArray?): List<Int> {
        if (packet == null || packet.size < 8) return emptyList()
        val buffer = ByteBuffer.wrap(packet).order(ByteOrder.LITTLE_ENDIAN)
        val first = buffer.getInt(0)

        val recordSize: Int
        val count: Int
        val recordsOffset: Int
        if (first == V2_MARKER) {
            if (packet.size < 12) return emptyList()
            recordSize = buffer.getInt(4)
            count = buffer.getInt(8)
            recordsOffset = 12
            if (recordSize < V2_MIN_RECORD_SIZE) return emptyList()
        } else {
            recordSize = V1_RECORD_SIZE
            count = buffer.getInt(4)
            recordsOffset = 8
        }

        if (count <= 0 || count > 100_000) return emptyList()
        val available = (packet.size - recordsOffset).coerceAtLeast(0)
        if (recordSize <= 0 || available / recordSize < count) return emptyList()

        val handles = ArrayList<Int>(count)
        for (index in 0 until count) {
            val offset = recordsOffset + index * recordSize
            val handle = buffer.getInt(offset)
            // 0 和 0xFFFFFFFF 都不是有效 ObjectHandle；其余交给 0x1008 再校验。
            if (handle != 0 && handle != -1) handles.add(handle)
        }
        return handles.distinct()
    }
}
