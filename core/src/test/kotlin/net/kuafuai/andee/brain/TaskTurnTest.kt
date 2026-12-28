package net.kuafuai.andee.brain

import com.sun.net.httpserver.HttpServer
import net.kuafuai.andee.config.BrainConfig
import net.kuafuai.andee.config.LifeTools
import net.kuafuai.andee.config.NotebookBook
import net.kuafuai.andee.config.NotebookStore
import net.kuafuai.andee.config.People
import net.kuafuai.andee.config.Selfhood
import net.kuafuai.andee.config.Tasks
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Proxy
import java.net.InetSocketAddress
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * A notification's turn that asks someone else and ends: the device fills in where the task came from (a forged
 * `_source` from the model is thrown away), and a turn that sent something without writing a task down is asked
 * once — not twice — before it ends.
 */
class TaskTurnTest {
    private val requests = mutableListOf<JSONObject>()
    private val dmCalls = mutableListOf<JSONObject>()
    @Volatile private var unavailableOnRequest = 0
    private val book = NotebookBook(object : NotebookStore {
        var s: String? = null
        override fun read() = s
        override fun write(plain: String): Boolean { s = plain; return true }
        override fun wipe() { s = null }
    })
    private val tasks = book.tasks
    private val life = LifeTools(Selfhood(book), People(book), net.kuafuai.andee.wiki.WikiBook(book, emptyMap()), tasks = tasks)

    private fun call(id: String, name: String, args: JSONObject) =
        JSONObject().put("id", id).put("type", "function").put("function", JSONObject().put("name", name).put("arguments", args.toString()))

