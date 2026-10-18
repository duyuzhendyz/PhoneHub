package com.ph.virtualdisplay

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.RectF
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * PhoneHub 副屏测试 · 手机端
 * =============================
 * 连上电脑端的 server.py（默认 5433）后，全屏显示电脑画面，并可用手指直接操控电脑鼠标。
 *
 * 协议（与 pc/server.py 一致）
 * ---------------------------
 * - 画面：`GET /stream` → multipart/x-mixed-replace，每片是一张 JPEG。
 *   这里**自己解析**这个流并用 BitmapFactory 解码，不依赖 WebView 对 MJPEG 的支持。
 * - 操作：`POST /api/mouse`  {x, y, op, delta}，x/y 是**相对画面的归一化坐标(0~1)**，
 *   与分辨率/缩放完全解耦，所以手机横竖屏、画面怎么缩放都不会点偏。
 *
 * 交互
 * ----
 * 单指按下=左键按下，移动=移动，抬起=左键抬起（就是"触摸屏"的手感）；
 * 双指上下滑=滚轮；右下角按钮=右键；返回键=回到连接面板。
 */
class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREF = "second_screen"
        private const val DEFAULT_PORT = 5433
    }

    private lateinit var screenView: ImageView
    private lateinit var connectPanel: ScrollView
    private lateinit var ipInput: EditText
    private lateinit var portInput: EditText
    private lateinit var statusText: TextView
    private lateinit var btnRight: Button
    private lateinit var btnMenu: Button

    private val ui = Handler(Looper.getMainLooper())
    private val mouseExec = Executors.newSingleThreadExecutor()

    @Volatile
    private var running = false

    // 最近一帧：被 deliver 写入，被 UI 线程的 updater 取走后置空
    private var latest: Bitmap? = null

    // 当前手机方向：-1 未设；其余为 ActivityInfo.SCREEN_ORIENTATION_*。
    // 方向跟随「电脑那块屏的内容」而非手握方向：电脑竖屏→手机竖屏、横屏→横屏，内容填满。
    private var curOrient = -1

    private var streamThread: Thread? = null
    private var host = ""
    private var port = DEFAULT_PORT

    /** 最近一次发送的指针位置（归一化），右键按钮要用 */
    private var lastNx = 0.5f
    private var lastNy = 0.5f

    private var twoFinger = false
    private var lastWheelY = 0f

    private val decodeOpts = BitmapFactory.Options().apply {
        inPreferredConfig = Bitmap.Config.RGB_565   // 副屏不需要 alpha，省一半内存
    }

    /** UI 线程每隔 12ms 取最新一帧贴上去 */
    private val updater = object : Runnable {
        override fun run() {
            val b = latest
            if (b != null && !b.isRecycled) {
                screenView.setImageBitmap(b)
                latest = null
            }
            if (running) ui.postDelayed(this, 12)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        screenView = findViewById(R.id.screenView)
        connectPanel = findViewById(R.id.connectPanel)
        ipInput = findViewById(R.id.ipInput)
        portInput = findViewById(R.id.portInput)
        statusText = findViewById(R.id.statusText)
        btnRight = findViewById(R.id.btnRight)
        btnMenu = findViewById(R.id.btnMenu)

        val sp = getSharedPreferences(PREF, Context.MODE_PRIVATE)
        ipInput.setText(sp.getString("ip", ""))
        portInput.setText(sp.getInt("port", DEFAULT_PORT).toString())

        findViewById<Button>(R.id.connectBtn).setOnClickListener { connect() }
        btnRight.setOnClickListener { postMouse(lastNx, lastNy, "right", 0) }
        btnMenu.setOnClickListener { showPanel() }
    }

    // ============================ 连接 / 断开 ============================

    private fun connect() {
        val ip = ipInput.text.toString().trim()
        if (ip.isEmpty()) {
            Toast.makeText(this, "请先填电脑 IP", Toast.LENGTH_SHORT).show()
            return
        }
        port = portInput.text.toString().trim().toIntOrNull() ?: DEFAULT_PORT
        host = ip
        getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("ip", ip).putInt("port", port).apply()

        connectPanel.visibility = View.GONE
        btnRight.visibility = View.VISIBLE
        btnMenu.visibility = View.VISIBLE
        enterImmersive()
        // 副屏要一直亮着
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setStatus("正在连接 $host:$port …")
        startStream()
    }

    /** 回到连接面板并停止接收 */
    private fun showPanel() {
        stopStream()
        curOrient = -1                       // 下次连接重新按首帧方向决定
        if (requestedOrientation != ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED) {
            requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        exitImmersive()
        btnRight.visibility = View.GONE
        btnMenu.visibility = View.GONE
        connectPanel.visibility = View.VISIBLE
        screenView.setImageDrawable(null)
    }

    private fun startStream() {
        if (running) return
        running = true
        ui.post(updater)
        streamThread = Thread {
            while (running) {
                try {
                    readStreamOnce()
                } catch (e: Exception) {
                    if (running) {
                        setStatus("连接中断：${e.javaClass.simpleName} ${e.message ?: ""}\n2 秒后重试…")
                    }
                }
                if (running) {
                    try {
                        Thread.sleep(2000)
                    } catch (e: InterruptedException) {
                        break
                    }
                }
            }
        }.apply {
            isDaemon = true
            name = "ss-stream"
            start()
        }
    }

    private fun stopStream() {
        running = false
        streamThread?.interrupt()
        streamThread = null
        latest = null
    }

    /** 打开 /stream 并一直读到断开 */
    private fun readStreamOnce() {
        val conn = URL("http://$host:$port/stream").openConnection() as HttpURLConnection
        conn.connectTimeout = 5000
        conn.readTimeout = 10000
        conn.useCaches = false
        conn.setRequestProperty("Connection", "keep-alive")
        try {
            val input = BufferedInputStream(conn.inputStream, 1 shl 16)
            setStatus("已连接 $host:$port · 正在接收画面")
            parseMultipart(input)
        } finally {
            try {
                conn.disconnect()
            } catch (e: Exception) {
                // 忽略
            }
        }
    }

    /**
     * 解析 multipart/x-mixed-replace：
     *   --frame\r\n Content-Type: image/jpeg\r\n Content-Length: N\r\n\r\n <N 字节 JPEG>\r\n
     * 用 Content-Length 切帧（比找 SOI/EOI 稳）。
     */
    private fun parseMultipart(input: InputStream) {
        val acc = ByteArrayOutputStream(1 shl 18)
        val tmp = ByteArray(1 shl 16)
        while (running) {
            val n = input.read(tmp)
            if (n < 0) break
            acc.write(tmp, 0, n)
            val data = acc.toByteArray()

            var pos = 0
            while (true) {
                val hEnd = indexOfHeaderEnd(data, pos)
                if (hEnd < 0) break
                val header = String(data, pos, hEnd - pos, Charsets.ISO_8859_1)
                val len = contentLength(header)
                if (len <= 0) {
                    pos = hEnd + 4
                    continue
                }
                val bodyStart = hEnd + 4
                if (data.size < bodyStart + len) break
                deliver(data, bodyStart, len)
                pos = bodyStart + len
            }
            acc.reset()
            if (pos < data.size) acc.write(data, pos, data.size - pos)
            if (acc.size() > (8 shl 20)) acc.reset()   // 兜底，别让缓冲无限涨
        }
    }

    /** 找 \r\n\r\n 的位置 */
    private fun indexOfHeaderEnd(b: ByteArray, from: Int): Int {
        var i = from
        while (i + 3 < b.size) {
            if (b[i] == 13.toByte() && b[i + 1] == 10.toByte() &&
                b[i + 2] == 13.toByte() && b[i + 3] == 10.toByte()
            ) return i
            i++
        }
        return -1
    }

    private fun contentLength(header: String): Int {
        for (line in header.split("\r\n")) {
            val l = line.trim()
            if (l.regionMatches(0, "Content-Length:", 0, 15, ignoreCase = true)) {
                return l.substring(15).trim().toIntOrNull() ?: 0
            }
        }
        return 0
    }

    /**
     * 解出一帧 JPEG 交给 UI 线程显示。
     */
    private fun deliver(data: ByteArray, off: Int, len: Int) {
        val bm = try {
            BitmapFactory.decodeByteArray(data, off, len, decodeOpts)
        } catch (e: Throwable) {
            null
        }
        if (bm == null) return
        latest = bm
        followFrameOrientation(bm.width, bm.height)
    }

    /**
     * 手机方向跟随**画面本身**的宽高，不跟随重力自由旋转，所以你横着拿、竖着拿都只在
     * 「横向画面↔横屏」「纵向画面↔竖屏」之间取舍，不会出现画面转 90° 塞进屏幕的情况。
     *
     * 用 SENSOR_ 前缀：允许 90°/270° 两个横屏朝向之间自由翻转，握着顺手。
     *
     * 只在方向真的变了时才设 requestedOrientation —— 否则每帧都设会不停重建 Surface、
     * 打断正在跑的流线程。Manifest 里 configChanges 留了 orientation|screenSize，
     * 所以转屏不重建 Activity，流线程和界面状态都保住。
     *
     * requestedOrientation 必须在主线程调用（解码发生在后台流线程）。
     */
    private fun followFrameOrientation(fw: Int, fh: Int) {
        if (fw <= 0 || fh <= 0 || fw == fh) return
        val want = if (fw > fh) {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        }
        if (want == curOrient) return
        curOrient = want
        ui.post {
            if (curOrient == want && !isFinishing) {
                setRequestedOrientation(want)
                // 转屏会重贴一次 Immersive（手势条/导航键可能被系统重新弹出）
                screenView.post { enterImmersive() }
            }
        }
    }

    // ============================ 触摸 → 鼠标 ============================

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!running) return super.onTouchEvent(event)
        val rect = imageRect() ?: return true
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                twoFinger = false
                sendTouch("down", event.x, event.y, rect)
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                // 变双指：先松开左键，进入滚动模式
                twoFinger = true
                sendTouch("up", event.x, event.y, rect)
                lastWheelY = (event.getY(0) + event.getY(1)) / 2f
            }
            MotionEvent.ACTION_MOVE -> {
                if (twoFinger && event.pointerCount >= 2) {
                    val y = (event.getY(0) + event.getY(1)) / 2f
                    if (Math.abs(y - lastWheelY) > 8f) {
                        val delta = if (y > lastWheelY) -1 else 1
                        postMouse(lastNx, lastNy, "wheel", delta)
                        lastWheelY = y
                    }
                } else if (!twoFinger) {
                    sendTouch("move", event.x, event.y, rect)
                }
            }
            MotionEvent.ACTION_UP -> {
                if (!twoFinger) sendTouch("up", event.x, event.y, rect)
                twoFinger = false
            }
            MotionEvent.ACTION_CANCEL -> {
                sendTouch("up", event.x, event.y, rect)
                twoFinger = false
            }
        }
        return true
    }

    private fun sendTouch(op: String, vx: Float, vy: Float, r: RectF) {
        // ⚠️ RectF.width()/height() 是**方法**，不是属性（View.getWidth() 才是属性）
        val nx = ((vx - r.left) / r.width()).coerceIn(0f, 1f)
        val ny = ((vy - r.top) / r.height()).coerceIn(0f, 1f)
        lastNx = nx
        lastNy = ny
        postMouse(nx, ny, op, 0)
    }

    /** 画面在 ImageView 里实际显示的区域（fitCenter 会留黑边，必须按它换算） */
    private fun imageRect(): RectF? {
        val d = screenView.drawable ?: return null
        val iw = d.intrinsicWidth
        val ih = d.intrinsicHeight
        if (iw <= 0 || ih <= 0) return null
        val vw = screenView.width.toFloat()
        val vh = screenView.height.toFloat()
        if (vw <= 0f || vh <= 0f) return null
        val s = Math.min(vw / iw, vh / ih)
        val w = iw * s
        val h = ih * s
        val l = (vw - w) / 2f
        val t = (vh - h) / 2f
        return RectF(l, t, l + w, t + h)
    }

    private fun postMouse(nx: Float, ny: Float, op: String, delta: Int) {
        if (host.isEmpty()) return
        val body = JSONObject()
            .put("x", nx.toDouble())
            .put("y", ny.toDouble())
            .put("op", op)
            .put("delta", delta)
            .toString()
        mouseExec.execute {
            try {
                val c = URL("http://$host:$port/api/mouse").openConnection() as HttpURLConnection
                c.requestMethod = "POST"
                c.doOutput = true
                c.connectTimeout = 2000
                c.readTimeout = 2000
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(body.toByteArray()) }
                c.responseCode
                c.inputStream?.use { }
            } catch (e: Exception) {
                // 鼠标事件丢了就丢了，不打扰用户
            }
        }
    }

    // ============================ 全屏 / 状态 ============================

    private fun setStatus(msg: String) {
        ui.post { statusText.text = msg }
    }

    @Suppress("DEPRECATION")
    private fun enterImmersive() {
        window.decorView.systemUiVisibility = (
            View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
                or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                or View.SYSTEM_UI_FLAG_FULLSCREEN
                or View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
            )
    }

    @Suppress("DEPRECATION")
    private fun exitImmersive() {
        window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_VISIBLE
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        // 沉浸式会被系统手势打断，重新聚焦时补回来
        if (hasFocus && running) enterImmersive()
    }

    @Suppress("DEPRECATION")
    override fun onBackPressed() {
        if (running) {
            showPanel()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        running = false
        streamThread?.interrupt()
        mouseExec.shutdownNow()
        super.onDestroy()
    }
}
