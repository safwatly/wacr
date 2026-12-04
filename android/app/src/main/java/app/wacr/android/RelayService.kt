package app.wacr.android

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.service.notification.NotificationListenerService
import android.util.Log
import app.wacr.core.CommandJournal
import app.wacr.core.CommandLoop
import app.wacr.core.FileJournalStore
import app.wacr.core.HttpCommandTransport
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit

/** Keeps the process alive: local API, webhook queue drain, and a watchdog that rebinds a killed listener. */
class RelayService : Service() {
    private var server: ApiServer? = null
    private var timer: ScheduledExecutorService? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startInForeground()
        if (intent?.action == ACTION_RESTART) stopServer()
        startServer()
        if (timer == null) {
            timer = Executors.newSingleThreadScheduledExecutor().also {
                it.scheduleWithFixedDelay({ tick() }, 5, 30, TimeUnit.SECONDS)
            }
        }
        startCommandLoop()
        return START_STICKY
    }

    private fun tick() {
        val r = Relay.get(this)
        try {
            r.kick()
            if (!r.listenerConnected && AndroidBackend.notificationAccess(this)) {
                NotificationListenerService.requestRebind(ComponentName(this, WaNotificationListener::class.java))
            }
        } catch (e: Exception) {
            Log.w(Relay.TAG, "watchdog", e)
        }
    }

    private fun startServer() {
        if (server?.isAlive == true) return
        val r = Relay.get(this)
        try {
            server = ApiServer(r.config.bindHost, r.config.port, r.router).also { it.start(30_000, false) }
            lastServerError = null
        } catch (e: Exception) {
            lastServerError = "${e.javaClass.simpleName}: ${e.message}"
            Log.e(Relay.TAG, "api server failed to start", e)
        }
    }

    private fun stopServer() {
        server?.stop()
        server = null
    }

    override fun onDestroy() {
        commandLoop?.requestStop()
        stopServer()
        timer?.shutdownNow()
        timer = null
        super.onDestroy()
    }

    private fun startCommandLoop() {
        synchronized(RelayService::class.java) {
            if (commandThread?.isAlive == true) return
            val r = Relay.get(this)
            val loop = CommandLoop(
                baseUrl = { r.config.relayUrl },
                token = { r.config.token },
                router = r.router,
                transport = HttpCommandTransport { r.config.relayUrl },
                journal = CommandJournal(FileJournalStore(File(filesDir, "command-journal.json")), { System.currentTimeMillis() }),
                onStatus = { commandStatus = it },
                sleep = { Thread.sleep(it) },
                random = { Math.random() },
            )
            commandLoop = loop
            commandThread = Thread({ loop.run() }, "wacr-commands").apply {
                isDaemon = true
                start()
            }
        }
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "wacr relay", NotificationManager.IMPORTANCE_LOW))
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, CHANNEL)
            .setContentTitle("wacr relay running")
            .setContentText("Local API, command relay, and WhatsApp listener")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, n)
        }
    }

    companion object {
        const val CHANNEL = "wacr"
        const val ACTION_RESTART = "app.wacr.RESTART"
        @Volatile var lastServerError: String? = null
        @Volatile var commandStatus: String = ""
        @Volatile private var commandLoop: CommandLoop? = null
        private var commandThread: Thread? = null

        fun start(ctx: Context, restart: Boolean = false) {
            val i = Intent(ctx, RelayService::class.java)
            if (restart) i.action = ACTION_RESTART
            ctx.startForegroundService(i)
        }
    }
}
