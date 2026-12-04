package com.lutcamera.lutcamerapro.ui.douk

import android.content.Context
import android.graphics.BitmapFactory
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.widget.Toast
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.lutcamera.lutcamerapro.log.DoukLog
import com.lutcamera.lutcamerapro.model.CameraStorageFile
import com.lutcamera.lutcamerapro.network.CameraHotspot
import com.lutcamera.lutcamerapro.network.CameraLanProbe
import com.lutcamera.lutcamerapro.network.LiveViewQuality
import com.lutcamera.lutcamerapro.network.NikonGeneration
import com.lutcamera.lutcamerapro.network.NikonPtpClient
import com.lutcamera.lutcamerapro.network.PtpDiscovery
import com.lutcamera.lutcamerapro.network.SoftApDetector
import com.lutcamera.lutcamerapro.network.UsbPtpClient
import com.lutcamera.lutcamerapro.network.nikon.ble.BleGpsClient
import com.lutcamera.lutcamerapro.network.nikon.ble.NikonBleRemoteClient
import com.lutcamera.lutcamerapro.ui.screens.connect.nikon.NikonViewModel
import com.lutcamera.lutcamerapro.ui.screens.connect.nikon.WirelessSubMode
import org.json.JSONArray
import org.json.JSONObject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/** 上次 AP 直连连成功的目标地址，存在 nikon_transport 同一份 prefs 里。 */
private const val PREF_LAST_AP_IP = "last_ap_ip"

/** 三种相机连接方式（外加蓝牙用于 GPS 推送）。 */
enum class ConnectMode(val label: String, val summary: String, val detail: String) {
    WIFI_STA("Wi-Fi STA", "相机连手机热点", "相机菜单 → 连接至智能设备 → 加入手机热点，App 用相机获得的 IP 建立 PTP/IP 连接"),
    WIFI_AP("Wi-Fi AP 直连", "手机连相机热点", "相机菜单 → 连接至智能设备 → 相机作为热点，手机连上相机 Wi-Fi 后由 App 自动探测相机 IP（15740 端口）"),
    USB_PTP("USB PTP", "数据线直连", "相机「设定菜单 → USB 数据连接」选「连接到计算机（照相机控制）」或 MTP/PTP，机身屏幕显示「连接至计算机」就是该状态，OTG 数据线接手机后走标准 PTP"),
    BLUETOOTH("蓝牙", "GPS / 遥控快门", "配对相机蓝牙后可推送手机定位，部分机型还能用 ML‑L7 协议遥控快门与录像；不承担图像传输")
}

/** 控制页顶部两种工作模式。 */
enum class CaptureMode(val label: String) {
    VIDEO("视频"),
    STILL("拍摄")
}

data class CameraProfile(
    val name: String = "未连接",
    val model: String = "—",
    val lens: String = "—",
    val lensFocal: String = "",
    val batteryPercent: Int = -1,
    val storageFreeMb: Int = 0,
    val storageTotalMb: Int = 0,
    val firmware: String = "—"
)

data class DiscoveredCamera(
    val name: String,
    val model: String,
    val mode: ConnectMode,
    val address: String
)

data class CameraParam(
    val key: String,
    val label: String,
    val value: String,
    val options: List<String>
)

/** 控制页的一张参数卡片：用户可改名、可决定哪些功能放进这张卡。 */
data class ParamCardGroup(
    val id: String,
    val name: String,
    val keys: List<String>
)

/** 把设置里存的 key 顺序合并到默认顺序：认得的 key 保留用户顺序，缺的补在末尾。 */
private fun mergedParamOrder(saved: String, defaults: List<String>): List<String> {
    val ids = saved.split(',').map { it.trim() }.filter { it.isNotBlank() && it in defaults }.distinct()
    return ids + defaults.filterNot { it in ids }
}

/** 把设置里存的隐藏 key 还原成列表，只接受当前目录里存在的 key。 */
private fun restoredHiddenKeys(saved: String, defaults: List<String>): List<String> =
    saved.split(',').map { it.trim() }.filter { it.isNotBlank() && it in defaults }.distinct()

/** 自定义参数卡片序列化：只用系统自带的 org.json，不额外引依赖。 */
private fun encodeParamGroups(groups: List<ParamCardGroup>): String {
    val arr = JSONArray()
    groups.forEach { group ->
        arr.put(
            JSONObject().apply {
                put("id", group.id)
                put("name", group.name)
                put("keys", JSONArray(group.keys))
            }
        )
    }
    return arr.toString()
}

/**
 * 读回自定义卡片；坏数据直接回默认值。
 * 新版本新增、但旧分组里没有的参数，自动补进最后一张卡，避免功能直接消失。
 */
