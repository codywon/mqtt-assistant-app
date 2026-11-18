package com.example.util

import android.content.Context
import android.os.Looper
import android.util.Log
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 生产级应用全局崩溃防御与守护中心：
 * 1. 主线程未捕获异常必须立即交由系统默认处理器处理，避免 Looper.loop() 退出后产生冻结僵尸 ANR；
 * 2. 仅针对后台工作线程中已知良性的系统前台服务限制或通知瞬态异常，在记录日志后实施温和降级抑制；
 * 3. 详细输出崩溃日志堆栈，便于排查定位。
 */
object AppCrashProtector {
    private const val TAG = "AppCrashProtector"
    private val isInitialized = AtomicBoolean(false)

    fun init(context: Context) {
        if (!isInitialized.compareAndSet(false, true)) return

        val defaultHandler = Thread.getDefaultUncaughtExceptionHandler()

        Thread.setDefaultUncaughtExceptionHandler { thread, throwable ->
            Log.e(TAG, "Uncaught exception intercepted in thread [${thread.name}]", throwable)

            val isMainThread = try {
                thread === Looper.getMainLooper()?.thread
            } catch (_: Throwable) {
                false
            }
            if (isMainThread) {
                // 主线程异常绝不可吞掉后直接 return，否则 Looper.loop() 已退出会导致界面死锁并引发 ANR
                defaultHandler?.uncaughtException(thread, throwable)
                return@setDefaultUncaughtExceptionHandler
            }

            if (throwable !is Error &&
                (isForegroundServiceRestriction(throwable) || isNotificationSecurityException(throwable))
            ) {
                Log.w(
                    TAG,
                    "Intercepted and suppressed benign background system restriction exception: ${throwable.message}"
                )
                return@setDefaultUncaughtExceptionHandler
            }

            // 对于其它未捕获异常，记录详细日志后交由系统默认处理器处理
            defaultHandler?.uncaughtException(thread, throwable)
        }
        Log.i(TAG, "AppCrashProtector initialized successfully")
    }

    private fun isForegroundServiceRestriction(throwable: Throwable): Boolean {
        val visited = HashSet<Throwable>()
        var current: Throwable? = throwable
        while (current != null && visited.add(current)) {
            val name = current.javaClass.name
            val msg = current.message ?: ""
            if (name.contains("ForegroundServiceStartNotAllowedException") ||
                name.contains("ForegroundServiceDidNotStartInTimeException") ||
                name.contains("CannotPostForegroundServiceNotificationException") ||
                msg.contains("startForegroundService() not allowed") ||
                msg.contains("Context.startForegroundService() did not then call Service.startForeground()") ||
                msg.contains("Starting FGS with type")
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }

    private fun isNotificationSecurityException(throwable: Throwable): Boolean {
        val visited = HashSet<Throwable>()
        var current: Throwable? = throwable
        while (current != null && visited.add(current)) {
            val msg = current.message ?: ""
            if (msg.contains("Bad notification posted") ||
                msg.contains("calling startActivity() from outside of an Activity context requires the FLAG_ACTIVITY_NEW_TASK")
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }
}
