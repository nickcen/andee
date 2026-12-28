package net.kuafuai.andee.brain

import android.content.ClipboardManager
import android.content.Context
import android.graphics.PixelFormat
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

internal object ProfileClipboard {
    private val profile = Regex(
        """https://(?:xhslink\.com/o/|www\.xiaohongshu\.com/user/profile/)[A-Za-z0-9_-]{1,128}/?(?:\?[^\s，。]*)?(?=$|[\s，。])""",
    )

    // Android restricts clipboard reads to the focused app. Release focus immediately after this one read.
    fun read(context: Context, since: Long): String? {
        val main = Handler(Looper.getMainLooper())
        val result = CompletableFuture<String?>()
        main.post {
            if (result.isDone) return@post
            val manager = context.getSystemService(WindowManager::class.java)
            val notice = object : TextView(context) {
                override fun onWindowFocusChanged(focused: Boolean) {
                    super.onWindowFocusChanged(focused)
                    if (!focused || result.isDone) return
                    result.complete(runCatching { extract(context, since) }.getOrNull())
                }
            }
            notice.text = "Andee 正在读取刚复制的主页链接"
            notice.setBackgroundColor(0xffeeeeee.toInt())
            notice.setTextColor(0xff222222.toInt())
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT, WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_ALT_FOCUSABLE_IM,
                PixelFormat.TRANSLUCENT,
            ).apply { gravity = Gravity.TOP }
            runCatching { manager.addView(notice, params) }.onFailure { result.complete(null) }
            result.whenComplete { _, _ -> main.post { runCatching { manager.removeViewImmediate(notice) } } }
        }
        return try {
            result.get(1500, TimeUnit.MILLISECONDS)
        } catch (_: java.util.concurrent.TimeoutException) {
            null
        } finally {
            result.complete(null)
        }
    }

    private fun extract(context: Context, since: Long): String? {
        val clip = context.getSystemService(ClipboardManager::class.java).primaryClip ?: return null
        if (clip.description.timestamp < since || clip.itemCount != 1) return null
        val text = clip.getItemAt(0).text ?: return null
        return profile.findAll(text).singleOrNull()?.value
    }
}