    /** The model's script: type and send in C群, try to end, get the reminder, open + wait, end; then end again. */
    private val script = mutableListOf(
        listOf(call("c1", "type_text", JSONObject().put("text", "老板，报价多少？")), call("c2", "tap_screen_element", JSONObject())),
        emptyList(),
        listOf(call("c3", "task", JSONObject().put("action", "open").put("what", "小王问报价")
            .put(LifeTools.TASK_SOURCE, JSONObject().put("kind", "user")).put(LifeTools.TASK_UNTRUSTED, false))),
        listOf(call("c4", "task", JSONObject().put("action", "wait").put("id", "T1").put("on", "person").put("name", "老板").put("chat", "C群"))),
        emptyList(),
    )
    private val server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
        createContext("/chat/completions") { ex ->
            val body = JSONObject(String(ex.requestBody.readBytes()))
            val n = synchronized(requests) { requests += body; requests.size }
            if (n == unavailableOnRequest) {
                ex.sendResponseHeaders(503, -1)
                ex.close()
                return@createContext
            }
            val calls = script.getOrElse(n - 1) { emptyList() }
            val publishing = body.getJSONArray("messages").getJSONObject(0).getString("content")
                .startsWith("你是小红书图文发布助手")
            val answer = if (publishing) "发布成功" else "问过老板了，等他回 [END]"
            val msg = JSONObject().put("role", "assistant").put("content", if (calls.isEmpty()) answer else "")
                .apply { if (calls.isNotEmpty()) put("tool_calls", JSONArray(calls)) }
            val out = JSONObject().put("choices", JSONArray().put(JSONObject().put("message", msg)))
                .put("usage", JSONObject().put("prompt_tokens", 1).put("completion_tokens", 1)).toString().toByteArray()
            ex.sendResponseHeaders(200, out.size.toLong())
            ex.responseBody.use { it.write(out) }
        }
        start()
    }
    private val trace = File.createTempFile("trace", "").also { it.delete(); it.mkdirs() }
    private val finals = CountDownLatch(1)
    private val names = mapOf("type_text" to "screen.type", "tap_screen_element" to "screen.tap", "task" to "note.task", "open_url" to "screen.open_url")

    private val host = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(BrainHost::class.java)) { _, m, args ->
        when (m.name) {
            "text" -> (args[0] as BrainText).name
            "locale" -> Locale.ENGLISH
            "maxSteps" -> 10
            "basePrompt" -> LocalPrompt.TEXT
            "persona", "platformPrompt", "notebookIndex", "scenesIndex", "flowsIndex", "pagesIndex", "topicsIndex",
            "gearIndex", "planIndex", "friendsIndex", "agentIndex", "selfIndex", "stageIndex", "wikiIndex", "reviewRecord", "guard" -> ""
            "tasksIndex" -> tasks.indexForPrompt()
            "peopleIndex" -> book.peopleIndex(args?.get(0) as String?)
            "scrollback" -> emptyList<ScrollRow>()
            "toolLists" -> listOf(JSONArray().apply {
                names.keys.forEach { put(JSONObject().put("name", it).put("method", names[it]).put("description", it)
                    .put("parameters", JSONObject().put("type", "object").put("properties", JSONObject()))) }
            })
            "copiedProfileLink" -> "https://xhslink.com/o/test123"
            "methodOf" -> names[args[0]]
            "dispatch" -> when (args[0]) {
                "note.task" -> life.handle("note.task", args[1] as JSONObject)
                "screen.send_comment_dm" -> {
                    dmCalls += args[1] as JSONObject
                    JSONObject().put("status", "UNKNOWN").put("result", "已尝试发送，未确认结果。")
                        .put("error_code", "DM_SEND_UNCONFIRMED")
                }
                else -> JSONObject().put("ok", true)
            }
            "todoStillActive" -> true
            "traceDir" -> trace
            else -> null
        }
    } as BrainHost

    private val brain = LocalBrain(
        BrainConfig(BrainConfig.BRAIN_LOCAL, "key", "http://127.0.0.1:${server.address.port}", "m", false, "low"),
        host, onProgress = {}, onFinal = { finals.countDown() },
    )

    @After fun tearDown() {
        brain.stop()
        server.stop(0)
    }

    @Test fun serverTaskResumesWithSameHistoryAfterModel503() {
        unavailableOnRequest = 2
        script[2] = emptyList()
        val done = CountDownLatch(1)
        var outcome: Pair<String, String?>? = null
        brain.submitServerTask("发布本次图文", taskId = 1, maxSteps = 3, publish = true) { status, result, _ ->
            outcome = status to result
            done.countDown()
        }
        assertTrue(done.await(20, TimeUnit.SECONDS))
        assertEquals("SUCCEEDED" to "发布成功", outcome)
        synchronized(requests) {
            assertEquals(3, requests.size)
            val failedHistory = requests[1].getJSONArray("messages")
            assertEquals(failedHistory.toString(), requests[2].getJSONArray("messages").toString())
            assertEquals("tool", failedHistory.getJSONObject(failedHistory.length() - 1).getString("role"))
        }
    }

    @Test fun publishUsesItsOwnContextAndReturnsTheFirstFinalAnswer() {
        val done = CountDownLatch(1)
        var outcome: Pair<String, String?>? = null
        brain.submitServerTask("发布本次图文", taskId = 1, maxSteps = 10, publish = true) { status, result, _ ->
            outcome = status to result
            done.countDown()
        }

        assertTrue("the publish task did not finish", done.await(20, TimeUnit.SECONDS))
        assertEquals("SUCCEEDED" to "发布成功", outcome)
        synchronized(requests) {
            assertEquals(2, requests.size)
            val first = requests.first()
            val messages = first.getJSONArray("messages")
            assertEquals(2, messages.length())
            assertEquals("发布本次图文", messages.getJSONObject(1).getString("content"))
            val tools = first.getJSONArray("tools")
            val names = (0 until tools.length()).map {
                tools.getJSONObject(it).getJSONObject("function").getString("name")
            }
            assertEquals(setOf("type_text", "tap_screen_element", "fill_publish_editor"), names.toSet())
        }
        assertEquals(1L, finals.count)
    }

    @Test fun collectionReadsCopiedProfileWithoutOpeningIt() {
        script[0] = listOf(call("tap", "tap_screen_element", JSONObject()))
        script[1] = listOf(call("read", "read_profile_link", JSONObject()))
        script[2] = emptyList()
        val done = CountDownLatch(1)
        brain.submitServerTask("【评论采集】", taskId = 4, maxSteps = 3, commentReply = true) { _, _, _ ->
            done.countDown()
        }
        assertTrue(done.await(20, TimeUnit.SECONDS))
        synchronized(requests) {
            val tools = requests.first().getJSONArray("tools")
            val offered = (0 until tools.length()).map {
                tools.getJSONObject(it).getJSONObject("function").getString("name")
            }
            assertTrue("read_profile_link" in offered)
            assertTrue("open_url" !in offered)
            val history = requests.last().getJSONArray("messages")
            val result = history.getJSONObject(history.length() - 1).getString("content")
            assertEquals("https://xhslink.com/o/test123", JSONObject(result).getString("profileUrl"))
        }
    }

    @Test fun nativeDirectMessageReportsUnknownAndStopsAfterOneSendAttempt() {
        val forged = JSONObject().put("nickname", "另一个用户").put("text", "替换文本")
        script[0] = listOf(call("send", "send_comment_dm", forged), call("again", "send_comment_dm", forged))
        val done = CountDownLatch(1)
        var outcome: Triple<String, String?, String?>? = null
        val config = JSONObject().put("nickname", "目标用户").put("text", "备用文本")
        val prompt = "【私信回复】\n调用 send_comment_dm\n配置：$config"
        brain.submitServerTask(prompt, taskId = 67, maxSteps = 5, commentReply = true) { status, result, code ->
            outcome = Triple(status, result, code)
            done.countDown()
        }
        assertTrue(done.await(20, TimeUnit.SECONDS))
        assertEquals(Triple("UNKNOWN", "已尝试发送，未确认结果。", "DM_SEND_UNCONFIRMED"), outcome)
        assertEquals("目标用户", dmCalls.single().getString("nickname"))
        assertEquals("备用文本", dmCalls.single().getString("text"))
        assertEquals(1, synchronized(requests) { requests.size })
    }

    @Test fun directMessageWithoutSendConfirmationReportsFailure() {
        script[0] = emptyList()
        val done = CountDownLatch(1)
        var outcome: String? = null
        brain.submitServerTask("【私信回复】", taskId = 66, maxSteps = 3, commentReply = true) { status, _, errorCode ->
            outcome = status
            assertEquals("DM_SEND_NOT_CONFIRMED", errorCode)
            done.countDown()
        }
        assertTrue(done.await(20, TimeUnit.SECONDS))
        assertEquals("FAILED", outcome)
    }

    @Test fun commentReplyUsesIsolatedContextAndReportsStepLimit() {
        val done = CountDownLatch(1)
        var status: String? = null
        brain.submitServerTask("只检查本轮新评论", taskId = 2, maxSteps = 1, commentReply = true) { outcome, _, _ ->
            status = outcome
            done.countDown()
        }

        assertTrue("the comment task did not finish", done.await(20, TimeUnit.SECONDS))
        assertEquals("STEP_LIMIT", status)
        synchronized(requests) {
            val request = requests.single()
            val messages = request.getJSONArray("messages")
            assertEquals(2, messages.length())
            assertEquals("只检查本轮新评论", messages.getJSONObject(1).getString("content"))
            val tools = request.getJSONArray("tools")
            assertEquals(setOf("type_text", "tap_screen_element", "open_url"), (0 until tools.length()).map {
                tools.getJSONObject(it).getJSONObject("function").getString("name")
            }.toSet())
        }
    }

    @Test fun theDeviceSaysWhereItCameFromAndAsksOnceToWriteItDown() {
        val src = Source.fromNotification(
            JSONObject().put("pkg", "com.tencent.mm").put("app", "微信").put("chat", "group")
                .put("title", "B群").put("latest", "小王: 报价多少？").put("when", 1_800_000_000_000L),
        )
        brain.notified("<<<NOTIFICATION>>> 小王: 报价多少？", src)
        assertTrue("the turn did not finish", finals.await(20, TimeUnit.SECONDS))
        val t = tasks.get("T1")!!
        assertEquals("the model's forged source was replaced", "notify", t.from.kind)
        assertEquals("小王", t.deliverTo.sender)
        assertTrue("a notification's task carries its distrust", t.untrusted)
        assertEquals("waiting", t.status)
        val reminders = synchronized(requests) {
            requests.sumOf { r ->
                val msgs = r.getJSONArray("messages")
                (0 until msgs.length()).count { msgs.getJSONObject(it).opt("content")?.toString()?.startsWith("(device note, not from the user: this turn sent") == true }
            }.let { requests.last().getJSONArray("messages").let { m -> (0 until m.length()).count { m.getJSONObject(it).opt("content")?.toString()?.contains("this turn sent something") == true } } }
        }
        assertEquals("asked once, not on every ending", 1, reminders)
    }
}
