package com.lutcamera.lutcamerapro.ui.douk

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Save
import androidx.compose.material.icons.rounded.Bluetooth
import androidx.compose.material.icons.rounded.Wifi
import androidx.compose.material.icons.rounded.PhotoLibrary
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material.icons.rounded.Tune
import com.lutcamera.lutcamerapro.log.DoukLog
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.kyant.backdrop.backdrops.layerBackdrop
import com.kyant.backdrop.backdrops.rememberLayerBackdrop
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import com.lutcamera.lutcamerapro.network.nikon.ble.DoukBleKeepAliveService
import com.lutcamera.lutcamerapro.network.nikon.ble.BleGpsClient
import com.lutcamera.lutcamerapro.network.nikon.ble.NikonBleRemoteClient
import com.lutcamera.lutcamerapro.ui.screens.connect.nikon.NikonViewModel

private data class DoukTab(val label: String, val route: String, val icon: ImageVector)

@Composable
fun DoukRoot() {
    val context = LocalContext.current
    val vm = remember { NikonViewModel() }
    val usb = remember { DoukUsbConnector(context.applicationContext) }
    val ble = remember { BleGpsClient(context.applicationContext) }
    val bleRemote = remember { NikonBleRemoteClient(context.applicationContext) }
    val state = remember(vm, usb, ble, bleRemote) { DoukState(vm, usb, ble, bleRemote) }

    // USB PTP 的 StateFlow 同步成 Compose 状态，页面才能实时刷新
    val usbConnected by usb.connected.collectAsStateWithLifecycle()
    LaunchedEffect(usbConnected) {
        state.usbConnected = usbConnected
        if (usbConnected) {
            state.refreshUsbBody()
        } else {
            state.usbBattery = null
            state.usbStorage = null
            state.usbIso = null
            state.usbPhotos = emptyList()
        }
    }
    LaunchedEffect(Unit) { usb.connectIfPermitted() }

    // PTP/IP 连接阶段（含失败原因）同步成 Compose 状态，用户能直接看到卡在哪一步
    val ptpStage by vm.connectionStage.collectAsStateWithLifecycle()
    LaunchedEffect(ptpStage) {
        state.connectionStageMirror = ptpStage
    }

    // 相机只给最小能力集时进入“待配对”，把状态同步到页面
    val pairingNeeded by vm.ptpClient.pairingRequired.collectAsStateWithLifecycle()
    LaunchedEffect(pairingNeeded) {
        state.pairingRequired = pairingNeeded
    }

    // 蓝牙 GPS / 蓝牙遥控 / Wi‑Fi / USB 任一路在线就拉前台服务，
    // 防止切到后台被系统冻结或回收；全部断开才停。
    val blePhase by ble.phase.collectAsStateWithLifecycle()
    val bleRemotePhase by bleRemote.phase.collectAsStateWithLifecycle()
    LaunchedEffect(blePhase, bleRemotePhase, state.isConnected) {
        val activeLinks = buildList {
            if (blePhase == BleGpsClient.Phase.READY) add("蓝牙 GPS")
            if (bleRemotePhase == NikonBleRemoteClient.Phase.READY) add("蓝牙遥控")
            if (state.isConnected) add("Wi‑Fi / USB 相机")
        }
        if (activeLinks.isNotEmpty()) {
            DoukBleKeepAliveService.start(context, "正在保持 ${activeLinks.joinToString("、")} 连接")
        } else {
            DoukBleKeepAliveService.stop(context)
        }
    }

    DisposableEffect(vm) {
        onDispose {
            vm.disconnect()
            usb.release()
            ble.dispose()
        }
    }
    val nav = rememberNavController()
    val currentEntry by nav.currentBackStackEntryAsState()
    val currentRoute = currentEntry?.destination?.route
    var showAddDevice by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    // 控制页点最新照片缩略图 → 独立的「相机内」图库整屏，不经过底部 tab
    var showCameraGallery by remember { mutableStateOf(false) }
    // 在图库页再点一次底部「图库」，就把「照片 / 相册」条从底部弹出来
    var gallerySwitchTick by remember { mutableStateOf(0) }
    // 在设备页再点一次底部「设备」，就从底栏位置弹出连接方式卡
    var deviceSwitchTick by remember { mutableStateOf(0) }
    // 设备页显示哪一组服务卡片：蓝牙 / Wi‑Fi|USB。
    // 切换入口是顶部「设备」旁的当前模式胶囊，不再常驻分段按钮。
    var deviceServiceMode by remember { mutableStateOf("wifi") }
    // 运行日志落盘需要 Context；Application 已安装，这里只作为兜底（重复调用无副作用）
    LaunchedEffect(Unit) { DoukLog.install(context) }


    // 机身拨到视频档 / 拨回拍照档时，控制页和监视页一起跟着换参数。
    // 以前只在控制页监听，用户停在监视页拨机身档位时监视页不会切；提到根节点后两页都跟。
    LaunchedEffect(state.detectedVideoMode) {
        val detected = state.detectedVideoMode ?: return@LaunchedEffect
        state.followDetectedMode(detected)
    }

    // 监看面板「接管相机」按钮的亮起状态要和持久化值一致（默认关闭 = 不接管、相机屏幕照常显示）
    LaunchedEffect(state) { state.syncTakeoverFromPref() }

    // 未连接相机时每 30 秒静默扫一次「连接过的设备」，设置里开着自动连接就直接连上
    LaunchedEffect(state) { state.startAutoConnectLoop(context) }
    DisposableEffect(state) {
        onDispose { state.stopAutoConnectLoop() }
    }

    // 蓝牙 GPS 不再随 Wi-Fi 相机自动连接：尼康同一时间只允许一路连接，
    // 自动抢占会导致 BLE 连上又被顶掉，界面反复横跳。需要 GPS 时到设备页手动连一次。

    // Android 13+ 的通知权限：连上相机要拉前台服务，没有这条权限通知不显示，
    // 用户就不知道 app 还在后台跑。放在「第一次真的连上相机」时问，启动时不打扰。
    val notifPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }
    var askedNotification by remember { mutableStateOf(false) }

    // 启动时恢复上次选的外观：主题色 + 深色模式（未选过则跟随系统）
    val systemDark = isSystemInDarkTheme()
    LaunchedEffect(Unit) {
        DoukColors.applyAccent(DoukPrefs.themeColor)
        DoukColors.applyGlass(DoukPrefs.glassEffect)
        DoukColors.applyMaterial(DoukPrefs.materialAlpha, DoukPrefs.materialBlur)
        DoukColors.applyContrast(DoukPrefs.uiContrast)
        state.showBleGpsCard = DoukPrefs.showBleGpsCard
        state.showBleRemoteCard = DoukPrefs.showBleRemoteCard
        when (DoukPrefs.darkMode) {
            "深色" -> DoukColors.applyDark(true)
            "浅色" -> DoukColors.applyDark(false)
            else -> DoukColors.applyDark(systemDark)
        }
        state.showAddDeviceButton = DoukPrefs.showAddDeviceButton
        state.reloadMonitorPrefs()
    }

    // 全屏监视开/关时同步启停相机取景：不开监视就不占着相机的 LiveView 事务。
    // 关键：连接是异步的，用户可能在「未连接」时先进了监视页；只监听 previewFullscreen
    // 会错过连接完成的那一刻，导致监视页一直停在「等待相机画面」的黑屏。
    LaunchedEffect(state.previewFullscreen, state.isConnected) {
        when {
            !state.previewFullscreen -> vm.stopPreview()
            state.isConnected -> vm.startPreview()
        }
    }

    // 「识别到连接过的设备自动连接」交给 DoukState 的自动连接循环：
    // 先扫 300ms 端口确认在线，再直接进 PTP 握手。旧实现在启动时无条件拿历史 IP
    // 做 2×1.5 秒预检，相机不在线时每次冷启动都白等 4 秒，且和自动扫描重复。

    // Wi‑Fi 会话期间用更短的心跳阻止相机待机；断开后恢复默认间隔
    LaunchedEffect(state.isConnected, state.connectMode) {
        state.applyWifiPowerSave()
    }

    // 连上就把这台相机记进「已连接过的设备」，下次开机可自动连
    LaunchedEffect(state.isConnected) {
        if (!state.isConnected) return@LaunchedEffect
        val ip = state.lastTargetIp
        if (ip.isNotBlank()) DoukPrefs.rememberDevice(ip, state.profile.name)
        // 连上 Wi-Fi / USB 后不再自动抢蓝牙：相机同一时间只允许一路连接，
        // 蓝牙 GPS 需要时由设备页「搜索相机蓝牙」手动建立，避免两条链路互相顶掉。

        // 第一次连上时补通知权限：此后拉前台服务，通知才看得见
        if (!askedNotification && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS)
            != PackageManager.PERMISSION_GRANTED
        ) {
            askedNotification = true
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    val overlayHost = remember { DoukOverlayHost() }
    val backdrop = rememberLayerBackdrop()
    CompositionLocalProvider(
        LocalDoukOverlayHost provides overlayHost,
        LocalDoukBackdrop provides backdrop
    ) {
    DoukTheme {
        Surface(
            color = Color.Transparent,
            modifier = Modifier
                .fillMaxSize()
                .background(DoukColors.backgroundBrush)
        ) {
            // layerBackdrop 只挂页面内容这一层：底栏、服务切换条、批量操作卡都是它的兄弟节点、
            // 画在它之后，drawBackdrop 才能取到真正压在下面的内容。
            // （之前把源上移到根层，源里连底栏自己也一起被捕获，糊到的是自己，看着就是一块实色。）
            Box(Modifier.fillMaxSize()) {
            // 背景只负责铺色。
            Box(
                Modifier
                    .fillMaxSize()
                    .background(DoukColors.backgroundBrush)
            )
            if (showAddDevice) {
                // 这两页在主 Scaffold 之外，edge-to-edge 下要自己让开系统栏。
                // 页面上没有悬浮底栏，不做 layerBackdrop，省掉一次全屏 RenderNode 捕获。
                Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                    AddDeviceScreen(
                        state = state,
                        onBack = { showAddDevice = false },
                        onConnected = {
                            showAddDevice = false
                            nav.navigate("control") {
                                launchSingleTop = true
                            }
                        }
                    )
                }
            } else if (showLog) {
                BackHandler { showLog = false }
                Box(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
                    DoukLogScreen(onBack = { showLog = false })
                }
            } else if (showCameraGallery) {
                BackHandler { showCameraGallery = false }
                Box(
                    Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .layerBackdrop(backdrop)
                ) {
                    Box(Modifier.fillMaxSize().background(DoukColors.backgroundBrush))
                    GalleryScreen(state = state, startInCamera = true)
                }
            } else if (state.previewFullscreen) {
                // 全屏监看挂在根层：连底栏一起盖掉，才叫全屏
                BackHandler { state.previewFullscreen = false }
                FullscreenPreview(state)
            } else if (state.showCopyrightSheet) {
                // 版权与 IPTC：独立的设置页，可从机身读入
                BackHandler { state.showCopyrightSheet = false }
                CopyrightScreen(state = state, onBack = { state.showCopyrightSheet = false })
            } else {
                Scaffold(
                    // 让根层 Surface 的渐变一直铺到系统导航条下面；否则 Scaffold 的实色底
                    // 会在底栏和手势条之间切出一条颜色不同的白带。
                    containerColor = Color.Transparent,
                    // 底栏不占 Scaffold 的 bottomBar 槽位：内容一直铺到屏幕最底部，
                    // 滚动时从透明胶囊下面穿过去（胶囊背后的真实模糊才有东西可糊）。
                    // 用户要求的「最下面那块增长一点」由各页自己的收尾间距负责（> 胶囊高度），
                    // 所以滚到最底时最后一块内容会整体越过胶囊，不会被切掉。
                    bottomBar = {}
                ) { padding ->
                    Box(modifier = Modifier.fillMaxSize()) {
                        // 内容只让开顶部状态栏；底部不再让出 100+dp，否则网格/卡片会被裁在胶囊那条线上。
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(top = padding.calculateTopPadding())
                        ) {
                        // 页面内容这层录成 Backdrop 纹理：底栏与浮层都在它上面，
                        // drawBackdrop 才能取到真正压在下面的内容做折射。
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .layerBackdrop(backdrop)
                        ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(DoukColors.backgroundBrush)
                        )
                        NavHost(
                            navController = nav,
                            startDestination = "device",
                            modifier = Modifier.fillMaxSize()
                        ) {
                            composable("device") {
                                DeviceScreen(
                                    state = state,
                                    onAddDevice = { showAddDevice = true },
                                    onOpenControl = { nav.navigate("control") { launchSingleTop = true } },
                                    serviceMode = deviceServiceMode,
                                    onServiceSelect = { deviceServiceMode = it },
                                    switchTick = deviceSwitchTick,
                                    onSwitchConsumed = { deviceSwitchTick = 0 }
                                )
                            }
                            composable("control") {
                                ControlScreen(
                                    state = state,
                                    onBack = { nav.popBackStack() },
                                    onOpenCameraGallery = { showCameraGallery = true }
                                )
                            }
                            composable("gallery") {
                                GalleryScreen(
                                    state = state,
                                    switchTick = gallerySwitchTick,
                                    onSwitchConsumed = { gallerySwitchTick = 0 }
                                )
                            }
                            composable("settings") {
                                DoukSettingsScreen(state = state)
                            }
                        }
                        }
                        }
                        // 看图/编辑器/详情是盖在 Activity 上的独立 Dialog，
                        // 底栏本体留在下面只会在 2780–2880 露出投影和圆角边。
                        // 打开这些覆盖层时整条底栏不参与组合树。
                        if (!ViewerChrome.open && !EditorChrome.open && !DetailChrome.open) {
                        Column(
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .fillMaxWidth()
                        ) {
                            // 图库多选的批量操作卡：贴在底栏正上方（不再塞在图库页底部）
                            if (state.gallerySelCount > 0 && state.gallerySelKind.isNotBlank()) {
                                val pill = RoundedCornerShape(percent = 50)
                                val isDelete = state.gallerySelKind == "delete"
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 18.dp, vertical = 4.dp)
                                        .clip(pill)
                                        .doukCardSurface(pill)
                                        .clickable(enabled = !state.galleryBulkBusy) { state.requestGalleryBulk() }
                                        .padding(horizontal = 18.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.Center
                                ) {
                                    Icon(
                                        if (isDelete) Icons.Rounded.Delete else Icons.Rounded.Save,
                                        contentDescription = null,
                                        tint = if (isDelete) Color(0xFFE5484D) else DoukColors.accent,
                                        modifier = Modifier.size(18.dp)
                                    )
                                    Spacer(Modifier.width(8.dp))
                                    Text(
                                        when {
                                            state.galleryBulkBusy -> if (isDelete) "正在删除…" else "正在保存…"
                                            isDelete -> "删除选中 ${state.gallerySelCount} 张"
                                            else -> "保存选中 ${state.gallerySelCount} 张到应用相册"
                                        },
                                        fontSize = 14.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = if (isDelete) Color(0xFFE5484D) else DoukColors.accent
                                    )
                                }
                            }
                            DoukBottomBar(
                                nav = nav,
                                state = state,
                                onGalleryReselect = { gallerySwitchTick++ },
                                onDeviceReselect = { deviceSwitchTick++ },
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                        }
                    }
                }
            }
            // 保护文件导入确认：设备页有一份，这里补一份全局的。
            // 用户连上相机后通常停在控制/图库页，只在设备页弹的话确认框永远看不到，
            // 自动导入就一直卡在「等待确认」上，表现就是保护文件从来不导入。
            if (state.lockedImportPrompt && currentRoute != "device") {
                val onlyNew = DoukPrefs.lockedNewOnly
                DoukAlertDialog(
                    onDismissRequest = { state.dismissLockedImport() },
                    title = {
                        Text(
                            if (onlyNew) "导入连接后新增的 ${state.lockedPromptCount} 个保护文件？"
                            else "导入相机里 ${state.lockedPromptCount} 个保护文件？"
                        )
                    },
                    text = {
                        Text(
                            if (onlyNew) "只导入本次连接相机之后新拍、并且已在机身上设为保护的文件；旧文件不会重复导入。"
                            else "把相机里已设为保护的文件逐张保存到手机，图片大小、格式、视频与保存位置都按「保护文件」里的设置。"
                        )
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { state.confirmLockedImport() }
                        ) { Text("开始导入", color = DoukColors.accent) }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { state.dismissLockedImport() }
                        ) { Text("暂不", color = DoukColors.textSecondary) }
                    }
                )
            }
            // 导入时手动选择地点：只在「导入时选择地点」打开、且照片本身没有 GPS 时出现。
            state.vm.manualGpsPrompt?.let { initial ->
                var latText by remember(initial) {
                    mutableStateOf(String.format(java.util.Locale.US, "%.6f", initial.first))
                }
                var lonText by remember(initial) {
                    mutableStateOf(String.format(java.util.Locale.US, "%.6f", initial.second))
                }
                val lat = latText.trim().toDoubleOrNull()
                val lon = lonText.trim().toDoubleOrNull()
                val valid = lat != null && lon != null &&
                    lat in -90.0..90.0 && lon in -180.0..180.0
                DoukAlertDialog(
                    onDismissRequest = { state.vm.dismissManualGps() },
                    title = { Text("这批照片写入哪个地点？") },
                    text = {
                        Column {
                            Text(
                                "本次有 ${state.vm.manualGpsCount} 张照片没有定位。默认填入手机当前定位，也可以改成你要的地点坐标。",
                                fontSize = 13.sp,
                                lineHeight = 19.sp,
                                color = DoukColors.textSecondary
                            )
                            Spacer(Modifier.height(12.dp))
                            androidx.compose.material3.OutlinedTextField(
                                value = latText,
                                onValueChange = { latText = it },
                                label = { Text("纬度") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                            Spacer(Modifier.height(8.dp))
                            androidx.compose.material3.OutlinedTextField(
                                value = lonText,
                                onValueChange = { lonText = it },
                                label = { Text("经度") },
                                singleLine = true,
                                modifier = Modifier.fillMaxWidth()
                            )
                        }
                    },
                    confirmButton = {
                        androidx.compose.material3.TextButton(
                            enabled = valid,
                            onClick = { state.vm.confirmManualGps(lat!!, lon!!) }
                        ) { Text("写入这批照片", color = DoukColors.accent) }
                    },
                    dismissButton = {
                        androidx.compose.material3.TextButton(
                            onClick = { state.vm.dismissManualGps() }
                        ) { Text("这次不写", color = DoukColors.textSecondary) }
                    }
                )
            }
            // 编辑器打开时把 base 整屏铺成编辑器画布色，顶部的状态栏/空隙
            // 就和编辑器标题栏无缝接上，不再透出图库日期。
            if (EditorChrome.open) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0xFFEFEAE2))
                )
            }
            // 看图页打开时，Dialog 窗口在部分 ROM 上无法真正铺进状态栏；
            // 在根布局最上层补色，盖住透出的图库浅灰，也让日期渐变看起来从屏幕最顶部开始。
            // 编辑器是浅色界面，用编辑器自己的浅色底盖住，避免白图标压黑底。
            if (ViewerChrome.open || EditorChrome.open) {
                val chromeTopColor = if (EditorChrome.open) Color(0xFFEFEAE2) else Color.Black
                val chromeBottomColor = if (EditorChrome.open) Color(0xFFFFFDF9) else Color.Black
                Box(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .fillMaxWidth()
                        .height(WindowInsets.statusBars.asPaddingValues().calculateTopPadding())
                        .background(chromeTopColor)
                )
                // 部分 ROM 上 navigationBars inset 会是 0，Dialog / Activity 窗口都会在
                // 手势条那里少掉一截，底部仍露出图库的缩略图。这里固定铺够 120dp，
                // 把「窗口底边到屏幕底边」这一整段直接压成纯色。
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .fillMaxWidth()
                        .height(120.dp)
                        .background(chromeBottomColor)
                )
            }
            // 所有页面级浮层统一在根 Box 的最后一层绘制：位于底栏之上，
            // 但不在 layerBackdrop 源里面，Backdrop 可以安全地折射页面背景。
            overlayHost.content?.let { overlay ->
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .zIndex(30f)
                ) {
                    overlay()
                }
            }
            }
        }
    }
    }
}

