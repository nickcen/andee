package net.kuafuai.andee.screen

import android.os.SystemClock
import android.util.Log
import org.json.JSONObject

internal class DirectMessageSender(private val screen: ScreenController) {
    private data class Element(
        val id: String, val clickable: Boolean, val kind: String, val label: String,
        val x: Int, val y: Int, val depth: Int,
    )

    private val elementLine = Regex("""^(\s*)(e\d+)(\*)?\|([^|]+)\|(.*)\|\[(\d+),(\d+)]$""")
    private val successLabels = setOf("发送成功", "分享成功")
    private val emptyFavorites = setOf("暂无收藏", "暂无收藏笔记", "还没有收藏", "还没有收藏笔记", "暂无收藏的笔记", "暂无笔记")

    fun send(nickname: String, fallbackText: String): JSONObject {
        var attempted = false
        var stage = "verify_recipient"
        fun fail(code: String) = outcome("FAILED", "私信流程在发送前停止。", code)
        try {
            if (nickname.isBlank()) return fail("DM_RECIPIENT_UNCONFIRMED")
            var elements = await { composer(it, nickname) != null } ?: return fail("DM_RECIPIENT_UNCONFIRMED")
            val composer = composer(elements, nickname) ?: return fail("DM_RECIPIENT_UNCONFIRMED")
            val before = outgoingRows(elements)
            val previousLabels = elements.map { it.label }.toSet()
            val shareAction = elements.singleOrNull {
                it.clickable && it.label == "分享笔记" && it.y > 550
            }
            if (shareAction == null) {
                // This build leaves the add button unlabeled. Match its slot beside the verified composer.
                fun addButton(page: List<Element>, input: Element) = page.filter {
                    it.clickable && it.x in 870..925 && kotlin.math.abs(it.y - input.y) <= 30 &&
                        (it.label in setOf("+", "＋", "更多功能") ||
                            it.kind == "ImageView" && (it.label.isEmpty() || it.label.startsWith("#")))
                }.singleOrNull()
                stage = "tap_add"
                val add = addButton(elements, composer) ?: return fail("DM_ADD_BUTTON_UNAVAILABLE")
                try {
                    tap(add)
                } catch (_: ScreenController.LiveElementChanged) {
                    // No gesture was sent. Re-read the chat and verify the recipient before retrying.
                    Log.w("AndeeRedbookRun", "phase=dm stage=tap_add retry=live_element_changed")
                    elements = read()
                    val input = composer(elements, nickname) ?: return fail("DM_RECIPIENT_UNCONFIRMED")
                    if (elements.none { it.clickable && it.label == "分享笔记" && it.y > 550 }) {
                        tap(addButton(elements, input) ?: return fail("DM_ADD_BUTTON_UNAVAILABLE"))
                    }
                }
            }
            elements = await { page ->
                composer(page, nickname) != null && page.any {
                    it.clickable && it.label == "分享笔记" && it.y > 550
                }
            } ?: return fail("DM_SHARE_MENU_UNAVAILABLE")
            val share = elements.singleOrNull { it.clickable && it.label == "分享笔记" && it.y > 550 }
                ?: return fail("DM_SHARE_MENU_UNAVAILABLE")
            stage = "tap_share"
            tap(share)
            elements = await(::isPicker) ?: return fail("DM_NOTE_PICKER_UNAVAILABLE")
            stage = "tap_favorites"
            elements.singleOrNull { it.clickable && it.label == "收藏" && it.y < 250 }?.let(::tap)

            elements = await { page ->
                isFavorites(page) && (firstNote(page) != null || isEmpty(page))
            } ?: return fail("DM_FAVORITES_UNCONFIRMED")

            val first = firstNote(elements)
            val sendButton: Element
            val sharedNote = first != null
            if (first != null) {
                if (elements.any { it.clickable && it.label.startsWith("发送") }) {
                    return fail("DM_NOTE_SELECTION_UNCONFIRMED")
                }
                stage = "tap_first_note"
                tap(first)
                elements = await { page ->
                    isFavorites(page) && page.any { it.clickable && it.label in setOf("发送(1)", "发送（1）") }
                } ?: return fail("DM_NOTE_SELECTION_UNCONFIRMED")
                sendButton = elements.singleOrNull { it.clickable && it.label in setOf("发送(1)", "发送（1）") }
                    ?: return fail("DM_NOTE_SELECTION_UNCONFIRMED")
            } else {
                if (!isEmpty(elements) || fallbackText.isBlank()) return fail("DM_FAVORITES_EMPTY")
                stage = "restore_composer"
                if (!screen.globalAction("back").optBoolean("performed")) return fail("DM_COMPOSER_UNAVAILABLE")
                elements = await { composer(it, nickname) != null } ?: return fail("DM_COMPOSER_UNAVAILABLE")
                val field = composer(elements, nickname) ?: return fail("DM_COMPOSER_UNAVAILABLE")
                if (field.label !in setOf("", "发消息…", "发消息", "发消息...", "输入消息")) {
                    return fail("DM_COMPOSER_NOT_EMPTY")
                }
                stage = "focus_composer"
                tap(field)
                if (composer(read(), nickname) == null) return fail("DM_RECIPIENT_UNCONFIRMED")
                stage = "enter_fallback"
                if (!screen.typeText(fallbackText, null).optBoolean("performed")) return fail("DM_TEXT_INPUT_FAILED")
                elements = await { page ->
                    val input = composer(page, nickname)
                    input != null && input.label == fallbackText && textSend(page, input) != null
                } ?: return fail("DM_TEXT_INPUT_UNCONFIRMED")
                val input = composer(elements, nickname) ?: return fail("DM_RECIPIENT_UNCONFIRMED")
                sendButton = textSend(elements, input) ?: return fail("DM_SEND_BUTTON_UNAVAILABLE")
            }

            attempted = true
            stage = "tap_send"
            tap(sendButton)
            stage = "verify_send"
            val confirmed = await { page ->
                val rows = outgoingRows(page)
                composer(page, nickname) != null && (page.any { it.label in successLabels && it.label !in previousLabels } ||
                    rows.isNotEmpty() && rows.first() !in before &&
                        (before.firstOrNull() in rows.drop(1) || page.any { it.label == "刚刚" }))
            }
            return if (confirmed != null)
                outcome("SUCCEEDED", if (sharedNote) "已发送收藏中的第一篇笔记。" else "已发送备用文本。")
            else outcome("UNKNOWN", "已尝试发送，未确认结果。", "DM_SEND_UNCONFIRMED")
        } catch (e: Exception) {
            // Do not log exception messages: they can contain screen or input text.
            Log.w("AndeeRedbookRun", "phase=dm stage=$stage exception=${e.javaClass.simpleName} at=${e.stackTrace.firstOrNull()}")
            return if (attempted) outcome("UNKNOWN", "已尝试发送，未确认结果。", "DM_SEND_UNCONFIRMED")
            else fail("DM_SCREEN_ACTION_FAILED")
        }
    }

