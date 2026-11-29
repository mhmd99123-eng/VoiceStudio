package com.voicestudio.local

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import java.util.concurrent.CancellationException
import java.util.concurrent.Executors

class StudioJob(private val progress: (String) -> Unit) {
    @Volatile private var cancelled = false
    private var cancelHook: (() -> Unit)? = null

    var onCancel: (() -> Unit)?
        @Synchronized get() = cancelHook
        @Synchronized set(value) {
            cancelHook = value
            if (cancelled) value?.invoke()
        }

    @Synchronized fun cancel() {
        cancelled = true
        cancelHook?.invoke()
    }

    fun check() { if (cancelled) throw CancellationException() }
    fun report(message: String) = progress(message)
}

object StudioWork {
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private var active: StudioJob? = null
    private var pending: ((Context, StudioJob) -> String)? = null
    private var service: StudioService? = null
    var observer: ((Boolean, String) -> Unit)? = null
    var message = ""
        private set
    val busy get() = active != null
    private var engine: Synthesis? = null
    private val release = Runnable { if (!busy) worker.execute { releaseEngine() } }

    internal fun engine(context: Context): Synthesis = engine ?: Synthesis(context).also { engine = it }

    internal fun releaseEngine() {
        engine?.close()
        engine = null
    }

    fun start(context: Context, operation: (Context, StudioJob) -> String) {
        if (busy) return
        active = StudioJob { update -> main.post { if (busy) status(update) } }
        pending = operation
        main.removeCallbacks(release)
        status("جاري التحضير…")
        try {
            context.startForegroundService(Intent(context, StudioService::class.java))
        } catch (_: Exception) {
            active = null
            pending = null
            status("تعذر بدء العملية في الخلفية")
        }
    }

    fun cancel() {
        val job = active ?: return
        status("جاري الإلغاء…")
        // Terminating a native call or disconnecting a download can block.
        Thread({ job.cancel() }, "voice-cancel").start()
    }

    internal fun enter(current: StudioService) {
        val task = pending ?: return
        val job = active ?: return
        pending = null
        service = current
        val context = current.applicationContext
        worker.execute {
            val result = try {
                job.check()
                task(context, job)
            } catch (_: CancellationException) {
                "تم الإلغاء"
            } catch (error: Exception) {
                try {
                    job.check()
                    "تعذر التنفيذ · " + (error.localizedMessage ?: error.javaClass.simpleName).take(180)
                } catch (_: CancellationException) {
                    "تم الإلغاء"
                }
            } catch (_: LinkageError) {
                "تعذر تحميل محرك الصوت لهذه المعمارية"
            } catch (_: OutOfMemoryError) {
                runCatching(::releaseEngine)
                "ذاكرة الجهاز غير كافية لهذا النموذج"
            }
            main.post {
                active = null
                service = null
                current.stopForeground(Service.STOP_FOREGROUND_REMOVE)
                current.stopSelf()
                status(result)
                main.postDelayed(release, 90_000)
            }
        }
    }

    private fun status(value: String) {
        message = value
        observer?.invoke(busy, value)
        service?.notifyProgress(value)
    }
}

class StudioService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == "cancel") {
            StudioWork.cancel()
            if (!StudioWork.busy) stopSelf(startId)
            return START_NOT_STICKY
        }
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(NotificationChannel("studio", "عمليات الاستوديو", NotificationManager.IMPORTANCE_LOW))
        startForeground(20, notification(StudioWork.message))
        if (StudioWork.busy) StudioWork.enter(this) else stopSelf(startId)
        return START_NOT_STICKY
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        StudioWork.cancel()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf(startId)
    }

    internal fun notifyProgress(message: String) {
        getSystemService(NotificationManager::class.java).notify(20, notification(message))
    }

    private fun notification(message: String): Notification {
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        val cancel = PendingIntent.getService(this, 0, Intent(this, StudioService::class.java).setAction("cancel"), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, "studio")
            .setContentTitle("VoiceStudio AI")
            .setContentText(message)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "إلغاء", cancel).build())
            .build()
    }
}

data class SpeechSettings(val speed: Float = 1f, val pitch: Float = 0f, val pause: Int = 160,
                          val dialect: Boolean = true, val diacritize: Boolean = true,
                          val trim: Boolean = true, val normalize: Boolean = true,
                          val dictionary: String = "")

internal fun Context.coolEnough(job: StudioJob) {
    val power = getSystemService(PowerManager::class.java)
    if (Build.VERSION.SDK_INT >= 29 && power.currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
        job.report("التوليد متوقف مؤقتًا حتى يبرد الجهاز")
        repeat(30) {
            job.check()
            Thread.sleep(1_000)
            if (power.currentThermalStatus < PowerManager.THERMAL_STATUS_SEVERE) return
        }
        error("حرارة الجهاز مرتفعة. حاول مرة ثانية بعد ما يبرد")
    }
}