@Composable
private fun DoukBottomBar(
    nav: androidx.navigation.NavHostController,
    state: DoukState,
    modifier: Modifier = Modifier,
    onGalleryReselect: () -> Unit = {},
    onDeviceReselect: () -> Unit = {}
) {
    val tabs = listOf(
        DoukTab("设备", "device", Icons.Rounded.CameraAlt),
        DoukTab("控制", "control", Icons.Rounded.Tune),
        DoukTab("图库", "gallery", Icons.Rounded.PhotoLibrary),
        DoukTab("设置", "settings", Icons.Rounded.Settings)
    )
    val entry by nav.currentBackStackEntryAsState()
    val current = entry?.destination

    // 真正的悬浮胶囊：四角留白、整条圆角，浮在页面内容上方。
    // 系统导航条的安全区由外层 Scaffold 的 padding 让开，这里不再重复加。
    val pill = RoundedCornerShape(percent = 50)
    Box(
        modifier = modifier
            .fillMaxWidth()
            .padding(start = 18.dp, end = 18.dp, top = 10.dp, bottom = 12.dp)
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                // 玻璃启用时由 drawBackdrop 内部画阴影，这里不再叠外层 shadow，避免双层投影
                .then(
                    if (DoukColors.glass) Modifier
                    // 20dp 的投影会在手势条上方压出一圈灰带，看起来像另一块底板；
                    // 收到 12dp，只保留胶囊边缘的一点点浮起感。
                    else Modifier.shadow(12.dp, pill, clip = false)
                )
                // drawBackdrop 自带形状裁剪；外层再 clip 会把 Backdrop 的阴影一起裁掉
                .then(if (DoukColors.glass) Modifier else Modifier.clip(pill))
                // 玻璃开启时不再垫 96% 实色底，否则真实模糊会被整块盖住；
                // 底栏背后的页面文字/图标由 hazeChild 直接高斯模糊。
                .then(
                    if (DoukColors.glass) Modifier
                    else Modifier.background(DoukColors.surface, pill)
                )
                .then(
                    if (DoukColors.glass) Modifier.doukGlassDock(pill)
                    else Modifier.doukCardSurface(pill)
                )
                .padding(horizontal = 8.dp, vertical = 8.dp),
        ) {
            // 选中态的玻璃胶囊不再各自贴在 tab 上，而是一整块在底栏里滑动。
            // 弹簧用略低阻尼，换页时有一点点“液体追上手指”的过冲，但不会晃。
            val tabWidth = maxWidth / tabs.size.toFloat()
            val selectedIndex = tabs.indexOfFirst { tab ->
                current?.hierarchy?.any { it.route == tab.route } == true
            }
            val indicatorOffset by animateDpAsState(
                targetValue = if (selectedIndex >= 0) tabWidth * selectedIndex.toFloat() else 0.dp,
                animationSpec = spring(
                    dampingRatio = 0.72f,
                    stiffness = Spring.StiffnessMediumLow
                ),
                label = "dockIndicator"
            )
            if (selectedIndex >= 0) {
                Box(
                    modifier = Modifier
                        .offset(x = indicatorOffset)
                        .width(tabWidth)
                        .height(58.dp)
                        .clip(pill)
                        .background(
                            DoukColors.accent.copy(alpha = if (DoukColors.glass) 0.13f else 0.10f),
                            pill
                        )
                        .border(
                            1.dp,
                            DoukColors.accent.copy(alpha = if (DoukColors.glass) 0.24f else 0.18f),
                            pill
                        )
                )
            }
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(58.dp),
                horizontalArrangement = Arrangement.SpaceAround,
                verticalAlignment = Alignment.CenterVertically
            ) {
                tabs.forEach { tab ->
                    val selected = current?.hierarchy?.any { it.route == tab.route } == true
                    val iconScale by animateFloatAsState(
                        targetValue = if (selected) 1.06f else 0.94f,
                        animationSpec = spring(
                            dampingRatio = 0.62f,
                            stiffness = Spring.StiffnessMedium
                        ),
                        label = "dockIconScale"
                    )
                    val iconTint by animateColorAsState(
                        targetValue = if (selected) DoukColors.accent
                        else if (DoukColors.glass) DoukColors.textPrimary else DoukColors.textTertiary,
                        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                        label = "dockIconTint"
                    )
                    val labelTint by animateColorAsState(
                        targetValue = if (selected) DoukColors.accent
                        else if (DoukColors.glass) DoukColors.textPrimary else DoukColors.textSecondary,
                        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                        label = "dockLabelTint"
                    )
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .clip(pill)
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null
                            ) {
                                // 已经停在这一页、又点的是「图库」，就弹「照片 / 相册」选择条
                                if (selected && tab.route == "gallery") {
                                    onGalleryReselect()
                                } else if (selected && tab.route == "device") {
                                    // 设备页再点一次「设备」：从底栏弹出连接方式卡
                                    onDeviceReselect()
                                } else if (tab.route == "device") {
                                    // 「设备」是起始页：如果 restoreState，会把上次停在 control 的状态一起还原，
                                    // 表现就是点设备标签却回到控制页（有时像“设备页打不开”）。
                                    nav.navigate("device") {
                                        popUpTo(nav.graph.findStartDestination().id) { inclusive = false }
                                        launchSingleTop = true
                                        restoreState = false
                                    }
                                } else {
                                    nav.navigate(tab.route) {
                                        popUpTo(nav.graph.findStartDestination().id) { saveState = true }
                                        launchSingleTop = true
                                        restoreState = true
                                    }
                                }
                            }
                            .padding(vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally
                    ) {
                        Icon(
                            imageVector = tab.icon,
                            contentDescription = tab.label,
                            tint = iconTint,
                            modifier = Modifier
                                .size(22.dp)
                                .graphicsLayer {
                                    scaleX = iconScale
                                    scaleY = iconScale
                                }
                        )
                        Spacer(modifier = Modifier.height(3.dp))
                        Text(
                            text = tab.label,
                            style = DoukType.tab,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = labelTint,
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier.padding(bottom = 1.dp)
                        )
                    }
                }
            }
        }
    }
}




