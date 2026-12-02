package com.lutcamera.lutcamerapro.network.nikon.gps

import java.util.Calendar
import java.util.TimeZone
import kotlin.math.roundToLong

/**
 * Nikon「连接至智能设备 → Wi-Fi」的 PTP GPS 负载。
 *
 * 公开协议资料确认的字节布局：
 * - `0x952A` UpdateClockData：10 字节，UTC 年月日时分秒 + 时区小时；
 * - `0x9523` UpdateGpsData：41 字节，位图 0x7B、度/分/厘分/万分之一分坐标、
 *   海拔与 UTC 时间；坐标不是度分秒。
 *
 * 这里只实现 PTP 路线的 `PTP_LEGACY` 写法，和公开协议资料中的 NikonPayloads 一致。
 */
object NikonPtpGpsPayload {

    /** 一次 GPS 写入的响应码；clockCode==0 表示本次跳过校时，resetCode 保留字段但不再发送全零清除。 */
    data class Outcome(
        val clockCode: Int,
        val resetCode: Int,
        val writeCode: Int,
        val payload: ByteArray
    ) {
        val isOk: Boolean get() = writeCode == 0x2001
    }

    /** 带步骤与 PTP 响应码的失败，调度层据此区分 0x2019 与真正的错误。 */
    class StepException(
        val step: String,
        val responseCode: Int,
        message: String
    ) : java.io.IOException(message)

    /** 10 字节校时负载。 */
    fun clock(
        epochMillis: Long = System.currentTimeMillis(),
        zoneOffsetHours: Int = defaultZoneOffsetHours()
    ): ByteArray {
        val utc = utcCalendar(epochMillis)
        val out = ByteArray(10)
        put16(out, 0, utc.get(Calendar.YEAR))
        out[2] = (utc.get(Calendar.MONTH) + 1).toByte()
        out[3] = utc.get(Calendar.DAY_OF_MONTH).toByte()
        out[4] = utc.get(Calendar.HOUR_OF_DAY).toByte()
        out[5] = utc.get(Calendar.MINUTE).toByte()
        out[6] = utc.get(Calendar.SECOND).toByte()
        out[7] = 0
        put16(out, 8, zoneOffsetHours)
        return out
    }

    /**
     * 41 字节 GPS 负载。
     *
     * 高度缺失时仍按样本写位图 123 与 0 米；PTP 样本固定宣称“有高度”。
     */
    fun gps(
        latitude: Double,
        longitude: Double,
        altitudeMeters: Double?,
        epochMillis: Long = System.currentTimeMillis()
    ): ByteArray {
        val utc = utcCalendar(epochMillis)
        val out = ByteArray(41)
        val negative = altitudeMeters != null && altitudeMeters < 0.0
        val altitude = altitudeMeters ?: 0.0

        put16(out, 0, 123)
        writeCoordinate(out, 2, latitude, 'N', 'S', 90.0)
        writeCoordinate(out, 7, longitude, 'E', 'W', 180.0)

        out[12] = if (negative) 1 else 0
        out[13] = if (negative) 'N'.code.toByte() else 'P'.code.toByte()
        put16(out, 14, kotlin.math.abs(altitude).toInt().coerceIn(0, 65535))

        put16(out, 16, utc.get(Calendar.YEAR))
        out[18] = (utc.get(Calendar.MONTH) + 1).toByte()
        out[19] = utc.get(Calendar.DAY_OF_MONTH).toByte()
        out[20] = utc.get(Calendar.HOUR_OF_DAY).toByte()
        out[21] = utc.get(Calendar.MINUTE).toByte()
        out[22] = utc.get(Calendar.SECOND).toByte()
        out[23] = (utc.get(Calendar.MILLISECOND) / 100).toByte()

        out[24] = 1
        val datum = "WGS-84".toByteArray(Charsets.US_ASCII)
        System.arraycopy(datum, 0, out, 25, datum.size)
        out[31] = 0
        return out
    }

    private fun writeCoordinate(
        out: ByteArray,
        offset: Int,
        value: Double,
        positive: Char,
        negative: Char,
        limit: Double
    ) {
        val absolute = kotlin.math.min(kotlin.math.abs(value), limit)
        // 样本用整数刻度：1 度 = 600000，1 分 = 10000，厘分 = 100。
        val scaled = (absolute * 600_000.0).roundToLong()
        val degrees = (scaled / 600_000L).toInt()
        val rest = (scaled % 600_000L).toInt()
        val minutes = rest / 10_000
        val centiMinutes = (rest % 10_000) / 100
        val tenThousandth = (rest % 10_000) % 100

        out[offset] = if (value < 0.0) negative.code.toByte() else positive.code.toByte()
        out[offset + 1] = degrees.toByte()
        out[offset + 2] = minutes.toByte()
        out[offset + 3] = centiMinutes.toByte()
        out[offset + 4] = tenThousandth.toByte()
    }

    private fun put16(out: ByteArray, offset: Int, value: Int) {
        out[offset] = value.toByte()
        out[offset + 1] = (value shr 8).toByte()
    }

    private fun utcCalendar(epochMillis: Long): Calendar =
        Calendar.getInstance(TimeZone.getTimeZone("UTC")).apply {
            timeInMillis = epochMillis
        }

    fun defaultZoneOffsetHours(): Int =
        TimeZone.getDefault().getOffset(System.currentTimeMillis()) / 3_600_000
}
