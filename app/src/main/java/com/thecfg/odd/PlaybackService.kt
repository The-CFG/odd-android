package com.thecfg.odd

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * 재생·작업 중에 프로세스를 붙잡아 두는 포그라운드 서비스. 엔진 자체는 OddCore 가 갖고 있고,
 * 이 서비스는 알림을 띄우며 작업이 끝나면(잠깐 여유를 두고) 스스로 내려간다.
 */
class PlaybackService : Service() {
    private var scope: CoroutineScope? = null

    private data class Info(val active: Boolean, val title: String, val text: String, val type: Int)

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "재생·작업 상태", NotificationManager.IMPORTANCE_LOW))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val core = OddCore.existing()
        // startForegroundService 후 5초 안에 startForeground 를 부르지 않으면 앱이 종료되므로 먼저 호출한다
        enter(Info(true, "TheODDer", "", typeDataSync()))
        if (core == null) { leave(null); return START_NOT_STICKY }
        scope?.cancel()
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
        scope = s
        s.launch {
            combine(core.engine.ui, core.image.ui) { e, i -> describe(e, i.job) }
                .distinctUntilChanged()
                .collectLatest { info ->
                    if (info.active) enter(info)
                    else {
                        delay(3000)          // 곡 사이 같은 짧은 공백에는 서비스를 내리지 않는다
                        leave(core)
                    }
                }
        }
        return START_NOT_STICKY
    }

    private fun typeDataSync(): Int =
        if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0

    private fun describe(e: UiState, imgJob: JobUi?): Info {
        val job = e.job ?: imgJob
        if (job != null) return Info(true, job.label, "${job.pct}%", typeDataSync())
        val cur = e.cur ?: return Info(false, "", "", 0)
        val idx = e.tracks.indexOfFirst { it.no == cur }
        val title = e.titles.getOrNull(idx)?.takeIf { it.isNotBlank() } ?: "트랙 $cur"
        val sub = listOf(e.album, e.artist).filter { it.isNotBlank() }.joinToString(" · ")
        val text = (if (e.paused) "일시정지" else "재생 중") + if (sub.isNotEmpty()) " · $sub" else ""
        val type = if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK else 0
        return Info(true, title, text, type)
    }

    private fun enter(info: Info) {
        val open = PendingIntent.getActivity(
            this, 0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val n: Notification = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_odd)
            .setContentTitle(info.title)
            .setContentText(info.text)
            .setContentIntent(open)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) startForeground(ID, n, info.type) else startForeground(ID, n)
    }

    private fun leave(core: OddCore?) {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
        if (core != null && !core.activityAlive && !core.isActive()) OddCore.shutdown()
    }

    /** Android 15: dataSync 서비스는 시간 제한이 있어 시스템이 부르면 내려간다 */
    override fun onTimeout(startId: Int, fgsType: Int) {
        leave(OddCore.existing())
    }

    override fun onDestroy() {
        scope?.cancel()
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "playback"
        private const val ID = 1
    }
}
