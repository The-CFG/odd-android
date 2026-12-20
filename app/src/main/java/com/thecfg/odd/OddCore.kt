package com.thecfg.odd

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbManager
import android.os.Build
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

private const val ACTION_PERM = "com.thecfg.odd.USB_PERMISSION"

private fun Intent.usbDevice(): UsbDevice? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
    else @Suppress("DEPRECATION") getParcelableExtra(UsbManager.EXTRA_DEVICE)

/**
 * 화면(Activity)과 무관하게 사는 앱의 핵심부: 설정, 엔진, USB 연결.
 * 프로세스에 하나만 있고, 재생·작업 중에는 PlaybackService(포그라운드 서비스)가 프로세스를 붙잡아 둔다.
 */
class OddCore private constructor(private val app: Context) {
    val cfg = Settings(app)
    val engine = OddEngine(app, cfg)
    val image = ImageEngine(app, cfg, engine)

    /** 화면 상단 상태 문구 */
    var status by mutableStateOf("ODD를 USB로 연결해 주세요")
        private set

    /** 화면이 떠 있는 동안 true — 서비스가 끝날 때 코어를 함께 정리할지 판단 */
    @Volatile var activityAlive = false

    private val usb = app.getSystemService(Context.USB_SERVICE) as UsbManager
    private var conn: UsbDeviceConnection? = null
    private var current: UsbDevice? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    /** 재생 중이거나 작업(리핑·덤프·복사 등)이 진행 중인가 */
    val activeFlow: Flow<Boolean> =
        combine(engine.ui, image.ui) { e, i -> e.cur != null || e.job != null || i.job != null }.distinctUntilChanged()

    fun isActive(): Boolean = engine.ui.value.let { it.cur != null || it.job != null } || image.ui.value.job != null

    /** 지금 실제로 소리가 나거나 작업이 도는 중인가 (일시정지는 제외) */
    fun isRunning(): Boolean =
        engine.ui.value.let { (it.cur != null && !it.paused) || it.job != null } || image.ui.value.job != null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, i: Intent) {
            when (i.action) {
                ACTION_PERM -> {
                    val d = i.usbDevice()
                    if (i.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false) && d != null) open(d)
                    else report("USB 권한이 거부됐어요", true)
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> scan()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    val d = i.usbDevice()
                    if (d != null && d.deviceName == current?.deviceName) detach()
                }
            }
        }
    }

    init {
        val f = IntentFilter().apply {
            addAction(ACTION_PERM)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(app, receiver, f, ContextCompat.RECEIVER_NOT_EXPORTED)
        scope.launch { activeFlow.collect { if (it) startService() } }
    }

    private fun startService() {
        try {
            ContextCompat.startForegroundService(app, Intent(app, PlaybackService::class.java))
        } catch (e: Exception) {
            AppLog.w("백그라운드 재생 서비스를 시작하지 못했어요: ${e.message}")
        }
    }

    /** 상태 문구를 바꾸고, 바뀐 경우에만 로그에 남긴다 (onResume 반복 스캔 방지) */
    private fun report(msg: String, warn: Boolean = false) {
        if (msg == status) return
        status = msg
        if (warn) AppLog.w(msg) else AppLog.i(msg)
    }

    fun scan() {
        if (current != null) return
        val dev = usb.deviceList.values.firstOrNull { findMsc(it) != null }
        if (dev == null) { report("ODD가 감지되지 않았어요. 허브를 쓰면 허브와 ODD 전원도 확인하세요.", true); return }
        if (usb.hasPermission(dev)) open(dev)
        else {
            report("USB 권한 팝업에서 '허용'을 눌러 주세요", false)
            val pi = PendingIntent.getBroadcast(app, 0, Intent(ACTION_PERM).setPackage(app.packageName), PendingIntent.FLAG_MUTABLE)
            usb.requestPermission(dev, pi)
        }
    }

    private fun open(dev: UsbDevice) {
        if (current != null) return
        val m = findMsc(dev) ?: return
        val c = usb.openDevice(dev) ?: run { report("USB 장치를 열지 못했어요", true); return }
        if (!c.claimInterface(m.intf, true)) { c.close(); report("USB 인터페이스를 점유하지 못했어요", true); return }
        conn = c
        current = dev
        engine.attach(Bot(c, m.epIn, m.epOut))
    }

    private fun detach() {
        val had = current != null
        engine.detach()
        conn?.close()
        conn = null
        current = null
        if (had) report("ODD 연결이 끊어졌어요. 다시 연결해 주세요.")
    }

    private fun release() {
        scope.cancel()
        runCatching { app.unregisterReceiver(receiver) }
        detach()
        image.release()
        engine.release()
        runCatching { app.stopService(Intent(app, PlaybackService::class.java)) }
    }

    companion object {
        @Volatile private var inst: OddCore? = null

        fun get(ctx: Context): OddCore =
            inst ?: synchronized(this) { inst ?: OddCore(ctx.applicationContext).also { inst = it } }

        fun existing(): OddCore? = inst

        /** 완전히 정리한다 (재생·작업이 없고 화면도 없을 때) */
        fun shutdown() {
            synchronized(this) { inst?.release(); inst = null }
        }
    }
}
