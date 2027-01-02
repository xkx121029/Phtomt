package com.phoneagent.feature.agentapi

import android.content.Context
import com.phoneagent.core.log.AppLog
import com.phoneagent.engine.AgentEngine
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 本机控制 API / ACP 的宿主接线（协议实现全部在 :feature:agentapi，这里只做 Android 侧装配）。
 *
 * 安全边界：
 * - 只绑 127.0.0.1（[MiniHttpServer] 默认 LOOPBACK），外部设备必须经 `adb forward` 才能访问；
 * - 首次启动生成 32 位十六进制 Bearer token 并持久化到 SharedPreferences("agent_api")；
 *   除 /health、/ping 外所有请求必须带 `Authorization: Bearer <token>` 或 `X-API-Key`；
 * - 引擎按需惰性解析：只有真的来了 API 请求才构造 AgentEngine。
 */
object AgentApiHost {
    const val DEFAULT_PORT = 8765

    private const val TAG = "AgentApiHost"
    private const val PREFS = "agent_api"
    private const val KEY_TOKEN = "token"
    private const val TOKEN_BYTES = 16

    private val started = AtomicBoolean(false)

    @Volatile
    private var server: MiniHttpServer? = null

    @Volatile
    private var hub: TaskHub? = null

    @Volatile
    private var boundPort: Int = -1

    /** 启动（幂等）；端口被占用等失败返回 false，不抛异常、不影响主流程 */
    fun ensureStarted(context: Context, engineProvider: () -> AgentEngine, port: Int = DEFAULT_PORT): Boolean =
        synchronized(this) {
            if (started.get()) true else startLocked(context, engineProvider, port)
        }

    private fun startLocked(context: Context, engineProvider: () -> AgentEngine, port: Int): Boolean {
        val secret = token(context)
        val newHub = TaskHub(EngineControlBackend(engineProvider))
        val http = MiniHttpServer(port, AgentApiRouter(newHub, secret))
        if (!http.start()) {
            newHub.close()
            AppLog.w(TAG, "控制 API 启动失败：端口 $port 不可用")
            return false
        }
        hub = newHub
        server = http
        boundPort = http.localPort
        started.set(true)
        // token 打进 logcat 方便 adb 侧取用（仅本机回环可访问，取不到 token 也连不上）
        AppLog.i(TAG, "控制 API 已启动：http://127.0.0.1:${http.localPort}  token=$secret")
        return true
    }

    fun stop() {
        synchronized(this) {
            server?.close()
            server = null
            hub?.close()
            hub = null
            boundPort = -1
            started.set(false)
        }
    }

    fun isRunning(): Boolean = started.get()

    /** 实际监听端口（未启动为 -1） */
    fun port(): Int = boundPort

    /** 读取或生成持久化 token（同一安装保持不变） */
    fun token(context: Context): String {
        val prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val existing = prefs.getString(KEY_TOKEN, null)
        if (!existing.isNullOrBlank()) return existing
        val random = ByteArray(TOKEN_BYTES).also { SecureRandom().nextBytes(it) }
        val generated = random.joinToString("") { byte -> "%02x".format(Locale.ROOT, byte) }
        prefs.edit().putString(KEY_TOKEN, generated).apply()
        return generated
    }
}