private fun decodeParamGroups(saved: String, defaults: List<ParamCardGroup>): List<ParamCardGroup> {
    if (saved.isBlank()) return defaults
    val parsed = runCatching {
        val arr = JSONArray(saved)
        buildList {
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val keysArr = obj.optJSONArray("keys") ?: JSONArray()
                val keys = buildList {
                    for (j in 0 until keysArr.length()) {
                        keysArr.optString(j).takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
                val id = obj.optString("id").ifBlank { "card_$i" }
                val name = obj.optString("name").ifBlank { "卡片 ${i + 1}" }
                add(ParamCardGroup(id, name, keys.distinct()))
            }
        }
    }.getOrNull()
    if (parsed.isNullOrEmpty()) return defaults

    val allDefaultKeys = defaults.flatMap { it.keys }.distinct()
    val covered = parsed.flatMap { it.keys }.toSet()
    val missing = allDefaultKeys.filterNot { it in covered }
    if (missing.isEmpty()) return parsed
    // 补进已有最后一张卡；若用户把卡删空了就新建一张「其他」
    return if (parsed.last().keys.isEmpty()) {
        parsed.dropLast(1) + parsed.last().copy(keys = missing)
    } else {
        parsed.dropLast(1) + parsed.last().copy(keys = parsed.last().keys + missing)
    }
}

/**
 * 跨页共享的界面状态。
 *
 * 这里不再保存任何演示数据：所有连接状态、机身信息、曝光参数都实时读自
 * [NikonViewModel]（NikonPtpClient 的真实 PTP/IP 会话），读不到就显示“未上报”。
 */
class DoukState(
    val vm: NikonViewModel,
    val usb: DoukUsbConnector,
    val ble: BleGpsClient,
    val bleRemote: NikonBleRemoteClient
) {

    /** 用户在添加设备页选中的连接方式；真正连接时映射为 PTP 的网络模式。 */
    var connectMode by mutableStateOf(ConnectMode.WIFI_STA)

    /**
     * 连接时按实际网络推断出来的 Wi‑Fi 角色：相机 IP 等于当前网络网关 → 手机连相机热点（AP）；
     * 不等于网关 → 相机加入路由器/手机热点（STA）；推断不出来就是 null。
     *
     * 不能再直接拿 [connectMode] 当展示值：它的默认值是 WIFI_STA，用相机热点连上时
     * 界面会一直写「Wi‑Fi STA」，与实际拓扑不符。
     */
    var detectedWifiRole by mutableStateOf<ConnectMode?>(null)
        private set

    /** 界面用的一句话模式文案；推断不出来时只说「Wi‑Fi」，不猜。 */
    val wifiModeLabel: String
        get() = when (detectedWifiRole) {
            ConnectMode.WIFI_AP -> "Wi‑Fi · 相机热点"
            ConnectMode.WIFI_STA -> "Wi‑Fi · 局域网"
            else -> "Wi‑Fi"
        }

    /** 连接前记录一次真实拓扑；推断失败保持 null，界面就显示「Wi‑Fi」。 */
    fun refreshWifiRole(context: Context, ip: String) {
        detectedWifiRole = detectWifiRole(context.applicationContext, ip)
    }

    private fun detectWifiRole(context: Context, ip: String): ConnectMode? {
        val net = CameraLanProbe.networkForIp(context, ip) ?: return null
        val gateway = CameraLanProbe.gatewayFor(context, net) ?: return null
        return if (gateway == ip) ConnectMode.WIFI_AP else ConnectMode.WIFI_STA
    }

    /** USB PTP 是否已建立会话（由 DoukRoot 从 UsbPtpClient 的 StateFlow 同步进来）。 */
    var usbConnected by mutableStateOf(false)

    /** USB 侧真实读到的机身状态（GetDevicePropValue / GetStorageInfo）。 */
    var usbBattery by mutableStateOf<Int?>(null)
    var usbStorage by mutableStateOf<UsbPtpClient.UsbStorage?>(null)
    var usbIso by mutableStateOf<Int?>(null)

    /** USB 侧枚举到的机身照片。 */
    var usbPhotos by mutableStateOf<List<UsbPtpClient.UsbObject>>(emptyList())
    var usbPhotosLoading by mutableStateOf(false)
    var usbGalleryMessage by mutableStateOf("")

    /** 每保存一张照片自增，图库「应用内」据此重新扫描。 */
    var galleryRefreshTick by mutableStateOf(0)

    // ===== 图库多选的批量操作：按钮画在 Douk 底栏上方，由图库页写入状态 =====
    /** 当前选中的数量；0 = 不在多选态 */
    var gallerySelCount by mutableStateOf(0)
    /** 批量动作类型：delete（应用内删除）/ save（相机内保存到应用相册）/ 空 */
    var gallerySelKind by mutableStateOf("")
    /** 底栏卡片被点了一下就自增，图库页据此执行真正的操作 */
    var galleryBulkTick by mutableStateOf(0)
    var galleryBulkBusy by mutableStateOf(false)

    fun requestGalleryBulk() {
        if (gallerySelCount > 0 && gallerySelKind.isNotBlank()) galleryBulkTick++
    }

    fun clearGallerySelectionState() {
        gallerySelCount = 0
        gallerySelKind = ""
        galleryBulkBusy = false
    }

    /**
     * 局域网 TCP 探测到的相机（端口 15740 可达即视为相机）。
     * 这是比 mDNS 更可靠的发现方式：尼康很多机型不广播 _ptp._tcp。
     */
    var lanFound by mutableStateOf<List<CameraLanProbe.Found>>(emptyList())
    var lanScanning by mutableStateOf(false)
    /** 连接后自动导入保护文件前的询问弹窗 */
    var lockedImportPrompt by mutableStateOf(false)
        private set
    /** 本次连接是否已经问过 / 用户是否允许本次连接继续自动导入；断开后重置。 */
    private var lockedPromptShownForSession = false
    private var lockedImportAllowedForSession = false
    private var lockedProbeJob: Job? = null
    var lockedPromptCount by mutableStateOf(0)
        private set
    var lanScanProgress by mutableStateOf("")

    /** 最近一次连接失败/进行中的原因，直接显示到界面（不再只躺在日志里）。 */
    var connectionStageMirror by mutableStateOf("")
    val connectionStage: String get() = connectionStageMirror

    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    var mode by mutableStateOf(CaptureMode.STILL)
    var previewVisible by mutableStateOf(true)
    var previewFullscreen by mutableStateOf(false)
    var photoCounter by mutableStateOf(0)
    var lastHint by mutableStateOf("")
    /** 参数被锁/未下发时给监看页的一句话反馈（与连接提示分开，避免串台） */
    var lastParamHint by mutableStateOf("")
    /** 手机端取景画质：流畅 / 标准 / 高清，写进 PTP 解码器 */
    var previewQuality by mutableStateOf(runCatching { DoukPrefs.monitorPreviewQuality }.getOrDefault("标准"))
        private set
    /** 视频色调模式：SDR / N-Log / HLG。App 侧记录，用于自动挑还原 LUT 与状态展示。 */
    var movieToneMode by mutableStateOf(runCatching { DoukPrefs.monitorToneMode }.getOrDefault("SDR"))
        private set
    /** 设备页相机实物照片的版本号：设置页换了图就 +1，让设备页重新读文件 */
    var photoVersion by mutableStateOf(0)
    /** 设备页是否显示「添加设备」按钮，由设置页控制 */
    var showAddDeviceButton by mutableStateOf(true)
    /** 设备页蓝牙分支是否显示 GPS 卡片 / 遥控卡片，由设置-蓝牙控制 */
    var showBleGpsCard by mutableStateOf(true)
    var showBleRemoteCard by mutableStateOf(true)
    /** 设备页省电模式；关掉后连接/重连按性能优先跑。 */
    var powerSaveMode by mutableStateOf(DoukPrefs.powerSaveMode)
        private set

    fun updatePowerSaveMode(enabled: Boolean) {
        powerSaveMode = enabled
        DoukPrefs.powerSaveMode = enabled
        applyWifiPowerSave()
        lastHint = if (enabled) {
            "已开启省电模式：空闲心跳 60 秒，Wi‑Fi 锁保持 FULL"
        } else {
            "已关闭省电模式：连接期间使用低延迟 Wi‑Fi，优先保证连相机速度"
        }
    }

    init {
        applyWifiPowerSave()
    }

    // ===== 相机待配对（尼康首次连接只给最小能力集时）=====
    var pairingRequired by mutableStateOf(false)
    var pairingCode by mutableStateOf<String?>(null)
    var pairingBusy by mutableStateOf(false)
    var pairingMessage by mutableStateOf("")
    /** 最近一次连接目标的 IP，配对提交后用它自动重连 */
    var lastTargetIp by mutableStateOf("")
    /** 最近一次真正探测到端口可达的 IP（相机若被 DHCP 改地址，重连优先用这个） */
    var lastHotIp by mutableStateOf("")

    /** 相机实物照片：用户可在设置页替换为自己的机身照。 */
    var heroPhotoUri by mutableStateOf<String?>(null)

    // ===== 真实连接状态 =====
    /** Wi-Fi（PTP/IP）或 USB（裸 PTP）任一通道连通即视为已连接。 */
    val isConnected: Boolean get() = vm.isConnected || usbConnected
    val isConnecting: Boolean get() = vm.isConnecting
    val isPairing: Boolean get() = vm.scanning

    /**
     * 连接时刷新 PTP 空闲心跳与「是否接管相机」。
     *
     * 0.0.143 起不再用 6 秒 GetDeviceInfo 强行阻止相机待机：实测那会让相机屏幕
     * 被反复点亮。心跳固定 15 秒（只要够维持 TCP 会话），相机能不能睡、屏幕亮不亮
     * 完全交随机身自己的节能设置。
     */
    fun applyWifiPowerSave() {
        // 省电模式：空闲心跳 60 秒，Wi‑Fi 锁保持 FULL。
        // 性能模式：心跳缩到 15 秒、会话一开始就拿 LOW_LATENCY 锁，
        // 连相机/重连不用等射频从休眠里醒过来。
        vm.ptpClient.keepAliveIntervalMs = if (powerSaveMode) 60_000L else 15_000L
        vm.ptpClient.setPerformanceMode(!powerSaveMode)
        vm.ptpClient.takeoverHostControl = DoukPrefs.takeoverCamera
    }

    /** mDNS 广播 + 局域网端口探测合并后的真实设备；两者都没有也能手填 IP 直连。 */
    val discovered: List<DiscoveredCamera>
        get() {
            val mdns = vm.discoveredCameras.map {
                DiscoveredCamera(
                    name = it.name.ifBlank { "Nikon 相机" },
                    model = it.name.ifBlank { "Nikon" },
                    mode = connectMode,
                    address = "${it.ip}:${it.port}"
                )
            }
            // 同一台机有时会同时广播「型号名」和一条空名/通用名，界面就变成两台：
            // 一台是刚连的型号，另一台叫「Nikon 相机」。有具体型号时把通用名那条隐藏；
            // 已连接时通用名也不再出现在待连接列表。只有「仅剩通用名」时才保留它兜底。
            fun genericName(n: String): Boolean {
                val t = n.trim().lowercase()
                return t.isBlank() || t == "nikon" || t == "camera" ||
                    t == "nikon camera" || t == "nikon 相机" || t == "尼康相机"
            }
            val namedMdns = mdns.filterNot { genericName(it.name) }
            val genericMdns = mdns.filter { genericName(it.name) }
            val visibleMdns = when {
                namedMdns.isNotEmpty() -> namedMdns
                vm.isConnected -> emptyList()
                else -> genericMdns.take(1)
            }
            val mdnsIps = visibleMdns.map { it.address.substringBefore(":") }.toSet()
            val lan = lanFound
                .filterNot { it.ip in mdnsIps }
                .map { hit ->
                    DiscoveredCamera(
                        name = "相机 ${hit.ip}",
                        model = "${hit.ip.substringBeforeLast('.')}.x 网段 · 端口 15740 可达",
                        mode = connectMode,
                        address = "${hit.ip}:${CameraLanProbe.PTP_PORT}"
                    )
                }
            return visibleMdns + lan
        }

    // ===== 机身上报信息（设备页） =====
    /** USB 通道没有取属性描述，型号取 USB 描述符里的产品名，其余如实显示未上报。 */
    val usbOnly: Boolean get() = usbConnected && !vm.isConnected

    val profile: CameraProfile
        get() = CameraProfile(
            name = when {
                vm.isConnected -> vm.cameraModel.ifBlank { "Nikon 相机" }
                usbConnected -> usb.cameraName.value.ifBlank { "Nikon USB 相机" }
                else -> "未连接"
            },
            model = when {
                vm.isConnected -> vm.cameraModel.ifBlank { "相机未上报型号" }
                usbConnected -> usb.cameraName.value.ifBlank { "Nikon USB 相机" }
                else -> "—"
            },
            lens = if (usbOnly) "USB 未上报"
                else if (vm.isConnected && !vm.bodyStatusLoaded) "读取中…"
                else vm.lensInfo,
            lensFocal = if (usbOnly) "" else vm.lensFocalText,
            batteryPercent = if (usbOnly) (usbBattery ?: -1) else (vm.batteryLevel ?: -1),
            storageFreeMb = if (usbOnly) ((usbStorage?.freeBytes ?: 0L) / (1024L * 1024L)).toInt()
                else ((vm.storageFreeBytes ?: 0L) / (1024L * 1024L)).toInt(),
            storageTotalMb = if (usbOnly) ((usbStorage?.totalBytes ?: 0L) / (1024L * 1024L)).toInt()
                else ((vm.storageTotalBytes ?: 0L) / (1024L * 1024L)).toInt(),
            firmware = if (usbOnly) "USB PTP" else vm.connectionStage.value
        )

    val batteryText: String
        get() = when {
            usbOnly -> usbBattery?.let { "$it%" } ?: "USB 未上报"
            vm.batteryLevel != null -> "${vm.batteryLevel}%"
            vm.isConnected && !vm.bodyStatusLoaded -> "读取中…"
            vm.isConnected -> "相机未上报"
            else -> "未连接"
        }

    val storageText: String
        get() {
            if (usbOnly) {
                val storage = usbStorage ?: return "USB 未上报"
                if (storage.totalBytes <= 0) {
                    return if (storage.freeImages > 0) "剩余 ${storage.freeImages} 张" else "USB 未上报"
                }
                return String.format(
                    java.util.Locale.US, "%.1f GB / %.1f GB",
                    storage.freeBytes / 1024.0 / 1024.0 / 1024.0,
                    storage.totalBytes / 1024.0 / 1024.0 / 1024.0
                )
            }
            val free = vm.storageFreeBytes
            val total = vm.storageTotalBytes
            if (free != null && total != null && total > 0) {
                return String.format(
                    java.util.Locale.US, "%.1f GB / %.1f GB",
                    free / 1024.0 / 1024.0 / 1024.0, total / 1024.0 / 1024.0 / 1024.0
                )
            }
            if (vm.storageFreeImages > 0) return "剩余 ${vm.storageFreeImages} 张"
            if (vm.isConnected && !vm.bodyStatusLoaded) return "读取中…"
            return if (vm.isConnected) "相机未上报" else "未连接"
        }

    /** USB 连上后读电量与存储（后台线程，读不到就保持 null 显示未上报）。 */
    fun refreshUsbBody() {
        if (!usb.ptp.isConnected.value) return
        ioScope.launch {
            val battery = runCatching { usb.ptp.readBatteryLevel() }.getOrNull()
            val storage = runCatching { usb.ptp.readStorage() }.getOrNull()
            val iso = runCatching { usb.ptp.readIso() }.getOrNull()
            withContext(Dispatchers.Main) {
                usbBattery = battery
                usbStorage = storage
                usbIso = iso
            }
        }
    }

    /** USB 通道枚举机身照片（GetObjectHandles + GetObjectInfo）。 */
    fun loadUsbPhotos() {
        if (!usb.ptp.isConnected.value) {
            usbGalleryMessage = "USB 未连接，无法读取机身照片"
            return
        }
        if (usbPhotosLoading) return
        usbPhotosLoading = true
        usbGalleryMessage = "正在读取机身照片列表…"
        ioScope.launch {
            val list = runCatching { usb.ptp.listObjects() }.getOrElse { emptyList() }
            withContext(Dispatchers.Main) {
                usbPhotos = list
                usbPhotosLoading = false
                usbGalleryMessage = if (list.isEmpty()) {
                    "机身没有返回可读照片（相机可能正在写卡或存储卡未插）"
                } else {
                    "共 ${list.size} 张"
                }
            }
        }
    }

    /**
     * USB 通道保存一张机身照片到手机相册（Pictures/连镜）。
     * 走 GetPartialObject 分块，先落临时文件再走 MediaStore，Android 10+ 不需要存储权限。
     */
    fun saveUsbPhoto(context: Context, handle: Int, fileName: String, onDone: (String) -> Unit) {
        ioScope.launch {
            val target = usbPhotos.firstOrNull { it.handle == handle }
            val displayName = fileName.ifBlank { "LJ_$handle.JPG" }
            val result = runCatching {
                val temp = java.io.File(context.cacheDir, "usb_$handle.dat")
                if (!usb.ptp.copyObjectToFile(handle, temp, target?.sizeBytes ?: 0L)) {
                    temp.delete()
                    return@runCatching "下载失败：相机没有返回数据"
                }
                val mime = if (displayName.lowercase().endsWith(".nef")) "image/x-nikon-nef" else "image/jpeg"
                val values = android.content.ContentValues().apply {
                    put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(android.provider.MediaStore.Images.Media.MIME_TYPE, mime)
                    put(android.provider.MediaStore.Images.Media.RELATIVE_PATH, GalleryFileOps.PHONE_FOLDER)
                    put(android.provider.MediaStore.Images.Media.IS_PENDING, 1)
                }
                val uri = context.contentResolver.insert(
                    android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values
                ) ?: return@runCatching "无法写入系统相册"
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    temp.inputStream().use { input -> input.copyTo(out) }
                } ?: return@runCatching "无法写入系统相册"
                values.clear()
                values.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0)
                context.contentResolver.update(uri, values, null, null)
                temp.delete()
                "已保存到 ${GalleryFileOps.PHONE_FOLDER}：$displayName"
            }.getOrElse { "保存失败：${it.message}" }
            withContext(Dispatchers.Main) {
                if (result.startsWith("已保存")) galleryRefreshTick++
                onDone(result)
            }
        }
    }

    /** USB 通道取缩略图（先 0x90C4 大图，失败再 0x100A），返回可显示的位图。 */
    suspend fun usbThumbBitmap(handle: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = usb.ptp.getBigThumbnail(handle) ?: usb.ptp.getThumbnail(handle)
            ?: return@runCatching null
            decodeThumb(bytes)
        }.getOrNull()
    }

    /** Wi‑Fi 通道取缩略图（0x90C4 优先，回落 0x100A）。 */
    suspend fun wifiThumbBitmap(handle: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        runCatching {
            // 省电优先：网格只要小图，先用 0x100A（几十 KB），拿不到才回落 0x90C4 大图；
            // 不再对 200 格逐张拉 1600×1200 大缩略图，避免几百 MB 的 PTP 流量。
            val bytes = vm.ptpClient.readThumbnail(handle)
                ?: vm.ptpClient.readBigThumbnail(handle)
                ?: return@runCatching null
            decodeThumb(bytes)
        }.getOrNull()
    }

    /**
     * Wi‑Fi 通道取机身原图（GetObject 0x1009 全尺寸字节），只用于看图页的「显示原图」。
     * 按最长边 2560 采样解码，避免 45MP 的 NEF/JPG 直接 OOM。
     */
    suspend fun cameraOriginalBitmap(handle: Int): ImageBitmap? = withContext(Dispatchers.IO) {
        runCatching {
            val bytes = vm.ptpClient.downloadCameraPhoto(handle) ?: return@runCatching null
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            var sample = 1
            while (bounds.outWidth / (sample * 2) >= 2560 || bounds.outHeight / (sample * 2) >= 2560) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts) ?: return@runCatching null
            GalleryFileOps.applyExifOrientation(bmp, GalleryFileOps.exifOrientationOf(bytes)).asImageBitmap()
        }.getOrNull()
    }

    /**
     * 看图页的分级预览：相机里的图先拉机身 0x90C4 大预览（约 1600×1200）顶上来，
     * 翻页不用为 45MP 原图干等；失败再回落 0x100A 小缩略图。USB 通道同理。
     */
    suspend fun cameraPreviewBitmap(handle: Int, fromUsb: Boolean): ImageBitmap? {
        if (fromUsb) return usbThumbBitmap(handle)
        return withContext(Dispatchers.IO) {
            runCatching {
                val bytes = vm.ptpClient.readBigThumbnail(handle)
                    ?: vm.ptpClient.readThumbnail(handle)
                    ?: return@runCatching null
                decodeThumb(bytes)
            }.getOrNull()
        }
    }

    /** 监看页校时卡片：读机身时间（格式化后的字符串）。 */
    suspend fun readCameraClock(): String? = vm.readCameraClock()

    /** 接上一条：把手机时间写进机身并读回确认。 */
    suspend fun syncCameraClock(): Boolean = vm.syncCameraClock()

    /** 「保存到」用：按句柄从机身拉完整文件字节（JPG / NEF 原文件，不做解码） */
    suspend fun cameraPhotoBytes(handle: Int): ByteArray? = withContext(Dispatchers.IO) {
        runCatching { vm.ptpClient.downloadCameraPhoto(handle) }.getOrNull()
    }

    /** 「保存到」用：USB 通道把机身文件完整读出来 */
    suspend fun usbPhotoBytes(context: Context, handle: Int): ByteArray? = withContext(Dispatchers.IO) {
        runCatching {
            val temp = java.io.File(context.cacheDir, "douk_save_$handle.dat")
            val size = usbPhotos.firstOrNull { it.handle == handle }?.sizeBytes ?: 0L
            val ok = usb.ptp.copyObjectToFile(handle, temp, size)
            if (!ok) { temp.delete(); return@runCatching null }
            val bytes = temp.readBytes()
            temp.delete()
            bytes
        }.getOrNull()
    }

    private fun decodeThumb(bytes: ByteArray): ImageBitmap? {
        val options = BitmapFactory.Options().apply { inSampleSize = 1 }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: return null
        return GalleryFileOps.applyExifOrientation(bmp, GalleryFileOps.exifOrientationOf(bytes)).asImageBitmap()
    }

    fun formattedStorage(): String = storageText

    // ===== 控制页参数：顺序可调，取值实时来自相机 =====
    /** key 固定，value 由 [valueOf] 实时读取，避免任何写死的假参数。 */
    val cameraParams = mutableStateListOf(
        CameraParam("iso", "ISO 感光度", "", emptyList()),
        CameraParam("shutter", "快门速度", "", emptyList()),
        CameraParam("aperture", "光圈", "", emptyList()),
        CameraParam("ev", "曝光补偿", "", emptyList()),
        CameraParam("expMode", "曝光模式", "", emptyList()),
        CameraParam("metering", "测光模式", "", emptyList()),
        CameraParam("focusMode", "对焦模式", "", emptyList()),
        CameraParam("afAreaMode", "AF 区域模式", "", emptyList()),
        CameraParam("subjectDetection", "拍摄对象侦测", "", emptyList()),
        CameraParam("wb", "白平衡", "", emptyList()),
        CameraParam("drive", "释放模式", "", emptyList()),
        CameraParam("burstCount", "低速连拍张数", "", emptyList()),
        CameraParam("vr", "减震模式", "", emptyList()),
        CameraParam("activeD", "动态 D-Lighting", "", emptyList()),
        CameraParam("imageArea", "图像区域", "", emptyList()),
        CameraParam("imageQuality", "图像品质", "", emptyList()),
        CameraParam("imageSize", "图像尺寸", "", emptyList()),
        CameraParam("rawCompression", "RAW 录制", "", emptyList()),
        CameraParam("movieVr", "减震模式", "", emptyList()),
        CameraParam("movieWb", "白平衡", "", emptyList()),
        CameraParam("movieMetering", "测光模式", "", emptyList()),
        CameraParam("movieShutter", "快门速度", "", emptyList()),
        CameraParam("movieAperture", "光圈", "", emptyList()),
        CameraParam("movieIso", "ISO 感光度", "", emptyList()),
        CameraParam("movieEv", "曝光补偿", "", emptyList()),
        CameraParam("movieFileType", "文件类型", "", emptyList()),
        CameraParam("movieScreenSize", "画面尺寸 / 帧率", "", emptyList()),
        CameraParam("movieQuality", "画质", "", emptyList()),
        CameraParam("movieFocusMode", "对焦模式", "", emptyList()),
        CameraParam("movieAfAreaMode", "AF 区域模式", "", emptyList()),
        CameraParam("movieIsoAuto", "ISO 自动控制", "", emptyList()),
        CameraParam("movieIsoAutoHigh", "ISO 自动上限", "", emptyList()),
        CameraParam("movieMic", "麦克风灵敏度", "", emptyList()),
        CameraParam("movieMicLevel", "录音电平", "", emptyList()),
        CameraParam("movieWindNoise", "风噪消减", "", emptyList()),
        CameraParam("movieFlicker", "闪烁消减", "", emptyList()),
        CameraParam("movieHighFreqFlicker", "高频闪烁消减", "", emptyList()),
        CameraParam("movieAutoDistortion", "自动畸变校正", "", emptyList()),
        CameraParam("movieCrop", "画面裁切", "", emptyList()),
        CameraParam("movieAutoDx", "自动 DX 裁切", "", emptyList()),
        CameraParam("movieTimeCode", "时码", "", emptyList()),
        CameraParam("movieCountUp", "时码计数", "", emptyList()),
        CameraParam("movieDropFrame", "丢帧", "", emptyList())
    )

    // ===== 拍摄 / 视频两套参数顺序与显隐 =====
    // 默认顺序沿用控制页原来的分组顺序：曝光 → 对焦/画质 → 音频/闪烁。
    private val defaultStillParamOrder = listOf(
        "iso", "shutter", "aperture", "ev", "expMode",
        "metering", "focusMode", "afAreaMode", "subjectDetection",
        "wb", "drive", "vr", "activeD",
        "imageArea", "imageQuality", "imageSize", "rawCompression"
    )
    private val defaultVideoParamOrder = listOf(
        "movieShutter", "movieAperture", "movieIso", "movieEv",
        "movieMetering", "movieWb", "movieVr",
        "movieFileType", "movieScreenSize", "movieQuality",
        "movieFocusMode", "movieAfAreaMode",
        "movieIsoAuto", "movieIsoAutoHigh",
        "movieAutoDistortion", "movieCrop", "movieAutoDx",
        "movieMic", "movieMicLevel", "movieWindNoise",
        "movieFlicker", "movieHighFreqFlicker",
        "movieTimeCode", "movieCountUp", "movieDropFrame"
    )

    val stillParamOrder = mutableStateListOf<String>().apply {
        addAll(mergedParamOrder(DoukPrefs.paramOrderStill, defaultStillParamOrder))
    }
    val videoParamOrder = mutableStateListOf<String>().apply {
        addAll(mergedParamOrder(DoukPrefs.paramOrderVideo, defaultVideoParamOrder))
    }
    val hiddenStillParamKeys = mutableStateListOf<String>().apply {
        addAll(restoredHiddenKeys(DoukPrefs.paramHiddenStill, defaultStillParamOrder))
    }
    val hiddenVideoParamKeys = mutableStateListOf<String>().apply {
        addAll(restoredHiddenKeys(DoukPrefs.paramHiddenVideo, defaultVideoParamOrder))
    }

    // ===== 控制页自定义卡片 =====
    // 默认按「曝光 / 对焦 / 画质」拆，用户可以在设置里改名、把功能移到别的卡，
    // 控制页按这里的卡片名称逐张显示。
    private val defaultStillGroups = listOf(
        ParamCardGroup(
            "still_exposure", "曝光",
            listOf("iso", "shutter", "aperture", "ev", "expMode", "metering")
        ),
        ParamCardGroup(
            "still_focus", "对焦",
            listOf("focusMode", "afAreaMode", "subjectDetection")
        ),
        ParamCardGroup(
            "still_image", "画质",
            listOf(
                "wb", "drive", "vr", "activeD",
                "imageArea", "imageQuality", "imageSize", "rawCompression"
            )
        )
    )
    private val defaultVideoGroups = listOf(
        ParamCardGroup(
            "video_exposure", "曝光",
            listOf("movieShutter", "movieAperture", "movieIso", "movieEv", "movieMetering")
        ),
        ParamCardGroup(
            "video_frame", "画面",
            listOf("movieFileType", "movieScreenSize", "movieQuality", "movieWb", "movieVr")
        ),
        ParamCardGroup(
            "video_focus", "对焦",
            listOf("movieFocusMode", "movieAfAreaMode")
        ),
        ParamCardGroup(
            "video_audio", "音频",
            listOf("movieMic", "movieMicLevel", "movieWindNoise")
        ),
        ParamCardGroup(
            "video_extra", "其他",
            listOf(
                "movieIsoAuto", "movieIsoAutoHigh",
                "movieAutoDistortion", "movieCrop", "movieAutoDx",
                "movieFlicker", "movieHighFreqFlicker",
                "movieTimeCode", "movieCountUp", "movieDropFrame"
            )
        )
    )

    val stillParamGroups = mutableStateListOf<ParamCardGroup>().apply {
        addAll(decodeParamGroups(DoukPrefs.paramGroupsStill, defaultStillGroups))
    }
    val videoParamGroups = mutableStateListOf<ParamCardGroup>().apply {
        addAll(decodeParamGroups(DoukPrefs.paramGroupsVideo, defaultVideoGroups))
    }

    fun paramGroupsFor(mode: CaptureMode): List<ParamCardGroup> =
        if (mode == CaptureMode.VIDEO) videoParamGroups.toList() else stillParamGroups.toList()

    fun persistParamGroups(mode: CaptureMode) {
        if (mode == CaptureMode.VIDEO) DoukPrefs.paramGroupsVideo = encodeParamGroups(videoParamGroups)
        else DoukPrefs.paramGroupsStill = encodeParamGroups(stillParamGroups)
    }

    fun renameParamGroup(mode: CaptureMode, id: String, name: String) {
        val list = if (mode == CaptureMode.VIDEO) videoParamGroups else stillParamGroups
        val index = list.indexOfFirst { it.id == id }
        if (index >= 0) list[index] = list[index].copy(name = name.trim().ifBlank { list[index].name })
        persistParamGroups(mode)
    }

    /** 勾选/取消：一个功能只属于一张卡，勾上即从其它卡移除。 */
    fun setParamInGroup(mode: CaptureMode, groupId: String, key: String, checked: Boolean) {
        val list = if (mode == CaptureMode.VIDEO) videoParamGroups else stillParamGroups
        for (i in list.indices) {
            val group = list[i]
            val keys = if (checked) {
                if (group.id == groupId) {
                    if (key in group.keys) group.keys else group.keys + key
                } else group.keys - key
            } else {
                if (group.id == groupId) group.keys - key else group.keys
            }
            if (keys != group.keys) list[i] = group.copy(keys = keys)
        }
        persistParamGroups(mode)
    }

    fun addParamGroup(mode: CaptureMode) {
        val list = if (mode == CaptureMode.VIDEO) videoParamGroups else stillParamGroups
        list.add(ParamCardGroup("custom_${System.currentTimeMillis()}", "新卡片", emptyList()))
        persistParamGroups(mode)
    }

    /** 删除卡片；至少保留一张，被删卡的参数并到第一张，避免功能消失。 */
    fun removeParamGroup(mode: CaptureMode, id: String) {
        val list = if (mode == CaptureMode.VIDEO) videoParamGroups else stillParamGroups
        if (list.size <= 1) return
        val removed = list.firstOrNull { it.id == id } ?: return
        list.remove(removed)
        if (removed.keys.isNotEmpty()) {
            list[0] = list[0].copy(keys = (list[0].keys + removed.keys).distinct())
        }
        persistParamGroups(mode)
    }

    fun paramOrderFor(mode: CaptureMode): MutableList<String> =
        if (mode == CaptureMode.VIDEO) videoParamOrder else stillParamOrder

    /**
     * 相机现在到底是拍照还是视频：机身拨到视频档时，拍照那套参数会被机身停报，
     * 视频那套才有值。按「哪一组参数真的在报」推断，推断不出就沿用界面上手动选的档。
     */
    val detectedVideoMode: Boolean?
        get() {
            if (!vm.isConnected) return null
            // 轮询线程每 3/6 秒会直接探一次视频档独占属性，比等 extraProps 里旧值刷新快得多。
            vm.videoModeProbe?.let { return it }
            fun reporting(v: String?): Boolean =
                v != null && v.isNotBlank() && v != "—" && v != "相机未上报" && v != "读取中…"
            val still = listOf("shutter", "aperture", "iso").count { reporting(valueOf(it)) }
            val movie = listOf("movieShutter", "movieAperture", "movieIso").count { reporting(valueOf(it)) }
            // 视频档独占的属性：只有机身真的拨到视频档时才有值。
            // 拿它做主要判据，避免「拍照档也照样回报 movie 快门/光圈」造成的误判。
            val movieOnly = listOf("movieFileType", "movieScreenSize", "movieQuality", "movieMic")
                .count { reporting(vm.extraProps[it]?.value) }
            return when {
                movieOnly >= 3 -> true
                movie >= 2 && still == 0 -> true
                still >= 2 && movie == 0 && movieOnly == 0 -> false
                else -> null
            }
        }

    /**
     * 用户在本机手动切过一次档之后，界面就以用户的选择为准，机身识别只做提示。
     * 机身在录像档/拍照档之间拨动（detectedVideoMode 变化）时，由界面把 override 清掉重新跟随。
     */
    var modeManualOverride by mutableStateOf(false)
        private set

    fun selectMode(target: CaptureMode) {
        modeManualOverride = true
        if (mode != target) mode = target
    }

    /** 机身识别的档位变了：清掉手动覆盖，再跟随一次，之后仍允许用户自由切换 */
    fun followDetectedMode(detected: Boolean) {
        modeManualOverride = false
        val target = if (detected) CaptureMode.VIDEO else CaptureMode.STILL
        if (mode != target) mode = target
    }

    /** 界面显示用：手动选过就听手动，没选过才跟相机实际状态 */
    val effectiveMode: CaptureMode
        get() = if (!modeManualOverride) {
            when (detectedVideoMode) {
                true -> CaptureMode.VIDEO
                false -> CaptureMode.STILL
                null -> mode
            }
        } else {
            mode
        }

    fun isParamHidden(key: String): Boolean =
        key.startsWith("movie") && key in hiddenVideoParamKeys ||
            !key.startsWith("movie") && key in hiddenStillParamKeys

    fun setParamVisible(key: String, visible: Boolean) {
        if (key.startsWith("movie")) {
            if (visible) hiddenVideoParamKeys.remove(key) else if (key !in hiddenVideoParamKeys) hiddenVideoParamKeys.add(key)
            DoukPrefs.paramHiddenVideo = hiddenVideoParamKeys.joinToString(",")
        } else {
            if (visible) hiddenStillParamKeys.remove(key) else if (key !in hiddenStillParamKeys) hiddenStillParamKeys.add(key)
            DoukPrefs.paramHiddenStill = hiddenStillParamKeys.joinToString(",")
        }
    }

    fun persistParamOrder(mode: CaptureMode) {
        if (mode == CaptureMode.VIDEO) DoukPrefs.paramOrderVideo = videoParamOrder.joinToString(",")
        else DoukPrefs.paramOrderStill = stillParamOrder.joinToString(",")
    }

    /**
     * 控制页真正要显示的 key：按用户顺序排，去掉被关掉的项，
     * 视频只保留相机上报了的项，拍摄的画质类也只留真实可用的项。
     */
    fun orderedParamKeys(mode: CaptureMode): List<String> {
        val order = paramOrderFor(mode)
        return order.filterNot { isParamHidden(it) }.filter { key ->
            if (mode == CaptureMode.VIDEO) {
                val raw = vm.extraProps[key]?.value
                raw != null && raw != "相机未上报" && raw != "—"
            } else {
                when (key) {
                    "subjectDetection" -> valueOf(key) != "相机未上报" && optionsOf(key).isNotEmpty()
                    "imageArea", "imageQuality", "imageSize", "rawCompression" ->
                        valueOf(key) != "相机未上报" && valueOf(key) != "—"
                    else -> true
                }
            }
        }
    }

    /** 视频模式只显示相机真正上报了的项，避免满屏「相机未上报」的假入口。 */
    fun videoParamKeys(): List<String> = listOf(
        "movieFileType", "movieScreenSize", "movieQuality",
        "movieShutter", "movieAperture", "movieIso", "movieEv",
        "movieMetering", "movieWb", "movieVr",
        "movieFocusMode", "movieAfAreaMode",
        "movieIsoAuto", "movieIsoAutoHigh",
        "movieMic", "movieMicLevel", "movieWindNoise",
        "movieFlicker", "movieHighFreqFlicker",
        "movieAutoDistortion", "movieCrop", "movieAutoDx",
        "movieTimeCode", "movieCountUp", "movieDropFrame"
    ).filter { key ->
        val v = vm.extraProps[key]?.value
        v != null && v != "相机未上报" && v != "—"
    }

    fun valueOf(key: String): String {
        // 取景画质和视频色调都是 App 侧设置，不依赖机身连接
        if (key == "movieToneMode") return movieToneMode
        if (key == "previewQuality") return previewQuality
        // 没连相机就不给档位假数据，统一显示占位符
        if (!isConnected) return "—"
        return when (key) {
        "iso" -> if (usbOnly) (usbIso?.let { "ISO $it" } ?: "USB 未上报") else {
            // 自动 ISO 时把机身实际用的感光度一起写出来：AUTO ISO 400
            val v = vm.iso
            if (vm.isoAutoActive) {
                val num = v.removePrefix("ISO").trim()
                if (num.isNotEmpty() && num.all { it.isDigit() }) "AUTO ISO $num" else "AUTO ISO"
            } else v
        }
        "shutter" -> vm.shutterSpeed
        "aperture" -> vm.aperture
        "ev" -> vm.exposureComp
        "expMode" -> vm.exposureModeLabel
        "metering" -> vm.meteringMode
        "focusMode" -> vm.focusModeLabel
        "afAreaMode" -> vm.afAreaMode
        "subjectDetection" -> vm.subjectDetection
        "wb" -> vm.whiteBalance
        "drive" -> {
            // 只有低速连拍 CL 的张数可以调，才把张数并进同一行显示：低速连拍 CL ｜ 5 张
            val base = vm.driveMode
            if ((base.contains("低速连拍") || base.contains("CL")) && vm.burstCountOptions.isNotEmpty()) {
                "$base ｜ ${vm.burstCount}"
            } else base
        }
        "burstCount" -> vm.burstCount
        "vr" -> vm.extraValue("vr")
        "activeD" -> vm.extraValue("activeD")
        "imageArea" -> vm.extraValue("imageArea")
        "imageQuality" -> vm.extraValue("imageQuality")
        "imageSize" -> vm.imageSizeLabel
        "rawCompression" -> vm.extraValue("rawCompression")
        "movieVr" -> vm.extraValue("movieVr")
        "movieWb" -> vm.extraValue("movieWb")
        "movieMetering" -> vm.extraValue("movieMetering")
        "movieShutter" -> vm.extraValue("movieShutter")
        "movieAperture" -> vm.extraValue("movieAperture")
        "movieIso" -> vm.extraValue("movieIso")
        "movieEv" -> vm.extraValue("movieEv")
        "isoAuto" -> vm.extraValue("isoAuto")
        "isoAutoHigh" -> vm.extraValue("isoAutoHigh")
        "movieFileType", "movieScreenSize", "movieQuality", "movieFocusMode",
        "movieAfAreaMode", "movieIsoAuto", "movieIsoAutoHigh", "movieMic",
        "movieMicLevel", "movieWindNoise", "movieFlicker", "movieHighFreqFlicker",
        "movieAutoDistortion", "movieCrop", "movieAutoDx", "movieTimeCode",
        "movieCountUp", "movieDropFrame" -> vm.extraValue(key)
        else -> ""
        }
    }

    fun optionsOf(key: String): List<String> = when (key) {
        "movieToneMode" -> listOf("SDR", "N-Log", "HLG")
        "previewQuality" -> listOf("流畅", "标准", "高清")
        "iso" -> vm.availableIsos
        "shutter" -> vm.availableShutterSpeeds
        "aperture" -> vm.availableApertures
        "ev" -> vm.exposureCompOptions.map { it.label }
        "expMode" -> vm.exposureModeOptions.map { it.label }
        "metering" -> vm.meteringOptions.map { it.label }
        "focusMode" -> vm.focusModeOptions.map { it.label }
        "afAreaMode" -> vm.afAreaModeOptions.map { it.label }
        "subjectDetection" -> vm.subjectDetectionOptions.map { it.label }
        "wb" -> vm.whiteBalanceOptions.map { it.label }
        "drive" -> vm.driveModeOptions.map { it.label }.let { labels ->
            // 有些机型同时上报「连拍」和 CL/CH 分档；有分档时隐藏笼统的「连拍」，
            // 只保留相机真正支持的具体档位，避免看起来像多出一个不存在的选项。
            if (labels.any { it.contains("低速连拍") || it.contains("高速连拍") }) {
                labels.filterNot { it == "连拍" }
            } else labels
        }
        "burstCount" -> vm.burstCountOptions.map { it.label }
        "vr" -> vm.extraOptions("vr")
        "activeD" -> vm.extraOptions("activeD")
        "imageArea" -> vm.extraOptions("imageArea")
        "imageQuality" -> vm.extraOptions("imageQuality")
        "imageSize" -> vm.imageSizeOptions.map { it.label }
        "rawCompression" -> vm.extraOptions("rawCompression")
        "movieVr" -> vm.extraOptions("movieVr")
        "movieWb" -> vm.extraOptions("movieWb")
        "movieMetering" -> vm.extraOptions("movieMetering")
        "movieShutter" -> vm.extraOptions("movieShutter")
        "movieAperture" -> vm.extraOptions("movieAperture")
        "movieIso" -> vm.extraOptions("movieIso")
        "movieEv" -> vm.extraOptions("movieEv")
        "isoAuto" -> vm.extraOptions("isoAuto")
        "isoAutoHigh" -> vm.extraOptions("isoAutoHigh")
        "movieFileType", "movieScreenSize", "movieQuality", "movieFocusMode",
        "movieAfAreaMode", "movieIsoAuto", "movieIsoAutoHigh", "movieMic",
        "movieMicLevel", "movieWindNoise", "movieFlicker", "movieHighFreqFlicker",
        "movieAutoDistortion", "movieCrop", "movieAutoDx", "movieTimeCode",
        "movieCountUp", "movieDropFrame" -> vm.extraOptions(key)
        else -> emptyList()
    }

    /** 机身不支持、只在列表里灰显占位的档位（目前只有释放模式的 C15/C30/C60/C120）。 */
    fun disabledOptionsOf(key: String): Set<String> = when (key) {
        "drive" -> vm.driveModeOptions.filterNot { it.enabled }.map { it.label }.toSet()
        else -> emptySet()
    }

    fun setParam(key: String, value: String) {
        paramLockReason(key)?.let { reason ->
            lastParamHint = "$value 未下发：$reason"
            lastHint = lastParamHint
            return
        }
        lastParamHint = ""
        when (key) {
            "movieToneMode" -> applyMovieToneMode(value)
            "previewQuality" -> applyPreviewQuality(value)
            "iso" -> vm.setIso(value)
            "shutter" -> vm.setShutterSpeed(value)
            "aperture" -> vm.setAperture(value)
            "ev" -> vm.exposureCompOptions.firstOrNull { it.label == value }?.let { vm.applyExposureComp(it) }
            "expMode" -> vm.exposureModeOptions.firstOrNull { it.label == value }?.let { vm.applyExposureMode(it) }
            "metering" -> vm.meteringOptions.firstOrNull { it.label == value }?.let { vm.applyMeteringMode(it) }
            "focusMode" -> vm.focusModeOptions.firstOrNull { it.label == value }?.let { vm.applyFocusMode(it) }
            "afAreaMode" -> vm.afAreaModeOptions.firstOrNull { it.label == value }?.let { vm.applyAfAreaMode(it) }
            "subjectDetection" -> vm.subjectDetectionOptions.firstOrNull { it.label == value }?.let { vm.applySubjectDetection(it) }
            "wb" -> vm.whiteBalanceOptions.firstOrNull { it.label == value }?.let { vm.applyWhiteBalance(it) }
            "drive" -> vm.driveModeOptions.firstOrNull { it.label == value }?.let { vm.applyDriveMode(it) }
            "burstCount" -> vm.burstCountOptions.firstOrNull { it.label == value }?.let { vm.applyBurstCount(it) }
            "vr" -> vm.extraProps["vr"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("vr", it) }
            "activeD" -> vm.extraProps["activeD"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("activeD", it) }
            "imageArea" -> vm.extraProps["imageArea"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("imageArea", it) }
            "imageQuality" -> vm.extraProps["imageQuality"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("imageQuality", it) }
            "imageSize" -> vm.imageSizeOptions.firstOrNull { it.label == value }?.let { vm.applyImageSize(it) }
            "rawCompression" -> vm.extraProps["rawCompression"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("rawCompression", it) }
            "movieVr" -> vm.extraProps["movieVr"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("movieVr", it) }
            "movieWb" -> vm.extraProps["movieWb"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("movieWb", it) }
            "movieMetering" -> vm.extraProps["movieMetering"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("movieMetering", it) }
            "movieShutter" -> vm.extraProps["movieShutter"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("movieShutter", it) }
            "movieAperture" -> vm.extraProps["movieAperture"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("movieAperture", it) }
            "movieIso" -> vm.extraProps["movieIso"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("movieIso", it) }
            "movieEv" -> vm.extraProps["movieEv"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("movieEv", it) }
            "isoAuto" -> vm.extraProps["isoAuto"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("isoAuto", it) }
            "isoAutoHigh" -> vm.extraProps["isoAutoHigh"]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra("isoAutoHigh", it) }
            "movieFileType", "movieScreenSize", "movieQuality", "movieFocusMode",
            "movieAfAreaMode", "movieIsoAuto", "movieIsoAutoHigh", "movieMic",
            "movieMicLevel", "movieWindNoise", "movieFlicker", "movieHighFreqFlicker",
            "movieAutoDistortion", "movieCrop", "movieAutoDx", "movieTimeCode",
            "movieCountUp", "movieDropFrame" ->
                vm.extraProps[key]?.options?.firstOrNull { it.label == value }?.let { vm.applyExtra(key, it) }
            else -> lastHint = "$key 由机身菜单控制，PTP 未公开写入通道"
        }
    }

    /** 启动时把监看偏好送进解码器；换画质立刻生效，下一帧起按新档位解码 */
    fun reloadMonitorPrefs() {
        previewQuality = DoukPrefs.monitorPreviewQuality
        movieToneMode = DoukPrefs.monitorToneMode
        LiveViewQuality.level = when (previewQuality) {
            "流畅" -> LiveViewQuality.FLUENT
            "高清" -> LiveViewQuality.HD
            else -> LiveViewQuality.STANDARD
        }
    }

    /** 画质卡片里直接选档；不再只能点一次循环一档。 */
    fun applyPreviewQuality(value: String) {
        val valid = value.takeIf { it in listOf("流畅", "标准", "高清") } ?: return
        previewQuality = valid
        DoukPrefs.monitorPreviewQuality = valid
        reloadMonitorPrefs()
        lastHint = "预览画质已切到 $valid"
    }

    /** 视频色调模式只在 App 内生效：选 N-Log / HLG 后自动套对应还原 LUT。 */
    fun applyMovieToneMode(value: String) {
        val valid = value.takeIf { it in listOf("SDR", "N-Log", "HLG") } ?: return
        movieToneMode = valid
        DoukPrefs.monitorToneMode = valid
        lastHint = "视频色调模式：$valid"
    }

    /** 在「监看工具」里循环切换取景画质：流畅 → 标准 → 高清 */
    fun cyclePreviewQuality() {
        val next = when (previewQuality) {
            "流畅" -> "标准"
            "标准" -> "高清"
            else -> "流畅"
        }
        previewQuality = next
        DoukPrefs.monitorPreviewQuality = next
        reloadMonitorPrefs()
        lastHint = "预览画质已切到 $next"
    }

    /**
     * 这一项现在能不能真的写进相机；能写返回 null，不能写返回一句人话原因。
     * 依据是 GetDevicePropDesc 的 writable 位 + 档位数 + 曝光模式码，不是猜的：
     * 相机在 AUTO / 场景档会把快门、光圈锁成「单值、只读」，此时下发只会被 0x200F 拒。
     */
    fun paramLockReason(key: String): String? {
        // 取景画质和视频色调只改 App 自己，不可能被机身锁住
        if (key == "previewQuality" || key == "movieToneMode") return null
        // 没连相机时谈不上「不可写」，不挂锁标；否则满屏都是灰行
        if (!isConnected) return null
        return when (key) {
            "shutter" -> when {
                usbOnly -> "USB 通道未开放快门写入"
                vm.autoExposureLocked -> "机身在自动／场景档，快门由相机决定；把机顶拨盘转到 M 或 S 再试"
                vm.availableShutterSpeeds.size <= 1 -> "相机只上报 1 个快门档位，无法远程改"
                else -> null
            }
            "aperture" -> when {
                usbOnly -> "USB 通道未开放光圈写入"
                vm.autoExposureLocked -> "机身在自动／场景档，光圈由相机决定；把机顶拨盘转到 M 或 A 再试"
                vm.availableApertures.size <= 1 -> "镜头当前只上报 1 个光圈档位"
                else -> null
            }
            "iso" -> when {
                usbOnly -> null
                vm.availableIsos.size <= 1 -> "相机只上报 1 个 ISO 档位"
                else -> null
            }
            "ev" -> if (vm.exposureCompOptions.isEmpty()) "相机未上报曝光补偿档位" else null
            "expMode" -> if (vm.exposureModeOptions.isEmpty()) "相机未上报曝光模式档位" else null
            "metering" -> if (vm.meteringOptions.isEmpty()) "相机未上报测光模式档位" else null
            "focusMode" -> when {
                vm.focusModeOptions.isEmpty() -> "相机未上报对焦模式档位"
                else -> null
            }
            "afAreaMode" -> when {
                vm.afAreaModeOptions.isEmpty() -> "本机 PTP 没有开放 AF 区域模式档位，只能在机身上调"
                else -> null
            }
            "subjectDetection" -> when {
                vm.subjectDetectionOptions.isEmpty() -> "本机 PTP 没有开放拍摄对象侦测档位，只能在机身上调"
                else -> null
            }
            "wb" -> if (vm.whiteBalanceOptions.isEmpty()) "相机未上报白平衡档位" else null
            "drive" -> if (vm.driveModeOptions.isEmpty()) "相机未上报释放模式档位" else null
            "burstCount" -> when {
                vm.burstCountOptions.isEmpty() -> "相机未上报连拍张数范围"
                !vm.driveMode.contains("低速") -> "只有低速连拍 CL 档才能设连拍张数"
                else -> null
            }
            "imageSize" -> if (vm.imageSizeOptions.isEmpty()) "相机未上报图像尺寸档位" else null
            "vr", "activeD", "imageArea", "imageQuality", "rawCompression", "movieVr", "movieWb", "movieMetering",
            "movieShutter", "movieAperture", "movieIso", "movieEv",
            "movieFileType", "movieScreenSize", "movieQuality", "movieFocusMode",
            "movieAfAreaMode", "movieIsoAuto", "movieIsoAutoHigh", "movieMic",
            "movieMicLevel", "movieWindNoise", "movieFlicker", "movieHighFreqFlicker",
            "movieAutoDistortion", "movieCrop", "movieAutoDx", "movieTimeCode",
            "movieCountUp", "movieDropFrame" -> when {
                vm.extraOptions(key).isEmpty() -> "相机未上报这一项的可选档位，暂时只能在机身上调"
                else -> null
            }
            else -> null
        }
    }

    /** 曝光区顶部那条提示：机身接管曝光时告诉用户拨到哪一档，其它情况返回 null */
    val exposureLockHint: String?
        get() = when {
            !isConnected -> null
            usbOnly -> null
            vm.autoExposureLocked ->
                "机身当前不在 M/A/S/P 档，快门与光圈由相机决定（只上报 1 个值）。把机顶模式拨盘转到 M 或 S，回控制页下拉刷新即可远程调。"
            vm.availableShutterSpeeds.size <= 1 && vm.availableApertures.size <= 1 ->
                "相机只上报了 1 个快门/光圈值（机身多半在自动档），远程改可能不生效；把机顶拨盘转到 M/A/S 再试。"
            else -> null
        }

    // ===== 真实连接动作 =====

    /** 应用是否已接管机身（更多菜单里的开关状态） */
    var hostControlTaken by mutableStateOf(false)
        private set

    /** 「版权与 IPTC」独立设置页开关 */
    var showCopyrightSheet by mutableStateOf(false)

    /** 更多菜单开关：开=接管机身，关=把控制权还给机身后按键恢复正常 */
    fun setHostControl(on: Boolean) {
        hostControlTaken = on
        vm.setHostControl(on)
        DoukLog.i("Ptp", "HOST_CONTROL_SWITCH", "on" to on)
    }

    /**
     * 监看里的「接管相机」开关：开=进控制模式（相机屏幕会让给 App），
     * 关=只取景、相机屏幕照常显示。取景中切换会重启一次取景让新方案生效。
     */
    fun setTakeoverCamera(on: Boolean) {
        DoukPrefs.takeoverCamera = on
        vm.setTakeoverCamera(on)
        hostControlTaken = on
        DoukLog.i("Ptp", "TAKEOVER_SWITCH", "on" to on)
    }

    /**
     * 启动时把「接管相机」按钮的亮起状态对齐到持久化值：
     * 取景方案本身一直读 pref，但 Compose 里的 hostControlTaken 初始是 false，
     * 不对齐的话会出现「实际已接管、按钮却没亮」的错觉，点一下反而又打开一次。
     */
    fun syncTakeoverFromPref() {
        hostControlTaken = DoukPrefs.takeoverCamera
    }

    /**
     * 后台自动连接：未连接时静默探测「连接过的设备」，设置里打开
     * 「自动连接已连接过的设备」就自动连上。
     *
     * 两个触发源：
     * 1. Wi-Fi 网络可用/能力变化时立即唤醒（手机刚连上相机热点就能连，不用等 30 秒）；
     * 2. 30 秒兜底轮询，防止相机比手机 Wi-Fi 晚开机、或热点没触发 NetworkCallback。
     *
     * 探测只扫端口，不往「搜索到的设备」列表里塞东西。
     */
    /** 未连接时的后台探测周期：5 秒一轮，够快又不至于让相机机和手机都一直醒着 */
    private val deviceWatchdogMs = 5_000L
    private var autoConnectJob: Job? = null
    /** 没连任何设备时的后台短扫：几秒一次，让「搜索到的设备」列表自己刷出来 */
    private var deviceWatchdogJob: Job? = null
    private var autoReconnectObserver: Job? = null
    /** 连上相机后按设置预加载机身图库第一屏；避免用户打开图库时空白等待 */
    private var galleryPreloadObserver: Job? = null
    private var bluetoothReadyObserver: Job? = null
    private var lockedWatchObserver: Job? = null
    /** 自动回传落盘后刷新图库，照片不用退出页面才出现 */
    private var autoSaveGalleryObserver: Job? = null
    private val autoConnectSignal = Channel<Unit>(Channel.CONFLATED)
    private var autoNetworkCallback: ConnectivityManager.NetworkCallback? = null
    private var autoNetworkManager: ConnectivityManager? = null
    private var lastNetworkSignalAt = 0L
    /** 上一次自动连接尝试时间：失败后按设置间隔再试，避免界面反复横跳。 */
    private var lastAutoConnectAttemptAt = 0L
    /** 用户主动断开后暂停自动探测，重新点连接时恢复，避免「刚断开又被自动连上」 */
    private var autoConnectPaused = false
    /**
     * STA 手动连接失败后的定向重连：相机加入路由器/手机热点后，15740 可能要十几秒才开，
     * 连点几次反而把机身唯一的会话槽占满。这里由一次点击接管最多 ~45 秒，
     * 按固定节拍重试，并避免和后台自动扫描重复握手。
     */
    private var staRecoveryJob: Job? = null

    fun startAutoConnectLoop(context: Context) {
        if (autoConnectJob != null) return
        registerAutoConnectNetwork(context)
        autoConnectJob = ioScope.launch {
            var failStreak = 0
            while (isActive) {
                // 开关关着就只低频看一眼开关状态，不扫描、不碰 PTP；用户一打开最多 4 秒内开始连。
                if (!DoukPrefs.autoConnectKnown) {
                    failStreak = 0
                    delay(4_000)
                    continue
                }
                // 刚掉线先快速补连一次（4 秒），但连续失败必须退避：
                // 机身 15740 只有一个会话槽，前一轮的槽还没回收完就再握手，
                // 只会得到 InitFail 1，而且越试越久。前两次 4 秒，之后 10 秒、20 秒。
                val retryMs = when {
                    failStreak <= 2 -> 4_000L
                    failStreak <= 4 -> 10_000L
                    else -> 20_000L
                }
                val wait = if (failStreak == 0) 1_500L else retryMs
                withTimeoutOrNull(wait) { autoConnectSignal.receive() }
                try {
                    autoConnectOnce(
                        context,
                        // 快速重试阶段不要再被 20/30 秒冷却挡住，否则「每几秒搜一次」只是空话。
                        minGapMs = if (failStreak == 0) 0L else retryMs
                    )
                } catch (e: Exception) {
                    DoukLog.w("Scan", "AUTO_LOOP_ERROR", "error" to (e.message ?: "unknown"))
                }
                failStreak = if (isConnected) 0 else (failStreak + 1).coerceAtMost(10)
            }
        }
        // 真掉线时不要等满 30 秒：会话从「已连接」变「未连接」，1.5 秒后立刻补连一次。
        // 只监听 false 沿，避免连接失败时自己触发自己形成死循环。
        autoReconnectObserver = ioScope.launch(Dispatchers.Main) {
            var wasConnected = isConnected
            snapshotFlow { isConnected }.collect { connected ->
                if (wasConnected && !connected && DoukPrefs.autoConnectKnown && !autoConnectPaused &&
                    !vm.ptpClient.hasConnection
                ) {
                    delay(1_500)
                    autoConnectSignal.trySend(Unit)
                }
                wasConnected = connected
            }
        }
        // 没有连接任何设备时，后台每 5 秒自己探一次（网关 + 历史 IP + 尼康默认地址），
        // 相机一开机就能在「搜索到的设备」里出现，不用手点搜索。
        // 已经连上（Wi‑Fi / USB / PTP 会话在）、正在连、蓝牙已就绪时一律跳过，避免多路互抢。
        deviceWatchdogJob = ioScope.launch {
            while (isActive) {
                delay(deviceWatchdogMs)
                if (isConnected || isConnecting || vm.ptpClient.hasConnection || usbConnected) continue
                if (ble.phase.value == com.lutcamera.lutcamerapro.network.nikon.ble.BleGpsClient.Phase.READY) continue
                if (lanScanning) continue
                if (connectMode == ConnectMode.BLUETOOTH) {
                    // 蓝牙模式：只是把扫描轮起来（READY/CONNECTING 时 startScan 自己会忽略）
                    if (ble.phase.value == com.lutcamera.lutcamerapro.network.nikon.ble.BleGpsClient.Phase.IDLE) {
                        withContext(Dispatchers.Main) { ble.startScan() }
                    }
                    continue
                }
                if (connectMode == ConnectMode.USB_PTP) continue
                val known = DoukPrefs.knownDevices()
                // 开关关掉时不做后台短扫：手动打开设备页点「搜索」仍然正常扫，
                // 但没必要每隔 5 秒把 Wi‑Fi 模块和相机都叫醒。
                if (!DoukPrefs.autoConnectKnown) continue                // 【写死 IP】AP 模式（手机连着相机热点）下跳过端口扫描，直接用写死的 192.168.1.1：
                // 网段判断是非侵入的（只读本机网卡地址，不碰 TCP 15740）。
                if (CameraLanProbe.localIpForSubnet(NikonPtpClient.DEFAULT_NIKON_AP_IP) != null) {
                    if (autoConnectPaused) continue
                    val nowMs = System.currentTimeMillis()
                    if (nowMs - lastAutoConnectAttemptAt < DoukPrefs.autoReconnectSeconds * 1000L) continue
                    lastAutoConnectAttemptAt = nowMs
                    DoukLog.i("Scan", "WATCHDOG_AP_FIXED", "ip" to NikonPtpClient.DEFAULT_NIKON_AP_IP)
                    withContext(Dispatchers.Main) { connectSafely(context, NikonPtpClient.DEFAULT_NIKON_AP_IP, skipPreflight = true) }
                    continue
                }
                val hits = runCatching {
                    CameraLanProbe.scan(
                        context = context.applicationContext,
                        timeoutMs = 320,
                        preferred = CameraLanProbe.priorityTargets(context, known.map { it.ip })
                    )
                }.getOrNull() ?: emptyList()
                withContext(Dispatchers.Main) {
                    if (hits.isNotEmpty() && hits.map { it.ip } != lanFound.map { it.ip }) lanFound = hits
                    if (hits.isEmpty() && lanFound.isNotEmpty()) lanFound = emptyList()
                }
                // 历史设备重新出现就顺手连上；用户刚手动断开（autoConnectPaused）时只列出来不连
                if (autoConnectPaused) continue
                // 自动匹配：历史 IP 优先，没有历史记录时直接连扫描到的第一台相机。
                val hit = hits.firstOrNull { h -> known.any { it.ip == h.ip } }
                    ?: hits.firstOrNull()
                    ?: continue
                val nowMs = System.currentTimeMillis()
                // 看门狗只在失败超过三次后的长间隔阶段接手；快速重试阶段由 autoConnectOnce 控制，
                // 否则看门狗 20 秒冷却会把「每 4 秒重试」直接挡掉。
                if (nowMs - lastAutoConnectAttemptAt < DoukPrefs.autoReconnectSeconds * 1000L) continue
                lastAutoConnectAttemptAt = nowMs
                DoukLog.i("Scan", "WATCHDOG_CONNECT", "ip" to hit.ip, "via" to hit.iface)
                withContext(Dispatchers.Main) { connectSafely(context, hit.ip, skipPreflight = true) }
            }
        }
        // 自动回传/保护文件导入落盘后让图库立刻重扫，不用退出再进来才看到新照片
        autoSaveGalleryObserver = ioScope.launch(Dispatchers.Main) {
            var last = vm.photosSaved
            snapshotFlow { vm.photosSaved }.collect { count ->
                if (count != last) {
                    last = count
                    galleryRefreshTick++
                }
            }
        }
        // 连接成功上升沿：后台预读一批机身照片，打开图库时直接有最新那几张
        galleryPreloadObserver = ioScope.launch(Dispatchers.Main) {
            var wasConnected = isConnected
            snapshotFlow { isConnected }.collect { connected ->
                // 一路连上就停另一路的搜索：Wi-Fi/USB 会话期间不再扫蓝牙，反过来蓝牙已连也不再扫 STA
                ble.setWifiSessionActive(connected)
                if (connected) {
                    // 成功连上后清掉自动连接冷却，短时间掉线可以立刻重试，而不是干等 30 秒。
                    lastAutoConnectAttemptAt = 0L
                    cancelStaRecovery()
                    ble.stopScan()
                    lanScanning = false
                    // 之前探端口失败留下的「连接失败」提示不能一直挂着：
                    // STA 下相机重新入网后端口晚几秒才开，App 稍后自动连上了，界面却还写着失败。
                    if (!wasConnected) {
                        val stale = lastHint.startsWith("连接失败") || lastHint.startsWith("暂时没连上") ||
                            lastHint.startsWith("还没连上") || lastHint.startsWith("STA 已连上 Wi-Fi") ||
                            lastHint.startsWith("已连到相机端口")
                        if (stale) {
                            val name = vm.cameraModel.takeIf { it.isNotBlank() && it != "相机未上报" } ?: "相机"
                            lastHint = "已连接：$name"
                        }
                        // 刚连上的头一轮属性读取常撞在机身忙（大量「相机未上报」），
                        // 等 2 秒再补一轮，把没读到的项填上。
                        ioScope.launch {
                            delay(2_000)
                            if (isConnected) {
                                vm.refreshCameraParams(silent = true)
                                vm.refreshBodyStatus()
                            }
                        }
                    }
                }
                if (connected && !wasConnected) {
                    lockedPromptShownForSession = false
                    lockedImportAllowedForSession = !DoukPrefs.lockedAskBeforeImport
                    lockedPromptCount = 0
                }
                if (!connected) {
                    lockedImportPrompt = false
                    lockedPromptShownForSession = false
                    lockedImportAllowedForSession = false
                    lockedProbeJob?.cancel()
                    lockedProbeJob = null
                }
                if (connected && !wasConnected && DoukPrefs.lockedOnly && DoukPrefs.lockedAutoImport) {
                    // 「仅连接后新增」需要连接瞬间的保护文件句柄做分界；普通模式不做这次枚举
                    if (DoukPrefs.lockedNewOnly) vm.snapshotLockedBaseline()
                    if (DoukPrefs.lockedAskBeforeImport) probeLockedImportForPrompt()
                    else vm.importLockedPhotos(onlyAfterConnect = DoukPrefs.lockedNewOnly)
                }
                wasConnected = connected
            }
        }
        // 「仅连接后新增」只在连接瞬间扫一次会漏掉“拍完再在机身加保护”的情况：
        // 连着相机时低频巡检，发现新的锁定句柄就导入（带去重，避免重复下载）。
        // 取样间隔压到几秒：用户在机身上给照片加锁后，不打开设置页也能很快自动下载。
        // 取景期间不抢 PTP 通道（进存储枚举会打断实时取景），退出取景后下一轮立刻补扫。
        lockedWatchObserver = ioScope.launch(Dispatchers.Main) {
            snapshotFlow { isConnected }.collect { connected ->
                if (!connected) return@collect
                var lastScanAt = 0L
                var round = 0
                while (isActive && isConnected && DoukPrefs.lockedOnly && DoukPrefs.lockedAutoImport) {
                    // 取景中让路更久一点：实时取景本身就在占 PTP 通道，
                    // 巡检没必要每 2 秒醒一次去确认「有没有新锁定文件」。
                    delay(if (vm.ptpClient.isLiveViewActive.value) 5_000 else 3_000)
                    if (!isConnected) break
                    if (vm.isImportingLocked) continue
                    // 实时取景时让路，避免每次巡检都把取景打断
                    if (vm.ptpClient.isLiveViewActive.value) continue
                    val interval = if (DoukPrefs.lockedNewOnly) 6_000L else 8_000L
                    val now = android.os.SystemClock.elapsedRealtime()
                    if (lastScanAt != 0L && now - lastScanAt < interval) continue
                    lastScanAt = now
                    round++
                    if (DoukPrefs.lockedAskBeforeImport && !lockedImportAllowedForSession) {
                        // 还没允许本次连接导入：没有弹过问询就先统计一次，真的有待导入文件才弹；
                        // 用户点了取消就整段连接都安静，重连再问。
                        if (!lockedPromptShownForSession && !lockedImportPrompt) probeLockedImportForPrompt()
                        continue
                    }
                    // 平时只看最新 40 个（覆盖“刚拍完才在机身上加锁”）；
                    // 每 6 轮补一次全量，捞得到在回放里给老照片补锁的情况。
                    val fullSweep = round % 6 == 0
                    vm.importLockedPhotos(
                        onlyAfterConnect = DoukPrefs.lockedNewOnly,
                        scanCount = if (fullSweep) 4000 else 40,
                        dedupeHandled = true,
                        quiet = !fullSweep
                    )
                }
            }
        }
        bluetoothReadyObserver = ioScope.launch(Dispatchers.Main) {
            snapshotFlow { ble.phase.value }.collect { phase ->
                if (phase == com.lutcamera.lutcamerapro.network.nikon.ble.BleGpsClient.Phase.READY) {
                    lanScanning = false
                    lanFound = emptyList()
                }
            }
        }
    }

    /** Wi-Fi 网络出现/能力变化时立即触发一次自动连接，替代纯 30 秒轮询。 */
    private fun registerAutoConnectNetwork(context: Context) {
        if (autoNetworkCallback != null) return
        try {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            val callback = object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    signalAutoConnect("NETWORK_AVAILABLE")
                }

                override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) {
                    if (capabilities.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        signalAutoConnect("NETWORK_CAPS")
                    }
                }
            }
            cm.registerNetworkCallback(request, callback)
            autoNetworkCallback = callback
            autoNetworkManager = cm
            DoukLog.i("Connect", "NET_CALLBACK_REGISTERED")
        } catch (e: Exception) {
            DoukLog.w("Connect", "NET_CALLBACK_FAIL", "error" to (e.message ?: ""))
        }
    }

    private fun signalAutoConnect(reason: String) {
        val now = System.currentTimeMillis()
        if (now - lastNetworkSignalAt < 5_000L) return
        lastNetworkSignalAt = now
        DoukLog.i("Connect", "AUTO_WAKE", "reason" to reason)
        autoConnectSignal.trySend(Unit)
    }

    private suspend fun autoConnectOnce(
        context: Context,
        minGapMs: Long = DoukPrefs.autoReconnectSeconds * 1000L
    ) {
        if (!DoukPrefs.autoConnectKnown) return
        // 用户主动断开后不要偷偷连回来；重新点连接会解除暂停。
        if (autoConnectPaused) return
        // USB/蓝牙模式不要偷偷走 Wi-Fi 自动连接
        if (connectMode == ConnectMode.USB_PTP || connectMode == ConnectMode.BLUETOOTH) return
        if (ble.phase.value == com.lutcamera.lutcamerapro.network.nikon.ble.BleGpsClient.Phase.READY) return
        if (isConnected || isConnecting) return
        // 手动点击后的 STA 定向重连正在跑，不要再让自动扫描插一条握手进来。
        if (staRecoveryJob?.isActive == true) return
        // 事件通道抖动会让 UI 的 isConnected 短暂变 false，但 PTP 会话其实还活着。
        // 这时再连一次会顶掉旧会话，旧会话报断线，界面就来回横跳——以真实会话为准。
        if (vm.ptpClient.hasConnection) return
        // 刚失败过就别马上再顶一次：Nikon 一次只允许一条会话，连续握手会让两边都断。
        val now = System.currentTimeMillis()
        if (now - lastAutoConnectAttemptAt < minGapMs) return
        lastAutoConnectAttemptAt = now
        val known = DoukPrefs.knownDevices()
        // 【写死 IP】AP 模式（手机连着相机热点）下跳过端口扫描：
        // 15740 只有一个客户端槽，「建链即关」的探测会被机身记成失败连接。
        // 用非侵入方式判断（本机是否落在 192.168.1.x 网段，不碰 TCP），
        // 命中就直接用写死的 192.168.1.1 连，不扫任何端口。
        val onCameraAp = CameraLanProbe.localIpForSubnet(NikonPtpClient.DEFAULT_NIKON_AP_IP) != null
        if (onCameraAp) {
            DoukLog.i("Scan", "AUTO_LOOP_AP_FIXED", "ip" to NikonPtpClient.DEFAULT_NIKON_AP_IP)
            withContext(Dispatchers.Main) {
                connectSafely(context, NikonPtpClient.DEFAULT_NIKON_AP_IP, skipPreflight = true)
            }
            return
        }
        val hits = CameraLanProbe.scan(
            context = context.applicationContext,
            timeoutMs = 300,
            preferred = CameraLanProbe.priorityTargets(context, known.map { it.ip })
        )
        // 扫描到的任何一台尼康 PTP 相机都可以自动匹配：优先连历史 IP，
        // 没有历史记录时直接连第一台命中的相机，不再要求用户先手动添加设备。
        val hit = hits.firstOrNull { h -> known.any { it.ip == h.ip } }
            ?: hits.firstOrNull()
        if (hit == null) {
            DoukLog.i("Scan", "AUTO_LOOP_MISS", "nets" to CameraLanProbe.localNetworkSummary())
            return
        }
        DoukLog.i("Scan", "AUTO_LOOP_CONNECT", "ip" to hit.ip, "via" to hit.iface)
        withContext(Dispatchers.Main) {
            // 端口已经探通，不再做一次多余的 1.5 秒预检；直接进 PTP 握手。
            connectSafely(context, hit.ip, skipPreflight = true)
        }
    }

    fun stopAutoConnectLoop() {
        autoConnectJob?.cancel()
        autoConnectJob = null
        cancelStaRecovery()
        autoReconnectObserver?.cancel()
        autoReconnectObserver = null
        galleryPreloadObserver?.cancel()
        galleryPreloadObserver = null
        deviceWatchdogJob?.cancel()
        deviceWatchdogJob = null
        bluetoothReadyObserver?.cancel()
        bluetoothReadyObserver = null
        autoNetworkCallback?.let { callback ->
            try {
                autoNetworkManager?.unregisterNetworkCallback(callback)
            } catch (_: Exception) {
            }
        }
        autoNetworkCallback = null
        autoNetworkManager = null
    }

    fun searchDevices(context: Context) {
        when (connectMode) {
            ConnectMode.USB_PTP -> {
                usb.connect()
                lastHint = usb.status.value
            }
            ConnectMode.BLUETOOTH -> {
                if (isConnected || vm.ptpClient.hasConnection) {
                    lastHint = "相机已通过 Wi‑Fi / USB 连接，蓝牙扫描已跳过（避免抢链路）"
                    return
                }
                ble.startScan()
                lastHint = "正在扫描相机的蓝牙广播…"
            }
            else -> {
                if (ble.phase.value == com.lutcamera.lutcamerapro.network.nikon.ble.BleGpsClient.Phase.READY) {
                    lastHint = "相机蓝牙已连接，已暂停 Wi‑Fi 搜索（同一时间只保留一路）"
                    return
                }
                // AP 直连：跳过 15740 扫描（单客户端槽），但目标地址从当前网关读，
                // 不再无条件写死 192.168.1.1；网关拿不到才回默认值。
                if (connectMode == ConnectMode.WIFI_AP) {
                    val target = CameraLanProbe.gatewayCandidates(context)
                        .firstOrNull { CameraLanProbe.isValidIpv4(it) }
                        ?: NikonPtpClient.DEFAULT_NIKON_AP_IP
                    DoukLog.i("Scan", "MANUAL_AP", "ip" to target)
                    lastHint = "相机热点直连模式，直接用 $target 连接…"
                    connectSafely(context, target, skipPreflight = true)
                    return
                }
                lastHint = "正在搜索相机…"
                // 先同步把 lanScanning 置 true，界面上的下拉指示条不会在扫描启动前误判为「已结束」
                lanScanning = true
                lanFound = emptyList()
                lanScanProgress = ""
                vm.discoverCameras(context)
                ioScope.launch {
                    val known = DoukPrefs.knownDevices()
                    val hits = try {
                        CameraLanProbe.scan(
                            context = context.applicationContext,
                            timeoutMs = 300,
                            preferred = CameraLanProbe.priorityTargets(context, known.map { it.ip })
                        ) { done, total ->
                            lanScanProgress = "$done/$total"
                        }
                    } catch (e: Exception) {
                        // 扫描异常也必须收掉指示条，否则界面会一直停在「正在搜索」
                        withContext(Dispatchers.Main) {
                            lanScanning = false
                            lanScanProgress = ""
                            lastHint = ""
                        }
                        DoukLog.w("Scan", "FAILED", "err" to (e.message ?: "unknown"))
                        return@launch
                    }
                    withContext(Dispatchers.Main) {
                        lanFound = hits
                        lanScanning = false
                        lanScanProgress = ""
                        // 失败不再往界面上铺提示，结果就在下面「搜索到的设备」列表里
                        lastHint = ""
                        if (hits.isEmpty()) {
                            DoukLog.w("Scan", "NOT_FOUND", "mode" to connectMode, "nets" to CameraLanProbe.localNetworkSummary())
                        } else {
                            DoukLog.i("Scan", "FOUND", "count" to hits.size,
                                "ips" to hits.joinToString(",") { it.ip }, "nets" to CameraLanProbe.localNetworkSummary())
                            // 搜到的是连接过的相机，就直接自动连上，不用再点一次
                            val knownHit = hits.firstOrNull { hit -> known.any { it.ip == hit.ip } }
                                // 相机换网段后 IP 会变：只有一台历史设备 + 只搜到一台，也认作同一台
                                ?: hits.singleOrNull()?.takeIf { known.isNotEmpty() }
                            // 只有设置里打开「自动连接已连接过的设备」才自动连；
                            // 关闭时把搜到的相机列出来，让用户自己点
                            if (DoukPrefs.autoConnectKnown && knownHit != null) {
                                DoukLog.i("Scan", "AUTO_CONNECT", "ip" to knownHit.ip)
                                connectSafely(context, knownHit.ip, skipPreflight = true)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * AP 直连的目标地址：入网时拿到的地址 > 当前相机热点网关 > 机身默认 192.168.1.1。
     * 全程不做 15740 端口探测 —— 尼康机身只给一个客户端槽，探测的建链即关会被记成失败连接。
     *
     * 传进来的非默认地址视为明确目标（例如另一网段的机身），不再改写成 192.168.1.1。
     */
    private fun resolveApTarget(context: Context, requested: String): Pair<String, String> {
        val manual = requested.trim()
        // 入网时已经从 DHCP/网关拿到的地址（例如 192.168.1.10）必须保留；
        // 旧逻辑无条件改成 192.168.1.1，会把非默认网段的机身直接连空。
        if (manual.isNotEmpty() &&
            manual != NikonPtpClient.DEFAULT_NIKON_AP_IP &&
            CameraLanProbe.isValidIpv4(manual)
        ) return manual to "入网地址"

        // 用户没填具体地址时，只有确认当前确实在相机热点上才信网关；
        // 否则家用路由器的网关会被误当成相机。
        val onCameraAp = CameraHotspot.currentSsid(context)
            ?.let { CameraHotspot.isCameraSsid(it) } == true
        if (onCameraAp) {
            val gateway = CameraLanProbe.gatewayCandidates(context)
                .firstOrNull { CameraLanProbe.isValidIpv4(it) }
            if (gateway != null) {
                DoukLog.i("Connect", "AP_GATEWAY", "ip" to gateway, "requested" to manual)
                return gateway to "网关"
            }
            // 网关读不到时，用上次真正连通过的地址；只在它仍落在本机当前 Wi‑Fi
            // 子网里才采用，避免把旧网段（例如 192.168.1.x）带到 192.168.3.x。
            val remembered = context.applicationContext
                .getSharedPreferences("nikon_transport", Context.MODE_PRIVATE)
                .getString(PREF_LAST_AP_IP, null)
            if (remembered != null &&
                CameraLanProbe.isValidIpv4(remembered) &&
                CameraLanProbe.localIpForSubnet(remembered) != null
            ) {
                DoukLog.i("Connect", "AP_MEMORY", "ip" to remembered, "requested" to manual)
                return remembered to "记忆"
            }
        }
        return NikonPtpClient.DEFAULT_NIKON_AP_IP to "默认"
    }

    /** 连上之后把这次的地址落盘，下次当「记忆 IP」用。 */
    private fun rememberApTarget(context: Context, ip: String) {
        if (!CameraLanProbe.isValidIpv4(ip)) return
        context.applicationContext
            .getSharedPreferences("nikon_transport", Context.MODE_PRIVATE)
            .edit().putString(PREF_LAST_AP_IP, ip).apply()
    }

    private fun cancelStaRecovery() {
        staRecoveryJob?.cancel()
        staRecoveryJob = null
    }

    /**
     * STA 手动点击后的定向重连：只针对同一个目标地址反复做 PTP 握手，
     * 不再每次点击都重新探测 15740 / 扫 /24。相机刚从「加入网络」切到传输服务时，
     * 端口晚十几秒才开，这里按 3.5 秒节拍等它，最多 45 秒。
     */
    private fun startStaRecovery(context: Context, target: String) {
        if (connectMode != ConnectMode.WIFI_STA || detectedWifiRole == ConnectMode.WIFI_AP) return
        if (!CameraLanProbe.isValidIpv4(target)) return
        if (staRecoveryJob?.isActive == true) return
        staRecoveryJob = ioScope.launch {
            val deadline = System.currentTimeMillis() + 45_000L
            var attempt = 0
            var activeTarget = target
            while (isActive && System.currentTimeMillis() < deadline) {
                delay(if (attempt == 0) 2_500L else 3_500L)
                if (isConnected) break
                // 上一轮握手还在等机身确认 / 会话槽还没释放，不要顶掉它。
                if (isConnecting || vm.ptpClient.hasConnection) continue
                attempt++
                // 第 4 次仍没起来时，扫一次同网段：相机重新入网可能被 DHCP 换了地址。
                if (attempt == 4) {
                    val hits = CameraLanProbe.scan(
                        context = context.applicationContext,
                        timeoutMs = 350,
                        preferred = listOf(activeTarget) + DoukPrefs.knownDevices().map { it.ip }
                    )
                    val alt = hits.firstOrNull { it.ip != activeTarget }
                    if (alt != null) {
                        activeTarget = alt.ip
                        withContext(Dispatchers.Main) {
                            lastHotIp = alt.ip
                            lastHint = "相机地址变成 ${alt.ip}，正在改用它连接…"
                        }
                        DoukLog.i("Connect", "STA_RECOVERY_RELOCATE", "ip" to alt.ip)
                    }
                }
                withContext(Dispatchers.Main) {
                    lastHint = "STA 已连上 Wi-Fi，相机 ${CameraLanProbe.PTP_PORT} 端口还没开放，" +
                        "正在自动重连（第 $attempt 次，最多 45 秒）…"
                    DoukLog.i("Connect", "STA_RECOVERY_TRY", "target" to activeTarget, "attempt" to attempt)
                    vm.connect(context.applicationContext, activeTarget, skipPreflight = true)
                }
            }
            if (!isConnected) {
                withContext(Dispatchers.Main) {
                    if (isConnecting) {
                        lastHint = "已连到相机端口，仍在等机身确认。请看一眼相机屏幕，出现连接确认时点 OK；" +
                            "若没有提示，请确认相机「连接至智能设备」里选的是 Camera control。"
                    } else {
                        lastHint = "暂时没连上：相机 $activeTarget:${CameraLanProbe.PTP_PORT} 在 45 秒内仍未开放。" +
                            "确认相机已加入同一个路由器/手机热点，并在相机菜单进入「连接至智能设备」后再点重试。"
                    }
                }
                DoukLog.w("Connect", "STA_RECOVERY_TIMEOUT", "target" to activeTarget)
            }
        }.also { job ->
            job.invokeOnCompletion {
                if (staRecoveryJob === job) staRecoveryJob = null
            }
        }
    }

    /**
     * 连接前先验证 TCP 15740 是否真的能通，再进入 PTP 握手（AP 模式跳过预检）。
     *
     * 之前的实现直接把 IP 丢给 PTP 客户端，网络不通时界面只显示「未连接」，
     * 用户没法判断是 IP 写错、还是没连上相机热点。这里把每一步都回显出来。
     *
     * [attempts] 是端口探测次数：默认 2 次，配对完成后的重连要更多次 ——
     * 尼康在配对提交成功后会把内部服务从「配对服务」切到「正常服务」并重启 Wi-Fi，
     * 期间 15740 会关掉十几秒，一次探测必然判成「IP 不可达」。
     */
    fun connectSafely(context: Context, ip: String, attempts: Int = 2, skipPreflight: Boolean = false) {
        var target = ip.trim()
        if (target.isBlank() || !CameraLanProbe.isValidIpv4(target)) {
            lastHint = "请输入合法的相机 IPv4 地址"
            DoukLog.w("Connect", "IP_INVALID", "input" to ip)
            return
        }
        // 用户主动点连接/搜索时恢复自动探测：之前手动断开留下的暂停标记清掉。
        autoConnectPaused = false
        lastAutoConnectAttemptAt = 0L
        // 新的手动连接接管后，停掉上一轮 STA 定向重连，避免两个循环抢同一个会话槽。
        if (!skipPreflight) cancelStaRecovery()
        // 先按真实网关确定手机与相机的 Wi‑Fi 角色，再映射 PTP 网络模式：
        // 否则枚举默认值 WIFI_STA 会把相机热点连成「手机热点」模式。
        refreshWifiRole(context, target)
        // 地址优先级只对 AP 直连生效；STA / 路由器下相机地址由路由器分配，不能套记忆值。
        if (detectedWifiRole == ConnectMode.WIFI_AP || connectMode == ConnectMode.WIFI_AP) {
            val (resolved, source) = resolveApTarget(context, target)
            if (resolved != target) {
                DoukLog.i("Connect", "AP_TARGET_PICK", "from" to target, "to" to resolved, "source" to source)
                target = resolved
            }
        }
        applyNetworkMode(context, target)
        // 自动连接/搜索结果已经用 TCP 15740 探通过，没必要再做一次 1.5 秒预检；
        // 这一步在旧实现里会把每次自动连接都白白拖慢 1.5~4 秒。
        if (skipPreflight) {
            lastHint = "$target 已确认可达，正在建立 PTP/IP 会话…"
            DoukLog.i("Connect", "FAST_CONNECT", "target" to target, "mode" to connectMode)
            vm.connect(context.applicationContext, target, skipPreflight = true)
            return
        }
        val apMode = detectedWifiRole == ConnectMode.WIFI_AP || connectMode == ConnectMode.WIFI_AP
        // STA（相机加入路由器/手机热点）：不再先探测 15740。
        // 尼康机身单客户端槽，探测的「建链即关」会被记成失败连接；相机刚入网时端口
        // 本来就要十几秒才开，探一次失败反而把随后的正式握手挤掉。
        // 手机已在同一网段时直接做 PTP 握手，失败交给下面的定向重连按节拍重试。
        if (!apMode && connectMode == ConnectMode.WIFI_STA &&
            CameraLanProbe.isValidIpv4(target) &&
            CameraLanProbe.localIpForSubnet(target) != null
        ) {
            lastHint = "STA 已入网，直接建立 PTP/IP 会话（相机端口可能晚十几秒才开放）…"
            DoukLog.i("Connect", "STA_DIRECT", "target" to target,
                "note" to "跳过 15740 预探测，避免占用机身唯一连接槽")
            vm.connect(context.applicationContext, target, skipPreflight = true)
            startStaRecovery(context.applicationContext, target)
            return
        }
        lastHint = "正在验证 $target:${CameraLanProbe.PTP_PORT} …"
        DoukLog.i("Connect", "PRECHECK_BEGIN", "target" to "$target:${CameraLanProbe.PTP_PORT}", "mode" to connectMode)
        ioScope.launch {
            // 相机热点模式下机身要先把服务从「配对」切到「传输」，端口偶尔晚几秒才开；
            // 这段只在点连接时跑一次，不再靠多次串行重试把等待时间拉长。
            // 只做「一次并发短探测」，不再串行重试 3 次 + 2s/4s 退避。
            // 旧实现点一下要先白等 8 秒才进握手，失败后还要再等握手超时，用户看到的就是
            // 长时间没反应。AP 模式把 target、网关、历史 IP 一起并发探一次，
            // 总耗时 ≈ 一个 900ms 窗口；探不到就立刻给结论。
            // 相机热点（AP）模式：**一次 TCP 探测都不做**。
            // 尼康机身 15740 只有一个客户端槽，探测的「建链即关」会被相机记成一次失败连接，
            // 机身屏幕随即弹「连接失败」，紧接着的正式握手 SYN 会被直接丢掉 ——
            // 诊断日志里的 PREFLIGHT_OK + 4.5s SocketTimeoutException 就是这个形态。
            // 地址用非侵入方式拿：用户填的地址优先，mDNS（UDP，不占 15740）命中再切换。
            if (apMode) {
                // 目标地址已经在 resolveApTarget 里确定：入网地址/网关优先，最后才回默认 192.168.1.1。
                // 这里只跳过 15740 端口探测，不再把地址改写成固定值。
                var chosen = target
                // mDNS 是 UDP，不占机身唯一的 15740 客户端槽；先问机身自己报了什么地址。
                // 二代机身换网段、路由器不按 .1 分配、或网关不是相机时，这一步能把
                // 目标从「猜的网关」改成「机身真实主机名解析出的 IP」。
                val apNets = CameraLanProbe.activeLanNetworks(context.applicationContext)
                val apNetwork = apNets.firstOrNull {
                    it.network != null && CameraLanProbe.networkContains(context.applicationContext, it.network, chosen)
                }?.network ?: apNets.firstOrNull { it.network != null }?.network
                val mdnsHost = withTimeoutOrNull(1_500) {
                    PtpDiscovery.endpoints(context.applicationContext, 1_000, apNetwork)
                }?.firstOrNull { CameraLanProbe.isValidIpv4(it) }

                if (mdnsHost != null && mdnsHost != chosen) {
                    DoukLog.i("Connect", "AP_MDNS", "old" to chosen, "new" to mdnsHost)
                    chosen = mdnsHost
                }
                DoukLog.i("Connect", "AP_DIRECT", "target" to chosen,
                    "note" to "AP 模式跳过 15740 端口探测；mDNS 只做地址确认，不占连接槽")
                // 机身回收上一会话槽要几秒：重试现在放在 PTP 传输层（NikonPtpClient 里
                // 2 次 × 12 秒 + 3 秒间隔，和 Z6II 实测能连上的参数一致），
                // 这里只发一次连接、把等待窗口给足，不再在外面叠一层重试
                // （外层重试会和内层抢同一个连接槽，日志里只剩一串「忽略重复请求」）。
                withContext(Dispatchers.Main) {
                    if (chosen != target) lastHotIp = chosen
                    lastHint = "相机热点模式，直接建立 PTP/IP 会话（$chosen）…"
                    vm.connect(context.applicationContext, chosen, skipPreflight = true)
                }
                if (awaitConnected(38_000)) {
                    DoukLog.i("Connect", "AP_CONNECTED", "target" to chosen, "attempt" to 1)
                    // 记住这次真正连上的地址，下次手动没填时直接用，不再靠猜默认值。
                    rememberApTarget(context.applicationContext, chosen)
                }
                return@launch
            }
            val knownIps = DoukPrefs.knownDevices().map { it.ip }
            val probeIps = CameraLanProbe.priorityTargets(context.applicationContext, listOf(target) + knownIps)
            // 按机身上报过的型号取代际：决定探测窗口和失败提示，未知时按二代保守处理
            val generation = NikonGeneration.from(
                DoukPrefs.knownDevices().firstOrNull { it.ip == target }?.model?.takeIf { it.isNotBlank() }
                    ?: vm.cameraModel.takeIf { it.isNotBlank() }
            )
            // mDNS 与端口探测同时跑：机身广播 `_ptpip._tcp` 时能直接拿到真实地址，
            // 比猜网关可靠（二代换网段、路由器不按 .1 分配时尤其有用）。
            val mdns = async(Dispatchers.IO) {
                PtpDiscovery.endpoints(context.applicationContext, if (apMode) 1200L else 1600L)
            }
            val hits = CameraLanProbe.probePreferred(
                context = context.applicationContext,
                ips = probeIps,
                timeoutMs = if (apMode) generation.probeTimeoutMs else 1500
            )
            val probed = hits.map { it.ip }.toSet()
            val mdnsIps = mdns.await().filter { it !in probed }
            val extraHits = if (mdnsIps.isNotEmpty()) {
                CameraLanProbe.probePreferred(context.applicationContext, mdnsIps, 700)
            } else emptyList()
            val allHits = hits + extraHits
            DoukLog.i("Connect", "PRECHECK_ONCE", "target" to "$target:${CameraLanProbe.PTP_PORT}",
                "ap" to apMode, "gen" to generation.name,
                "hits" to allHits.joinToString(",") { it.ip },
                "mdns" to mdnsIps.joinToString(","), "attemptsHint" to attempts)
            // 优先用用户点的地址；它不通就用同一批探测里活着的相机地址。
            val reachable = allHits.firstOrNull { it.ip == target } ?: allHits.firstOrNull()
            if (reachable != null) {
                // 探测只做 TCP 建链立刻 close，机身单客户端槽要回收一会儿才能发真实握手，
                // 否则会撞在满的 accept 队列上，表现就是「端口可达却连接失败」。
                // 这个等待按机型代际给：一代热点栈慢，给到 900ms。
                delay(generation.settleDelayMs)
                val useIp = reachable.ip
                withContext(Dispatchers.Main) {
                    if (useIp != target) {
                        lastHotIp = useIp
                        lastHint = "原来的 $target 不通，改用网段里探到的相机 $useIp，正在建立 PTP/IP 会话…"
                        DoukLog.i("Connect", "PREFLIGHT_RECOVER", "old" to target, "new" to useIp)
                    } else {
                        lastHint = "$target 端口可达，正在建立 PTP/IP 会话…"
                    }
                    DoukLog.i("Connect", "PREFLIGHT_OK", "target" to "$useIp:${CameraLanProbe.PTP_PORT}")
                    vm.connect(context.applicationContext, useIp, skipPreflight = true)
                }
                startStaRecovery(context.applicationContext, useIp)
                return@launch
            }
            // STA（家路由）下相机重新入网可能被 DHCP 换地址，才值得扫 /24；
            // AP 模式绝不能扫整个网段 —— 相机热点扛不住两百多个并发 SYN，会把热点压断。
            if (!apMode && connectMode == ConnectMode.WIFI_STA) {
                val wide = CameraLanProbe.scan(
                    context = context.applicationContext,
                    timeoutMs = 350,
                    preferred = probeIps
                )
                val hit = wide.firstOrNull { it.ip != target } ?: wide.firstOrNull()
                if (hit != null) {
                    withContext(Dispatchers.Main) {
                        lastHotIp = hit.ip
                        lastHint = "网段里扫到了相机 ${hit.ip}，正在用它连接…"
                        vm.connect(context.applicationContext, hit.ip, skipPreflight = true)
                    }
                    startStaRecovery(context.applicationContext, hit.ip)
                    return@launch
                }
            }
            // 一个地址都探不通：按「手机在不在相机网段」把原因直接说清楚，不让界面停在「正在验证」。
            val onCameraNet = CameraLanProbe.localIpForSubnet(target)
            val nets = CameraLanProbe.localNetworkSummary()
            DoukLog.e("Connect", "PREFLIGHT_FAIL", "target" to "$target:${CameraLanProbe.PTP_PORT}",
                "localNets" to nets, "onCameraNet" to (onCameraNet ?: "-"), "ap" to apMode,
                "gen" to generation.name)
            withContext(Dispatchers.Main) {
                val dropMs = CameraHotspot.lastDropAfterMs()
                val softAp = if (apMode) SoftApDetector.describe(context.applicationContext) else null
                val base = when {
                    // 本机热点在跑：相机热点已经被系统收回，用户该关的是个人热点
                    apMode && softAp != null ->
                        "连接失败：本机「个人热点」还开着（$softAp），它和相机热点抢同一张 Wi-Fi 网卡，" +
                            "加入的相机热点会被系统收回。请先在 设置 › 连接与共享 › 个人热点 关闭热点，再点「连接相机热点」重试"
                    // 入网成功过却又立刻被系统收回：不是相机的问题，是本机在同一个网卡上开了热点
                    apMode && dropMs in 1..20_000L ->
                        "连接失败：相机热点入网约 ${(dropMs / 1000).coerceAtLeast(1)} 秒就被系统断开了（本机 $nets）。" +
                            "平板自己开着「个人热点」时会占住同一张 Wi-Fi 网卡，请先在系统设置里关闭个人热点" +
                            "（设置 › 热点与连接 › 个人热点），再点「连接相机热点」重试"
                    onCameraNet == null ->
                        "暂时没连上：手机不在相机网段（本机 $nets，相机 $target）。先在设备页点「连接相机 Wi‑Fi」或到系统 WLAN 里连上相机显示的热点，出现「无法访问互联网」提示时选保持连接，再点重试"
                    else ->
                        "暂时没连上：相机已入网，但 $target:${CameraLanProbe.PTP_PORT} 还没开放。相机可能刚连上路由/正在退出休眠，App 会继续自动重试；连上后这里会自动变成「已连接」"
                }
                lastHint = "$base\n${generation.hint}"
            }
            // 手机已经在相机网段、只是 15740 没开：交给定向重连等它，不要让用户反复点。
            if (!apMode && onCameraNet != null) startStaRecovery(context.applicationContext, target)
        }
    }
    /** 按当前选中的连接方式，把网络模式映射到 PTP 客户端 */
    private fun applyNetworkMode(context: Context, ip: String) {
        // 实际拓扑优先：能判断出手机连着相机热点，就不按枚举里的默认 STA 走。
        when (detectedWifiRole ?: connectMode) {
            ConnectMode.WIFI_AP -> {
                vm.connectionMode = NikonPtpClient.ConnectionMode.CAMERA_AP
                vm.switchWirelessMode(WirelessSubMode.AP_DIRECT)
            }
            ConnectMode.WIFI_STA -> {
                // 以前所有 STA 都固定写成 PHONE_HOTSPOT，日志和会话判定分不清
                // 「本机开热点给相机」和「相机连到同一路由器」。这里按 SoftAP 实际探测：
                // 有本机热点网卡就是 PHONE_HOTSPOT，否则按 ROUTER 处理。
                val softAp = SoftApDetector.active(context.applicationContext)
                vm.connectionMode = if (softAp != null) {
                    NikonPtpClient.ConnectionMode.PHONE_HOTSPOT
                } else {
                    NikonPtpClient.ConnectionMode.ROUTER
                }
                DoukLog.i("Connect", "STA_TOPOLOGY",
                    "softAp" to (softAp?.let { "${it.iface} ${it.ip}" } ?: "none"),
                    "mode" to vm.connectionMode.name, "cameraIp" to ip)
                vm.switchWirelessMode(WirelessSubMode.STA_LAN, ip)
            }
            ConnectMode.USB_PTP -> vm.connectionMode = NikonPtpClient.ConnectionMode.CAMERA_AP
            ConnectMode.BLUETOOTH -> vm.connectionMode = NikonPtpClient.ConnectionMode.CAMERA_AP
        }
        vm.cameraIp = ip.trim()
    }

    /** 连接 mDNS 搜到的设备 */
    fun connect(context: Context, camera: DiscoveredCamera) {
        connectMode = camera.mode
        when (camera.mode) {
            ConnectMode.USB_PTP -> {
                usb.connect()
                lastHint = usb.status.value
                return
            }
            ConnectMode.BLUETOOTH -> {
                lastHint = "蓝牙模式只推送 GPS，请在蓝牙卡片里选择相机"
                return
            }
            else -> Unit
        }
        val ip = camera.address.substringBefore(":").ifBlank { NikonPtpClient.DEFAULT_NIKON_AP_IP }
        lastTargetIp = ip
        connectSafely(context, ip)
    }

    /** 手动填写相机 IP 直接连接（相机不广播时的常规做法） */
    fun connectDirect(context: Context, ip: String) {
        lastTargetIp = ip.trim()
        if (connectMode == ConnectMode.USB_PTP) {
            usb.connect()
            lastHint = usb.status.value
            return
        }
        if (connectMode == ConnectMode.BLUETOOTH) {
            ble.startScan()
            lastHint = "蓝牙模式用于 GPS 推送，正在扫描相机。若找不到或配对失败：相机蓝牙同一时间只允许一台设备连接，" +
                "请先在相机蓝牙菜单里删除其它已配对设备，并关闭手机上其它相机应用的蓝牙连接。"
            DoukLog.i("Ble", "SCAN_START", "hint" to "蓝牙可能被其它设备占用")
            return
        }
        if (ip.isBlank()) {
            lastHint = "请先填写相机 IP"
            return
        }
        connectSafely(context, ip)
    }

    /**
     * 推荐的 AP 入网方式：让用户在系统 Wi‑Fi 里手动连上相机热点。
     *
     * Z6II 的成功日志（1.3.2）里没有 JOIN_BEGIN，连接时已经是
     * `NET_ROUTE source=EXISTING_NETWORK pinned=192.168.1.2`。说明真正稳的是
     * 系统自己持有的 Wi‑Fi，而不是应用用 WifiNetworkSpecifier 抢一条无外网网络：
     * 后者在部分 ROM 上会被系统收回，表现就是热点刚连上就掉、PTP 从没发出去。
     */
    fun guideHotspotInSystem(context: Context, ssid: String) {
        val clean = ssid.trim().trim('"').ifBlank { savedCameraHotspot()?.ssid.orEmpty() }
        lastHint = if (clean.isBlank()) {
            "请在系统 Wi‑Fi 里手动连上相机热点，连上后回到本页点「搜索相机设备」。"
        } else {
            "请在系统 Wi‑Fi 里连接「$clean」；连上后回到本页点「搜索相机设备」，应用会自动用这条网络连 PTP。"
        }
        DoukLog.i("CameraHotspot", "SYSTEM_WIFI_OPEN", "ssid" to clean)
        CameraHotspot.openSystemWifiSettings(context)
    }

    /**
     * 备用路径：在应用内直接加入相机热点（不跳系统设置）。
     *
     * 只作为「用户不想去系统设置」时的兜底；主路径见 [guideHotspotInSystem]。
     */
    fun joinCameraHotspot(context: Context, ssid: String, password: String) {
        val app = context.applicationContext
        CameraHotspot.attach(app)
        val clean = ssid.trim()
        if (clean.isBlank()) {
            lastHint = "请先选择或填写相机热点名称"
            return
        }
        lastHint = "正在加入相机热点「$clean」…（系统弹窗出现时选「连接」）"
        // 单射频机型：本机热点还开着时，加入相机热点必然被系统收回。
        // 与其让用户等一轮 DHCP 再看到「不在相机网段」，不如直接说清楚要关什么。
        SoftApDetector.active(app)?.let { ap ->
            DoukLog.w("CameraHotspot", "JOIN_BLOCKED_SOFTAP",
                "iface" to ap.iface, "ip" to ap.ip, "ssid" to clean)
            lastHint = "连接失败：本机「个人热点」还开着（${ap.iface} ${ap.ip}），它和相机热点要抢同一张 Wi‑Fi 网卡，" +
                "加入后会被系统立刻收回。\n请先到 设置 › 连接与共享 › 个人热点 把它关掉（下拉控制中心里也要确认图标已灭），" +
                "再回来点一次连接。"
            return
        }
        DoukLog.i("CameraHotspot", "JOIN_BEGIN", "ssid" to clean, "hasPassword" to password.isNotBlank())
        ioScope.launch {
            when (val result = CameraHotspot.join(app, CameraHotspot.Credential(clean, password))) {
                is CameraHotspot.Result.Failed -> withContext(Dispatchers.Main) {
                    lastHint = "连接失败：${result.message}"
                }
                is CameraHotspot.Result.Joined -> {
                    withContext(Dispatchers.Main) {
                        lastHint = "已加入「$clean」，正在建立 PTP/IP 会话…"
                    }
                    // 相机热点下网关就是机身：直接拿它建链，**不再对 15740 做多点并发探测**。
                    // 机身只有一个客户端槽，探测的「建链即关」会被记成失败连接，
                    // 探完再连的正式握手常被丢掉（表现就是「第一次点连接总失败」）。
                    val candidate = result.cameraIps.firstOrNull { CameraLanProbe.isValidIpv4(it) }
                    withContext(Dispatchers.Main) {
                        if (candidate == null) {
                            val dropMs = CameraHotspot.lastDropAfterMs()
                            lastHint = if (dropMs in 1..20_000L)
                                "连接失败：相机热点入网后被系统断开了（约 ${(dropMs / 1000).coerceAtLeast(1)} 秒）。" +
                                    "请先关闭本机「个人热点」再点连接；同时确认相机仍停在「连接至智能设备」的等待画面。"
                            else "连接失败：热点已连上，但没读到相机的网关地址。请在相机上确认已进入「连接至智能设备」的等待画面，" +
                                "相机屏幕不再显示等待时把 Wi‑Fi 关一次再开，然后重新点「连接相机热点」。"
                        } else {
                            lastTargetIp = candidate
                            lastHint = "热点已连上，相机在 $candidate，正在建立 PTP/IP 会话…"
                            DoukLog.i("CameraHotspot", "HOTSPOT_TARGET", "ip" to candidate,
                                "source" to "gateway", "candidates" to result.cameraIps.joinToString(","))
                            // 让机身回收上一轮可能残留的客户端槽，再发正式握手。
                            delay(400)
                            connectSafely(context, candidate, skipPreflight = true)
                        }
                    }
                }
            }
        }
    }

    /** 上次成功入网的热点，设备页用它做一键重连的默认值。 */
    fun savedCameraHotspot(): CameraHotspot.Credential? = CameraHotspot.saved()

    /**
     * 「导入前询问」只在真的会导入文件时弹一次。
     * 先做一次只统计不下载的扫描，有候选才把 prompt 置 true；
     * 本次连接已经问过（或用户已允许）就不再重复问。
     */
    private fun probeLockedImportForPrompt() {
        if (!isConnected || lockedPromptShownForSession || lockedImportAllowedForSession || lockedImportPrompt) return
        if (vm.isImportingLocked) return
        lockedProbeJob?.cancel()
        lockedProbeJob = ioScope.launch {
            val counted = kotlinx.coroutines.CompletableDeferred<Int>()
            vm.importLockedPhotos(
                onlyAfterConnect = DoukPrefs.lockedNewOnly,
                scanCount = if (DoukPrefs.lockedNewOnly) 120 else 4000,
                quiet = true,
                probeOnly = true,
                onCount = { count -> if (!counted.isCompleted) counted.complete(count) }
            )
            val count = withTimeoutOrNull(30_000L) { counted.await() } ?: return@launch
            withContext(Dispatchers.Main) {
                if (!isConnected || lockedImportPrompt || lockedPromptShownForSession) return@withContext
                lockedPromptCount = count
                if (count > 0) {
                    lockedPromptShownForSession = true
                    lockedImportPrompt = true
                }
            }
        }
    }

    fun confirmLockedImport() {
        lockedImportPrompt = false
        lockedImportAllowedForSession = true
        vm.importLockedPhotos(onlyAfterConnect = DoukPrefs.lockedNewOnly)
    }

    fun dismissLockedImport() {
        lockedImportPrompt = false
        // 本次连接不再偷偷导入；重新插拔/重连后会再问一次。
        lockedImportAllowedForSession = false
        lockedPromptShownForSession = true
    }

    /**
     * 【下拉刷新修复】已连接时的「刷新」：只重读机身信息（电量/存储/镜头/参数），
     * 绝不断开连接、不做端口扫描。旧逻辑下拉刷新直接 disconnect()，用户想刷新
     * 状态却被断连；而尼康 15740 是单客户端槽，断开后重连还要等机身释放槽位。
     */
    fun refreshConnectedStatus() {
        when {
            vm.isConnected -> {
                lastHint = "已连接：正在刷新机身状态…"
                ioScope.launch {
                    vm.refreshCameraParams(silent = true)
                    vm.refreshBodyStatus()
                    withContext(Dispatchers.Main) {
                        val name = vm.cameraModel.takeIf { it.isNotBlank() && it != "相机未上报" } ?: "相机"
                        lastHint = "已连接：$name（状态已刷新）"
                    }
                }
            }
            usbConnected -> {
                lastHint = "USB 已连接：正在刷新机身状态…"
                refreshUsbBody()
            }
            else -> Unit
        }
    }

    fun disconnect() {
        // 用户主动断开：先暂停自动探测，别刚断开 20 秒又被自动连回去。
        autoConnectPaused = true
        cancelStaRecovery()
        lastAutoConnectAttemptAt = System.currentTimeMillis()
        detectedWifiRole = null
        vm.disconnect()
        usb.disconnect()
        ble.disconnect()
        // 主动断开时把应用内加入的相机热点一起放掉，否则系统会一直把这条无外网
        // 网络挂着，用户回到有网环境也会被它拖住
        CameraHotspot.release()
        previewVisible = true
        pairingRequired = false
        pairingCode = null
        pairingMessage = ""
    }

    /**
     * 一键完成尼康配对：0x952B 取码 → 等机身落库 → 0x935A 确认。
     * 相机只回待配对能力集时，无论手机热点还是路由器都可能需要注册，
     * 由 [NikonPtpClient.completePairingNow] 统一按真实会话判定，不再用拓扑一刀切。
     */
    fun confirmPairing(context: Context) {
        if (pairingBusy) return
        pairingBusy = true
        pairingCode = null
        DoukLog.i("Pair", "AUTO_BEGIN", "stage" to vm.connectionStage.value, "topology" to detectedWifiRole)
        ioScope.launch {
            try {
                val code = vm.ptpClient.completePairingNow()
                DoukLog.i("Pair", "AUTO_SUBMIT", "code" to "0x%04X".format(code))
                if (code != 0x2001) {
                    withContext(Dispatchers.Main) {
                        pairingBusy = false
                        val why = if (code == 0x2019) "相机忙，正在处理上一轮连接"
                        else "相机没有接受这次确认"
                        Toast.makeText(
                            context,
                            "配对未完成（0x%04X）：$why。请等 5 秒再点一次「确认匹配」".format(code),
                            Toast.LENGTH_LONG
                        ).show()
                    }
                    return@launch
                }
                // 配对完成后相机会把内部服务从「配对服务」切到「正常服务」，并重启 Wi-Fi：
                // 表现为机身屏幕显示已连接、而本机连 15740 一律超时。必须等它重新监听再握手。
                withContext(Dispatchers.Main) {
                    pairingRequired = false
                    pairingBusy = false
                    pairingMessage = ""
                    DoukLog.i("Pair", "AUTO_ACCEPTED")
                }
                vm.disconnect()
                cancelStaRecovery()
                reconnectAfterPairing(context)
            } catch (e: Exception) {
                withContext(Dispatchers.Main) {
                    pairingBusy = false
                    Toast.makeText(context, "配对失败：${e.message}", Toast.LENGTH_LONG).show()
                    DoukLog.e("Pair", "AUTO_FAIL", "error" to (e.message ?: ""))
                }
            }
        }
    }

    /**
     * 配对成功之后的重新连接。
     *
     * 尼康的配对分两段：`0x952B` 取验证码、`0x935A` 提交确认。提交成功后机身会**换一套服务**
     * （公开的 Z 系列协议记录把这一步叫 pairing → normal service handoff），
     * 原来的会话被相机主动关掉，15740 端口要关十几秒才重新开放；有的机型重连热点后
     * 还会被 DHCP 换到别的 IP。所以这里按「等待 → 探测 → 换 IP → 再探测」循环，而不是探一次就报失败。
     */
    private suspend fun reconnectAfterPairing(context: Context) {
        // 三代/二代机身重启 Wi-Fi 的窗口不一样：给到 ~27 秒，避免 16 秒就判失败。
        val plan = listOf(1500L, 2000L, 2500L, 3000L, 3500L, 4000L, 5000L, 5500L)
        var ip = lastHotIp.ifBlank { lastTargetIp.ifBlank { vm.cameraIp } }
        withContext(Dispatchers.Main) {
            lastHint = "配对已成功。机身正在重启 Wi-Fi、把服务切到「正常模式」，端口会关十几秒，正在等它回来…"
        }
        DoukLog.i("Pair", "HANDOFF_WAIT", "target" to ip)
        for ((idx, waitMs) in plan.withIndex()) {
            delay(waitMs)
            if (ip.isNotBlank() && CameraLanProbe.isOpen(ip, 1500)) {
                DoukLog.i("Pair", "HANDOFF_OPEN", "attempt" to idx + 1, "target" to ip)
                lastHotIp = ip
                withContext(Dispatchers.Main) {
                    lastHint = "相机端口已恢复，正在用 $ip 建立新会话…"
                    vm.connect(context.applicationContext, ip, skipPreflight = true)
                }
                if (awaitConnected(9000)) {
                    withContext(Dispatchers.Main) {
                        pairingMessage = ""
                        DoukLog.i("Pair", "HANDOFF_CONNECTED", "ip" to ip, "attempt" to idx + 1)
                    }
                    return
                }
            }
            // 端口没开，或开了但握手没成：扫一遍网段，相机可能已经换 IP
            if (idx >= 1) {
                val hits = CameraLanProbe.scan(
                    context = context.applicationContext,
                    timeoutMs = 300,
                    preferred = CameraLanProbe.priorityTargets(context, listOf(ip))
                )
                val hit = hits.firstOrNull()
                if (hit != null && hit.ip != ip) {
                    ip = hit.ip
                    lastHotIp = ip
                    DoukLog.i("Pair", "HANDOFF_NEW_IP", "ip" to ip)
                    withContext(Dispatchers.Main) {
                        lastHint = "相机换到了 $ip，正在用它重连…"
                        vm.connect(context.applicationContext, ip, skipPreflight = true)
                    }
                    if (awaitConnected(9000)) {
                        withContext(Dispatchers.Main) { pairingMessage = "" }
                        return
                    }
                }
            }
            withContext(Dispatchers.Main) {
                lastHint = "等相机重新开放 ${CameraLanProbe.PTP_PORT}…（第 ${idx + 1}/${plan.size} 次，目标 $ip）"
            }
        }
        withContext(Dispatchers.Main) {
            pairingMessage = ""
            lastHint = "配对已完成，但相机在 ~27 秒内没有重新开放 ${CameraLanProbe.PTP_PORT}。" +
                "很多机型核对完验证码会自动退出「连接至智能设备」菜单：请回到相机确认该菜单仍显示已连接" +
                "（或重新进入一次），再点「搜索相机设备」。"
        }
        DoukLog.w("Pair", "HANDOFF_TIMEOUT", "target" to ip)
    }

    /** 等 PTP 会话真的成立（[isConnected] 由 getter 读真实状态）。 */
    private suspend fun awaitConnected(timeoutMs: Long): Boolean {
        var waited = 0L
        while (waited < timeoutMs) {
            if (isConnected) return true
            delay(250)
            waited += 250
        }
        return isConnected
    }

    /** 蓝牙 GPS：选择扫描到的相机并开始配对 */
    fun connectBleCamera(camera: BleGpsClient.BleCamera) {
        ble.connect(camera)
    }

    /** 蓝牙 GPS：连接上次配对过的相机 */
    fun reconnectBleCamera() {
        if (!ble.reconnectSaved()) lastHint = "还没有保存过的蓝牙相机，请先扫描配对"
    }

    // ===== 控制页动作 =====
    /** USB 侧的录像状态由本地记录（USB PTP 没有单独的状态属性）。 */
    var usbRecording by mutableStateOf(false)

    /** 快门旁延迟拍摄按钮：0=立即拍，2/5/10/20 秒倒计时 */
    var selfTimerSeconds by mutableIntStateOf(0)
    var selfTimerCountdown by mutableIntStateOf(0)
    private var selfTimerJob: Job? = null

    /** 延迟拍摄：按钮上显示剩余秒数，倒计时结束再真正按快门 */
    fun shootWithTimer(seconds: Int = selfTimerSeconds) {
        selfTimerJob?.cancel()
        if (seconds <= 0) {
            selfTimerCountdown = 0
            shoot()
            return
        }
        selfTimerJob = ioScope.launch {
            for (left in seconds downTo 1) {
                withContext(Dispatchers.Main) { selfTimerCountdown = left }
                delay(1000)
            }
            withContext(Dispatchers.Main) {
                selfTimerCountdown = 0
                shoot()
            }
        }
    }

    fun cancelSelfTimer() {
        selfTimerJob?.cancel()
        selfTimerJob = null
        selfTimerCountdown = 0
    }

    // ===== 间隔拍摄（应用侧定时按快门，不依赖相机菜单） =====
    var intervalRunning by mutableStateOf(false)
        private set
    var intervalProgress by mutableStateOf("")
        private set
    private var intervalJob: Job? = null

    fun startIntervalShooting(intervalSeconds: Int, totalShots: Int) {
        if (intervalRunning) return
        if (!isConnected) { lastHint = "相机未连接，无法开始间隔拍摄"; return }
        val interval = intervalSeconds.coerceIn(1, 3600)
        val total = totalShots.coerceIn(1, 999)
        intervalRunning = true
        intervalProgress = "0 / $total"
        intervalJob = ioScope.launch {
            // 间隔拍摄按「先等一个间隔、再拍第一张」执行：
            // 以前 repeat 里第一轮直接 shoot()，点开始就立刻拍一张，看着像多拍了一张。
            repeat(total) { index ->
                if (!isActive) return@launch
                intervalProgress = "等待第 ${index + 1} 张 · ${interval}s"
                delay(interval * 1000L)
                if (!isActive) return@launch
                withContext(Dispatchers.Main) {
                    shoot()
                    intervalProgress = "${index + 1} / $total"
                }
            }
            withContext(Dispatchers.Main) {
                intervalRunning = false
                intervalProgress = "已完成 $total 张"
            }
        }
    }

    fun stopIntervalShooting() {
        intervalJob?.cancel()
        intervalJob = null
        intervalRunning = false
        intervalProgress = "已停止"
    }

    // ===== 拍摄状态摘要：监看页参数卡直接显示，不再只有 ISO/快门/光圈 =====
    /** 拍摄格式：照片看画质/RAW 压缩，视频看文件类型 + 视频画质。 */
    val captureFormatText: String
        get() = if (effectiveMode == CaptureMode.VIDEO) {
            listOf(valueOf("movieFileType"), valueOf("movieQuality"))
                .filter { it.isNotBlank() && it != "—" && it != "相机未上报" }
                .joinToString(" · ")
                .ifBlank { "—" }
        } else {
            listOf(valueOf("imageQuality"), valueOf("rawCompression"))
                .filter { it.isNotBlank() && it != "—" && it != "相机未上报" }
                .joinToString(" · ")
                .ifBlank { "—" }
        }

    /** 拍摄分辨率：照片看图像尺寸 + 图像区域，视频看画面尺寸。 */
    val captureResolutionText: String
        get() = if (effectiveMode == CaptureMode.VIDEO) {
            valueOf("movieScreenSize").ifBlank { "—" }
        } else {
            listOf(valueOf("imageSize"), valueOf("imageArea"))
                .filter { it.isNotBlank() && it != "—" && it != "相机未上报" }
                .joinToString(" · ")
                .ifBlank { "—" }
        }

    /** 对焦模式：只读展示，不在状态卡里点开，避免和右栏对焦按钮重复。 */
    val focusModeText: String
        get() = valueOf(if (effectiveMode == CaptureMode.VIDEO) "movieFocusMode" else "focusMode")
            .ifBlank { "—" }

    /** 测光模式。 */
    val meteringModeText: String
        get() = valueOf(if (effectiveMode == CaptureMode.VIDEO) "movieMetering" else "metering")
            .ifBlank { "—" }

    fun shoot() {
        val activeMode = effectiveMode
        if (!isConnected) {
            lastHint = "相机未连接，无法拍摄"
            return
        }
        if (usbConnected) {
            if (activeMode == CaptureMode.VIDEO) {
                val next = !usbRecording
                usb.ptp.toggleMovieRecord(next) { ok ->
                    usbRecording = if (ok) next else false
                    lastHint = when {
                        ok && next -> "USB 视频录制开始"
                        ok -> "USB 视频录制停止"
                        else -> "USB 视频录制指令被机身拒绝，请确认相机在视频档"
                    }
                }
            } else {
                usb.ptp.triggerCapture()
                photoCounter += 1
                scheduleGalleryRefresh()
                lastHint = "已发送快门"
            }
            return
        }
        if (activeMode == CaptureMode.VIDEO) {
            // 之前这里读的是界面 mode 而不是 effectiveMode：机顶拨盘已经切到视频档时，
            // mode 仍可能停留在 STILL，点了录制却发出拍照命令，看起来就是“没反应”。
            vm.toggleMovieRecord(!vm.isRecordingVideo)
            lastHint = if (vm.isRecordingVideo) "正在停止视频录制…" else "正在开始视频录制…"
        } else {
            vm.triggerShutter()
            photoCounter += 1
            scheduleGalleryRefresh()
            lastHint = "已发送快门"
        }
    }

    /** 拍完等相机写完卡再刷新图库，否则新照片还没进 GetObjectHandles。 */
    private fun scheduleGalleryRefresh() {
        ioScope.launch {
            kotlinx.coroutines.delay(1800)
            withContext(Dispatchers.Main) {
                when {
                    usbOnly -> loadUsbPhotos()
                    vm.isConnected -> loadCameraPhotos()
                    else -> Unit
                }
            }
        }
    }

    fun autoFocus() {
        if (usbConnected) usb.ptp.triggerAf() else vm.triggerAf()
    }

    fun togglePreview() {
        if (usbConnected) {
            if (usb.ptp.isLiveViewActive.value) usb.ptp.stopLiveView() else usb.ptp.startLiveView()
        } else {
            vm.toggleLiveView()
        }
        previewVisible = !previewVisible
    }

    val isRecordingNow: Boolean
        get() = if (usbConnected) usbRecording else vm.isRecordingVideo

    // ===== 图库：相机内照片（PTP 读取） =====
    val cameraPhotos: List<CameraStorageFile> get() = vm.cameraStoragePhotos

    // 枚举目录很便宜（只回句柄），真正贵的是逐张读 ObjectInfo：一次 4000 张等于连发
    // 4000 条 PTP 事务，机身队列被塞满后属性轮询全部超时，整场会话被判掉线。
    // 所以按页读，下拉再扩大窗口。
    fun loadCameraPhotos(count: Int = DoukPrefs.galleryPageSize, prepareTransfer: Boolean = true) =
        vm.loadStoragePhotos(prepareTransfer = prepareTransfer, count = count.coerceAtMost(600))
    /** 用户主动刷新时才强制重枚举；进图库复用会话内缓存 */
    fun refreshCameraPhotos() = vm.loadStoragePhotos(prepareTransfer = true, force = true)
    val cameraPhotosHasMore: Boolean get() = vm.storageHasMore

    val storageMessage: String get() = vm.storageMessage

    val logs: List<String>
        get() = if (usbConnected) {
            listOf(usb.status.value)
        } else if (ble.phase.value != BleGpsClient.Phase.IDLE) {
            ble.logs.value
        } else vm.logs
}