    private fun read(): List<Element> {
        val dump = screen.dumpUiTree(withShot = false)
        if (dump.optString("pkg") != "com.xingin.xhs") return emptyList()
        return dump.optString("elements").lineSequence().mapNotNull { line ->
            val match = elementLine.matchEntire(line) ?: return@mapNotNull null
            val (indent, id, click, kind, label, x, y) = match.destructured
            Element(id, click.isNotEmpty(), kind, label, x.toInt(), y.toInt(), indent.length)
        }.toList()
    }

    private fun await(matches: (List<Element>) -> Boolean): List<Element>? {
        val deadline = SystemClock.uptimeMillis() + 3_500
        do {
            val page = read()
            if (matches(page)) return page
            Thread.sleep(250)
        } while (SystemClock.uptimeMillis() < deadline)
        return null
    }

    private fun tap(element: Element) {
        check(!Thread.currentThread().isInterrupted)
        val delivered = screen.tapLiveByEid(element.id).optBoolean("tap_delivered")
        if (!delivered) Log.w("AndeeRedbookRun", "phase=dm eid=${element.id} tapDelivered=false")
        check(delivered)
    }

    private fun composer(page: List<Element>, nickname: String): Element? {
        if (page.count { it.kind == "TextView" && it.label == nickname && it.y < 110 } != 1) return null
        return page.singleOrNull { it.kind == "EditText" && it.y > 450 }
    }

    private fun textSend(page: List<Element>, input: Element): Element? =
        page.singleOrNull { it.clickable && it.label == "发送" && it.x > input.x && kotlin.math.abs(it.y - input.y) <= 30 }

    private fun isPicker(page: List<Element>): Boolean =
        page.any { it.label == "分享笔记" && it.y < 110 } && page.any { it.label == "收藏" && it.y < 250 }

    private fun isFavorites(page: List<Element>): Boolean =
        isPicker(page) && page.any { it.clickable && it.label == "点赞" && it.y < 250 } &&
            page.none { it.clickable && it.label == "收藏" && it.y < 250 }

    private fun isEmpty(page: List<Element>): Boolean =
        page.any { it.label in emptyFavorites && it.y in 230..870 }

    private fun firstNote(page: List<Element>): Element? {
        val list = page.indexOfFirst { it.kind == "RecyclerView" && it.y > 250 }
        if (list < 0) return null
        val rows = page.drop(list + 1).takeWhile { it.depth > page[list].depth }
        val card = rows.firstOrNull()?.takeIf { it.clickable && it.kind == "FrameLayout" } ?: return null
        val children = rows.drop(1).takeWhile { it.depth > card.depth }
        return card.takeIf {
            children.any { it.kind == "ImageView" } &&
                children.any { it.kind == "TextView" && it.label.isNotBlank() && !it.label.startsWith("#") }
        }
    }

    private fun outgoingRows(page: List<Element>): List<List<String>> {
        val list = page.indexOfFirst { it.kind == "RecyclerView" }
        if (list < 0) return emptyList()
        val children = page.drop(list + 1).takeWhile { it.depth > page[list].depth }
        return children.indices.filter { children[it].depth == page[list].depth + 2 }
            .sortedByDescending { children[it].y }.mapNotNull { i ->
            val row = children.drop(i + 1).takeWhile { it.depth > children[i].depth }
            if (row.none { it.kind == "ImageView" && it.x >= 880 }) return@mapNotNull null
            row.filter { it.kind == "TextView" && it.x > 500 && it.label.isNotBlank() && !it.label.startsWith("#") }
                .map { it.label }.takeIf { it.isNotEmpty() }
        }
    }

    private fun outcome(status: String, result: String, errorCode: String? = null) =
        JSONObject().put("status", status).put("result", result).put("error_code", errorCode ?: JSONObject.NULL)
}
