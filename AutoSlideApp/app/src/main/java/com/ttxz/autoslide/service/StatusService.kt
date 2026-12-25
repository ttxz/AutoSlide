package com.ttxz.autoslide.service

import android.app.KeyguardManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.widget.Toast
import androidx.core.app.NotificationCompat
import com.ttxz.autoslide.R
import com.ttxz.autoslide.core.Prefs
import com.ttxz.autoslide.ui.MainActivity

/**
 * 常驻通知：
 *  1) 给用户一个"还活着"的明确状态，被系统清掉时一眼能看出来
 *  2) 前台服务身份本身就是最好的保活手段（配合无障碍服务双保险）
 */
class StatusService : Service() {

    companion object {
        private const val TAG = "AutoSlideStatus"
        const val CHANNEL_ID = "persistent_service"
        const val NOTIFICATION_ID = 1001
        private const val ACTION_START_SLIDE = "com.ttxz.autoslide.action.START_SLIDE"
        private const val ACTION_STOP_SLIDE = "com.ttxz.autoslide.action.STOP_SLIDE"
        const val ACTION_PAUSE_TOGGLE = "com.ttxz.autoslide.action.PAUSE_TOGGLE"
        const val ACTION_EXIT = "com.ttxz.autoslide.action.EXIT_APP"
        /** 旧版通知按钮用的 action，保留只为兼容已发出的通知 */
        const val ACTION_STOP = "com.ttxz.autoslide.action.STOP_STATUS"

        fun start(ctx: Context) {
            // 用户主动退出后，任何地方（含状态回调）都不该再把它拉起来
            if (Prefs.exited(ctx) || SlideAccessibilityService.shuttingDown) return
            val intent = Intent(ctx, StatusService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            } catch (t: Throwable) {
                // 后台启动前台服务被系统拒绝时安静降级，不影响主功能
                Log.w(TAG, "启动常驻通知失败: ${t.message}")
                try {
                    ctx.startService(intent)
                } catch (_: Throwable) {
                }
            }
        }

        fun stop(ctx: Context) {
            try {
                ctx.stopService(Intent(ctx, StatusService::class.java))
            } catch (_: Throwable) {
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIFICATION_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (Prefs.exited(this) || SlideAccessibilityService.shuttingDown || !Prefs.statusNotification(this)) {
            stopSelf(startId)
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_START_SLIDE -> {
                val service = SlideAccessibilityService.instance
                when {
                    service == null -> Toast.makeText(this, R.string.run_need_a11y, Toast.LENGTH_SHORT).show()
                    getSystemService(KeyguardManager::class.java).isKeyguardLocked ->
                        Toast.makeText(this, R.string.status_unlock_first, Toast.LENGTH_SHORT).show()
                    !SlideAccessibilityService.runStatus.value.running -> {
                        // 与首页的“开始”一致，恢复全局自动功能后再运行。
                        if (Prefs.automationPaused(this)) Prefs.setAutomationPaused(this, false)
                        service.startSlide(fromNotification = true)
                    }
                }
            }

            ACTION_STOP_SLIDE -> {
                val service = SlideAccessibilityService.instance
                if (service != null) {
                    if (SlideAccessibilityService.runStatus.value.running) service.stopSlide(reason = "手动停止")
                } else {
                    // 无障碍断线期间也能取消“重连后自动恢复”。
                    Prefs.setRunDesired(this, false)
                    SlideAccessibilityService.setRunStatus(SlideAccessibilityService.RunStatus())
                }
            }

            ACTION_PAUSE_TOGGLE -> {
                val paused = !Prefs.automationPaused(this)
                Prefs.setAutomationPaused(this, paused)
                if (paused) SlideAccessibilityService.instance?.stopSlide(reason = "已暂停所有自动功能")
                SlideAccessibilityService.instance?.refreshPanel()
            }

            ACTION_EXIT, ACTION_STOP -> {
                stopForeground(STOP_FOREGROUND_REMOVE)
                // 通知栏的「退出」= 彻底退出：关无障碍 + 结束进程，不只是关掉这条通知
                AppExit.exit(this, reason = "notification")
                return START_NOT_STICKY
            }
        }
        notifyManager().notify(NOTIFICATION_ID, buildNotification())
        return START_STICKY
    }

    override fun onDestroy() {
        Log.i(TAG, "常驻通知服务已停止")
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { notifyManager().cancel(NOTIFICATION_ID) }
        super.onDestroy()
    }

    private fun createChannel() {
        val nm = notifyManager()
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.status_channel_name),
            NotificationManager.IMPORTANCE_MIN,
        ).apply {
            description = getString(R.string.status_channel_desc)
            setShowBadge(false)
            enableLights(false)
            enableVibration(false)
        }
        nm.createNotificationChannel(channel)
    }

    private fun notifyManager(): NotificationManager =
        getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val paused = Prefs.automationPaused(this)
        val a11yOn = SlideAccessibilityService.instance != null
        val run = SlideAccessibilityService.runStatus.value

        val hasStopReason = run.text.isNotBlank() && run.text != "已停止"
        val status = when {
            paused -> getString(R.string.automation_paused)
            !a11yOn -> if (!run.running && hasStopReason) run.text else getString(R.string.status_a11y_disabled)
            run.running -> run.text
            hasStopReason -> run.text
            else -> getString(R.string.status_idle_stopped)
        }

        // 分离开始、停止指令，防止连点旧按钮时反向切换。
        val canStop = run.running || (!a11yOn && Prefs.runDesired(this))
        val slide = PendingIntent.getService(
            this,
            if (canStop) 4 else 3,
            Intent(this, StatusService::class.java).setAction(if (canStop) ACTION_STOP_SLIDE else ACTION_START_SLIDE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val toggle = PendingIntent.getService(
            this,
            1,
            Intent(this, StatusService::class.java).setAction(ACTION_PAUSE_TOGGLE),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val exit = PendingIntent.getService(
            this,
            2,
            Intent(this, StatusService::class.java).setAction(ACTION_EXIT),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_tile)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(status)
            .setOngoing(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(open)
            .addAction(0, getString(if (canStop) R.string.btn_run_stop else R.string.btn_run_start), slide)
            .addAction(
                0,
                getString(if (paused) R.string.status_resume_all else R.string.status_pause_all),
                toggle,
            )
            .addAction(0, getString(R.string.status_exit), exit)
            .build()
    }
}
