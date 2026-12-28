package net.kuafuai.andee.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.text.Editable
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.method.PasswordTransformationMethod
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import net.kuafuai.andee.R
import net.kuafuai.andee.config.VoiceConfig
import net.kuafuai.andee.net.RedbookTaskClient
import net.kuafuai.andee.device.SelfCheck
import net.kuafuai.andee.i18n.AppLocale
import net.kuafuai.andee.ui.ball.Action
import net.kuafuai.andee.ui.ball.BallLooks
import net.kuafuai.andee.ui.ball.EmotionBallTextureView
import net.kuafuai.andee.ui.ball.Mood

/** First-run setup, showing only permissions and configuration still needed. */
class OnboardingUi(
    private val context: Context,
    private val host: FrameLayout,
    private val onOpenFinding: (SelfCheck.Finding) -> Unit,
    private val onSaveModel: (Map<String, String>) -> Unit,
    private val onComplete: () -> Unit,
) {
    private var lctx: Context = AppLocale.wrap(context)
    private var root: View? = null
    private var paintedPage: OnboardingState.Page? = null
    private var paintedGate: String? = null

    /** Persistent across pages: a GL context per page would be a flicker per tap. */
    private var ball: EmotionBallTextureView? = null

    /** The page's face; while a line plays it rides on SPEAKING as the emotion. */
    private var face: Mood = Mood.CALM

    /** Every pending beat of the current page's scene; cleared on each render. */
    private val beats = Handler(Looper.getMainLooper())
    private val motion: Boolean get() = ValueAnimator.areAnimatorsEnabled()

    private var selectedAssistant = OnboardingState.assistantName(context)
    private var customAssistantDraft = ""
    private var userNameDraft = OnboardingState.userName(context)

    fun show() {
        if (root != null) return
        // Use Andee's own look during setup, without modifying the saved look.
        // Not saved — the user's pick comes back in [destroy].
        BallLooks.requestByName("andee")
        ball = EmotionBallTextureView(context).apply {
            alpha = 0f
            elevation = dp(24).toFloat()
        }
        host.addView(
            ball,
            FrameLayout.LayoutParams(dp(BALL_DP), dp(BALL_DP), Gravity.TOP or Gravity.CENTER_HORIZONTAL),
        )
        render(animated = false)
    }

    /** Re-read system state after returning from a permission or browser trip. */
    fun refresh() {
        val page = normalizePage()
        val gate = if (page == OnboardingState.Page.PERMISSIONS) nextMissing()?.id else null
        if (page != paintedPage || gate != paintedGate) {
            // A gate that was showing and is not any more was just granted out
            // in Settings. That is the moment the user did something for it.
            justGranted = paintedPage == OnboardingState.Page.PERMISSIONS && paintedGate != null
            render(animated = true)
            justGranted = false
        }
    }

    private var justGranted = false

    /** The host is going to the background (a Settings trip): stop talking. */
    fun pause() {
    }

    fun destroy() {
        BallLooks.requestByName(VoiceConfig.ballLook(context))
        beats.removeCallbacksAndMessages(null)
        root?.animate()?.cancel()
        root?.let { host.removeView(it) }
        root = null
        ball?.let { host.removeView(it) }
        ball = null
    }

    // ---- Page routing -------------------------------------------------------

    private fun normalizePage(): OnboardingState.Page {
        var page = OnboardingState.page(context)
        while (true) {
            page = when {
                page == OnboardingState.Page.PERMISSIONS && nextMissing() == null -> {
                    OnboardingState.setPage(context, OnboardingState.Page.MODEL)
                    OnboardingState.Page.MODEL
                }

                page == OnboardingState.Page.MODEL && modelReady() -> {
                    OnboardingState.setPage(context, OnboardingState.Page.MEET)
                    OnboardingState.Page.MEET
                }

                else -> return page
            }
        }
    }

    private fun advance(to: OnboardingState.Page) {
        OnboardingState.setPage(context, to)
        render(animated = true)
    }

    /**
     * The setup steps still to show: any of [REQUIRED_GATES] the checklist does
     * not call OK, minus the ones the user skipped. Only [SKIPPABLE] ones can
     * be skipped; without the overlay there is no Andee to come back to.
     */
    private fun requiredMissing(): List<SelfCheck.Finding> {
        val byId = SelfCheck.local(context).associateBy { it.id }
        val skipped = OnboardingState.skipped(context)
        return REQUIRED_GATES.mapNotNull { id ->
            byId[id]?.takeIf { SelfCheck.needsAttention(it) && id !in skipped }
        }
    }

    private fun nextMissing(): SelfCheck.Finding? = requiredMissing().firstOrNull()

    private fun modelReady(): Boolean {
        val config = VoiceConfig.current(context)
        if (net.kuafuai.andee.net.RedbookTaskClient.validCredentials(
                config["redbook_endpoint"].orEmpty(), config["redbook_key"].orEmpty())) return true
        val brain = VoiceConfig.brainConfig(context)
        return if (brain.isLocal) brain.apiKey.isNotBlank()
        else VoiceConfig.hubConfig(context).url.isNotBlank()
    }

    private fun render(animated: Boolean) {
        lctx = AppLocale.wrap(context)
        beats.removeCallbacksAndMessages(null)
        val page = normalizePage()
        val gate = if (page == OnboardingState.Page.PERMISSIONS) nextMissing() else null
        if (justGranted) celebrate()
        val next = buildRoot(page, gate)
        val old = root
        root = next
        paintedPage = page
        paintedGate = gate?.id

        host.addView(next, FrameLayout.LayoutParams(MATCH, MATCH))
        ball?.bringToFront()
        if (old == null || !animated) {
            old?.let { host.removeView(it) }
            Glass.enter(next)
            return
        }

        old.isClickable = false
        next.alpha = 0f
        next.translationX = dp(18).toFloat()
        next.animate()
            .alpha(1f)
            .translationX(0f)
            .setDuration(260)
            .setInterpolator(Glass.EASE)
            .start()
        old.animate()
            .alpha(0f)
            .translationX(-dp(10).toFloat())
            .setDuration(150)
            .setInterpolator(Glass.EASE_IN)
            .withEndAction { runCatching { host.removeView(old) } }
            .start()
    }

    // ---- Shared frame -------------------------------------------------------

    private fun buildRoot(page: OnboardingState.Page, gate: SelfCheck.Finding?): View {
        // The top padding leaves room for the part of the ball above the card.
        val outer = FrameLayout(context).apply {
            isClickable = true
            setPadding(dp(12), dp(14 + BALL_ABOVE_DP), dp(12), dp(14))
        }
        val (screenW, screenH) = Glass.usableSize(context)
        val cardWidth = minOf(dp(590), screenW - dp(24))
        val cardHeight = minOf(dp(790), screenH - dp(28 + BALL_ABOVE_DP))
        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(22), dp(18), dp(22), dp(18))
            background = Glass.card(context, dp(30), frosted = true)
            clipToOutline = true
            elevation = dp(16).toFloat()
        }
        outer.addView(
            card,
            FrameLayout.LayoutParams(cardWidth, cardHeight, Gravity.CENTER),
        )
        // The model/name pages open the IME. The Activity is adjustResize, but
        // this card has a deliberate tablet cap rather than MATCH_PARENT, so it
        // also has to follow the resized stage or its footer would be centred
        // below the keyboard. On a normal frame this is a no-op.
        outer.addOnLayoutChangeListener { _, _, top, _, bottom, _, _, _, _ ->
            val available = (bottom - top - outer.paddingTop - outer.paddingBottom).coerceAtLeast(dp(280))
            val target = minOf(cardHeight, available)
            val lp = card.layoutParams
            if (lp.height != target) {
                lp.height = target
                card.layoutParams = lp
            }
        }
        // The ball rides the card's top edge, wherever the keyboard put it.
        // Its centre sits just above the edge, so it reads as perched, not pasted.
        card.addOnLayoutChangeListener { _, _, top, _, _, _, _, _, _ ->
            val b = ball ?: return@addOnLayoutChangeListener
            b.translationY = (outer.top + top - dp(BALL_DP) / 2 - dp(BALL_LIFT_DP)).toFloat()
            if (b.alpha == 0f) b.animate().alpha(1f).setDuration(320).setInterpolator(Glass.EASE).start()
        }

        card.addView(topRail(page), LinearLayout.LayoutParams(MATCH, WRAP))

        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(30), 0, dp(10))
        }
        val scroll = ScrollView(context).apply {
            isFillViewport = true
            clipToPadding = false
            overScrollMode = View.OVER_SCROLL_NEVER
            addView(body, ViewGroup.LayoutParams(MATCH, WRAP))
        }
        card.addView(scroll, LinearLayout.LayoutParams(MATCH, 0, 1f))

        val footer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        card.addView(footer, LinearLayout.LayoutParams(MATCH, WRAP))

        when (page) {
            OnboardingState.Page.PERMISSIONS -> permission(body, footer, requireNotNull(gate))
            OnboardingState.Page.MODEL -> model(body, footer)
            OnboardingState.Page.MEET -> meet(body, footer)
            OnboardingState.Page.READY -> ready(body, footer)
        }
        return outer
    }

    private fun topRail(page: OnboardingState.Page): View = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        addView(TextView(context).apply {
            text = "ANDEE"
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.CAPTION)
            setTextColor(Color.parseColor(Glass.TITLE))
            setTypeface(typeface, Typeface.BOLD)
            letterSpacing = 0.18f
        })
        addView(View(context), LinearLayout.LayoutParams(0, 1, 1f))
        val current = page.ordinal
        OnboardingState.Page.entries.forEachIndexed { index, _ ->
            addView(View(context).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.RECTANGLE
                    cornerRadius = dp(4).toFloat()
                    setColor(
                        Color.parseColor(
                            when {
                                index == current -> Glass.ACCENT
                                index < current -> Glass.OK
                                else -> Glass.HAIRLINE
                            },
                        ),
                    )
                }
            }, LinearLayout.LayoutParams(if (index == current) dp(24) else dp(6), dp(6)).apply {
                marginStart = dp(6)
            })
        }
    }

    // ---- Adaptive setup -----------------------------------------------------

    private fun permission(
        body: LinearLayout,
        footer: LinearLayout,
        finding: SelfCheck.Finding,
    ) {
        val remaining = requiredMissing().size + if (modelReady()) 0 else 1
        val title: Int
        val copy: Int
        val action: Int
        when (finding.id) {
            "overlay" -> {
                title = R.string.onboarding_permission_overlay_title
                copy = R.string.onboarding_permission_overlay_body
                action = R.string.onboarding_permission_overlay_action
            }

            "accessibility" -> {
                title = R.string.onboarding_permission_accessibility_title
                copy = R.string.onboarding_permission_accessibility_body
                action = R.string.onboarding_permission_accessibility_action
            }

            else -> {
                title = R.string.onboarding_permission_microphone_title
                copy = R.string.onboarding_permission_microphone_body
                action = R.string.onboarding_permission_microphone_action
            }
        }
        // Listening for the microphone; waiting on the user for the others.
        if (!justGranted) mood(
            when (finding.id) {
                "microphone" -> Mood.LISTENING
                "accessibility" -> Mood.HOLDING
                else -> Mood.CURIOUS
            },
        )
        body.addView(badge(lctx.getString(R.string.onboarding_setup_badge, remaining)))
        body.addView(headline(lctx.getString(title)), spacedParams(12))
        body.addView(bodyCopy(lctx.getString(copy)), spacedParams(10))
        body.addView(
            infoStrip("✓", lctx.getString(R.string.onboarding_setup_skip_note), Glass.OK),
            spacedParams(18),
        )
        body.addView(panel().apply {
            addView(label(lctx.getString(R.string.onboarding_permission_safety_title), Glass.TITLE, bold = true))
            addView(bodyCopy(lctx.getString(R.string.onboarding_permission_safety_body)).apply {
                setPadding(0, dp(6), 0, 0)
            })
        }, spacedParams(12))
        footer.addView(primaryButton(lctx.getString(action)) { onOpenFinding(finding) })
        // Accessibility and the microphone each cost a capability, not Andee:
        // say what is lost, and let the user go on without it.
        val skipNote = when (finding.id) {
            "accessibility" -> R.string.onboarding_skip_accessibility_note
            "microphone" -> R.string.onboarding_skip_microphone_note
            else -> null
        }
        if (skipNote != null && finding.id in SKIPPABLE) {
            footer.addView(textLink(lctx.getString(R.string.onboarding_permission_skip)) {
                OnboardingState.skip(context, finding.id)
                render(animated = true)
            }.apply { gravity = Gravity.CENTER }, LinearLayout.LayoutParams(MATCH, WRAP))
            footer.addView(bodyCopy(lctx.getString(skipNote)).apply {
                gravity = Gravity.CENTER
                setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.CAPTION)
            }, LinearLayout.LayoutParams(MATCH, WRAP))
        }
    }

    // ---- Model --------------------------------------------------------------

    private fun model(body: LinearLayout, footer: LinearLayout) {
        if (!justGranted) mood(Mood.THINKING)
        pageHeader(body, R.string.onboarding_model_badge, R.string.redbook_settings, R.string.redbook_setup_body)

        val saved = VoiceConfig.current(context)
        val redbook = panel()
        val savedEndpoint = saved["redbook_endpoint"].orEmpty()
        val accountKey = input("", saved["redbook_key"].orEmpty(), "").apply {
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        }
        body.addView(redbook, spacedParams(12))
        val status = errorLabel()
        body.addView(status, spacedParams(8))

        val modelPanel = panel().apply { visibility = View.GONE }
        val base = input("", "", "").apply { keyListener = null }
        val apiKey = input("", "", "", secret = true).apply {
            keyListener = null
            transformationMethod = android.text.method.PasswordTransformationMethod.getInstance()
        }
        val name = input("", "", "").apply { keyListener = null }
        modelPanel.addView(fieldBlock(lctx.getString(R.string.settings_llm_base_url), base), spacedParams(8))
        modelPanel.addView(fieldBlock(lctx.getString(R.string.settings_llm_api_key), apiKey), spacedParams(8))
        modelPanel.addView(fieldBlock(lctx.getString(R.string.settings_llm_model), name), spacedParams(8))
        body.addView(modelPanel, spacedParams(12))

        var loadedFor: Pair<String, String>? = null
        var loadedSetup: RedbookTaskClient.Setup? = null
        var loading = false
        val serverPicker = RedbookServerPicker(context, lctx, savedEndpoint) {
            accountKey.setText("")
            loadedFor = null
            loadedSetup = null
            apiKey.setText("")
            modelPanel.visibility = View.GONE
            status.visibility = View.GONE
        }
        if (savedEndpoint != serverPicker.endpoint) accountKey.setText("")
        redbook.addView(fieldBlock(lctx.getString(R.string.redbook_server_address), serverPicker), spacedParams(8))
        redbook.addView(fieldBlock(lctx.getString(R.string.redbook_key), accountKey), spacedParams(8))
        fun credentials() = serverPicker.endpoint to accountKey.text.toString().trim()
        fun showError(id: Int) {
            status.text = lctx.getString(id)
            status.visibility = View.VISIBLE
        }

        redbook.addView(primaryButton(lctx.getString(R.string.redbook_load_config)) {
            if (loading) return@primaryButton
            val (server, key) = credentials()
            if (!RedbookTaskClient.isPairingCode(key) && !RedbookTaskClient.validCredentials(server, key)) {
                showError(R.string.redbook_invalid_setup_address)
                return@primaryButton
            }
            loading = true
            loadedFor = null
            loadedSetup = null
            apiKey.setText("")
            modelPanel.visibility = View.GONE
            showError(R.string.redbook_loading_config)
            RedbookTaskClient.loadSetup(server, key, Handler(Looper.getMainLooper())) { setup ->
                loading = false
                if (!redbook.isAttachedToWindow) return@loadSetup
                if (setup == null || credentials() != (server to key)) {
                    showError(R.string.redbook_load_failed)
                    return@loadSetup
                }
                base.setText(setup.model.baseUrl)
                apiKey.setText(setup.model.apiKey)
                name.setText(setup.model.model)
                accountKey.setText(setup.key)
                loadedFor = server to setup.key
                loadedSetup = setup
                status.visibility = View.GONE
                modelPanel.visibility = View.VISIBLE
            }
        }, spacedParams(12))

        footer.addView(primaryButton(lctx.getString(R.string.onboarding_model_save)) {
            val (server, key) = credentials()
            val setup = loadedSetup
            if (setup == null || loadedFor != (server to key)) {
                showError(R.string.redbook_load_required)
                return@primaryButton
            }
            RedbookTaskClient.cacheModel(context, server, setup.key, setup.model)
            onSaveModel(mapOf("brain" to VoiceConfig.BRAIN_LOCAL, "redbook_endpoint" to server, "redbook_key" to setup.key))
            advance(OnboardingState.Page.MEET)
        })
    }

    private fun meet(body: LinearLayout, footer: LinearLayout) {
        if (!justGranted) {
            mood(Mood.WAVE)
            beat(400) { ball?.greet() }
        }
        pageHeader(
            body,
            R.string.onboarding_meet_badge,
            R.string.onboarding_meet_title,
            R.string.onboarding_meet_body,
        )
        body.addView(sectionLabel(lctx.getString(R.string.onboarding_meet_assistant)), spacedParams(18))

        val andy = lctx.getString(R.string.onboarding_meet_andy)
        if (selectedAssistant != "Andee" && selectedAssistant != andy && selectedAssistant.isNotBlank()) {
            customAssistantDraft = selectedAssistant
            selectedAssistant = OTHER
        }
        val optionRow = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL }
        val optionViews = mutableListOf<Pair<String, TextView>>()
        fun addOption(value: String, label: String) {
            val view = choicePill(label, selectedAssistant == value)
            optionViews += value to view
            optionRow.addView(view, LinearLayout.LayoutParams(0, WRAP, 1f).apply {
                if (optionViews.size > 1) marginStart = dp(7)
            })
        }
        addOption("Andee", "Andee")
        addOption(andy, andy)
        addOption(OTHER, lctx.getString(R.string.onboarding_meet_other))
        body.addView(optionRow, spacedParams(8))

        val customName = input("", customAssistantDraft, lctx.getString(R.string.onboarding_meet_custom_hint))
        customName.visibility = if (selectedAssistant == OTHER) View.VISIBLE else View.GONE
        body.addView(customName, spacedParams(8))
        optionViews.forEach { (value, view) ->
            view.setOnClickListener {
                selectedAssistant = value
                optionViews.forEach { (v, cell) -> setChoiceSelected(cell, v == value) }
                customName.visibility = if (value == OTHER) View.VISIBLE else View.GONE
                if (value == OTHER) customName.requestFocus()
            }
        }

        body.addView(sectionLabel(lctx.getString(R.string.onboarding_meet_user)), spacedParams(18))
        val userName = input("", userNameDraft, lctx.getString(R.string.onboarding_meet_user_hint))
        body.addView(userName, spacedParams(8))
        // It leans in while a name is being typed and nods once it has one.
        val listen = NameListener(Mood.CURIOUS)
        userName.addTextChangedListener(listen)
        customName.addTextChangedListener(listen)
        val error = errorLabel()
        body.addView(error, spacedParams(8))

        footer.addView(primaryButton(lctx.getString(R.string.onboarding_meet_continue)) {
            val assistant = if (selectedAssistant == OTHER) customName.text?.toString().orEmpty().trim()
            else selectedAssistant
            val user = userName.text?.toString().orEmpty().trim()
            customAssistantDraft = customName.text?.toString().orEmpty()
            userNameDraft = user
            if (assistant.isBlank() || user.isBlank()) {
                error.text = lctx.getString(R.string.onboarding_meet_name_required)
                error.visibility = View.VISIBLE
                mood(Mood.CONCERNED)
                return@primaryButton
            }
            OnboardingState.saveNames(context, assistant, user)
            advance(OnboardingState.Page.READY)
        })
    }

    private fun ready(body: LinearLayout, footer: LinearLayout) {
        val assistant = OnboardingState.assistantName(context)
        // Andee speaks: the title is to the user by their name, the body is
        // Andee introducing itself by the name the user just gave it.
        val user = OnboardingState.userName(context).ifBlank { assistant }
        val title = headline(lctx.getString(R.string.onboarding_ready_title, user))
        val promises = listOf(
            infoStrip("✓", lctx.getString(R.string.onboarding_ready_memory), Glass.OK),
            infoStrip("↗", lctx.getString(R.string.onboarding_ready_proactive), Glass.ACCENT),
            infoStrip("●", lctx.getString(R.string.onboarding_ready_control), Glass.WARN),
        )
        body.addView(badge(lctx.getString(R.string.onboarding_ready_badge)))
        body.addView(title, spacedParams(12))
        body.addView(bodyCopy(lctx.getString(R.string.onboarding_ready_body, assistant)), spacedParams(10))
        body.addView(panel().apply { promises.forEach { addView(it) } }, spacedParams(22))

        mood(Mood.CELEBRATE)
        beat(200) { ball?.trigger(Action.HOP) }
        val typed = typeIn(title, at = 250)
        promises.forEachIndexed { i, row -> reveal(row, typed + 200 + i * 260L) }
        footer.addView(primaryButton(lctx.getString(R.string.onboarding_ready_start)) {
            OnboardingState.complete(context)
            onComplete()
        })
    }

    // ---- Choreography -------------------------------------------------------

    private fun mood(m: Mood) {
        face = m
        paintFace()
    }

    private fun paintFace() {
        val b = ball ?: return
        b.setMood(face)
    }

    /** The ball's reward for a permission the user just went out and granted. */
    private fun celebrate() {
        mood(Mood.SUCCESS)
        ball?.signalOutcome(true)
        beat(1600) {
            mood(
                when (paintedPage) {
                    OnboardingState.Page.MODEL -> Mood.THINKING
                    OnboardingState.Page.MEET -> Mood.WAVE
                    else -> Mood.CURIOUS
                },
            )
        }
    }

    /** Run [block] at [at] ms into the scene, or now if nothing animates. */
    private fun beat(at: Long, block: () -> Unit) {
        if (motion) beats.postDelayed(block, at) else block()
    }

    /** Hide a view built in its final state and slide it in at [at]. */
    private fun reveal(view: View, at: Long, dy: Int = 10, fromX: Int = 0) {
        if (!motion) return
        view.alpha = 0f
        view.translationY = dp(dy).toFloat()
        view.translationX = dp(fromX).toFloat()
        beats.postDelayed({
            view.animate().alpha(1f).translationY(0f).translationX(0f)
                .setDuration(300).setInterpolator(Glass.EASE).start()
        }, at)
    }

    /** As [reveal], with a little overshoot: the scene's payoff. */
    private fun typeIn(view: TextView, at: Long, perChar: Long = 38): Long {
        val full = view.text.toString()
        if (!motion || full.isEmpty()) return at
        val clear = ForegroundColorSpan(Color.TRANSPARENT)
        fun paint(n: Int) {
            view.text = SpannableString(full).apply {
                if (n < full.length) setSpan(clear, n, full.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        paint(0)
        for (n in 1..full.length) beats.postDelayed({ paint(n) }, at + n * perChar)
        return at + full.length * perChar
    }

    /** Leans in while text arrives; nods when the typing pauses. */
    private inner class NameListener(private val leaning: Mood) : android.text.TextWatcher {
        private val settled = Runnable {
            mood(Mood.HAPPY)
            ball?.trigger(Action.NOD)
        }

        override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        override fun afterTextChanged(s: Editable?) {
            mood(leaning)
            beats.removeCallbacks(settled)
            if (!s.isNullOrBlank()) beats.postDelayed(settled, 700)
        }
    }

    // ---- Components ---------------------------------------------------------

    private fun pageHeader(body: LinearLayout, badge: Int, title: Int, copy: Int) {
        body.addView(badge(lctx.getString(badge)))
        body.addView(headline(lctx.getString(title)), spacedParams(12))
        body.addView(bodyCopy(lctx.getString(copy)), spacedParams(10))
    }

    private fun badge(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.CAPTION)
        setTextColor(Color.parseColor(Glass.ACCENT))
        setTypeface(typeface, Typeface.BOLD)
        letterSpacing = 0.03f
    }

    private fun headline(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.DISPLAY)
        setTextColor(Color.parseColor(Glass.TITLE))
        setTypeface(typeface, Typeface.BOLD)
        setLineSpacing(dp(2).toFloat(), 1.03f)
    }

    private fun bodyCopy(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.BODY)
        setTextColor(Color.parseColor(Glass.SECONDARY))
        setLineSpacing(dp(4).toFloat(), 1.08f)
    }

    private fun label(text: String, color: String, bold: Boolean = false): TextView =
        TextView(context).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.BODY)
            setTextColor(Color.parseColor(color))
            if (bold) setTypeface(typeface, Typeface.BOLD)
        }

    private fun sectionLabel(text: String): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.CAPTION)
        setTextColor(Color.parseColor(Glass.MUTED))
        setTypeface(typeface, Typeface.BOLD)
    }

    private fun panel(): LinearLayout = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        background = Glass.panel(context, dp(20))
        setPadding(dp(16), dp(16), dp(16), dp(16))
    }

    private fun infoStrip(icon: String, text: String, color: String): View =
        LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(10), 0, 0)
            addView(label(icon, color, bold = true), LinearLayout.LayoutParams(dp(26), WRAP))
            addView(label(text, Glass.SECONDARY), LinearLayout.LayoutParams(0, WRAP, 1f))
        }

    /** A monthly charge and Andee's verdict on it; the verdict lands separately. */
    private fun fieldBlock(title: String, edit: View): View = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(sectionLabel(title))
        addView(edit, LinearLayout.LayoutParams(MATCH, WRAP).apply { topMargin = dp(6) })
    }

    private fun input(
        label: String,
        value: String,
        hint: String,
        secret: Boolean = false,
    ): EditText = EditText(context).apply {
        setText(value)
        this.hint = hint
        setSingleLine(true)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.BODY)
        setTextColor(Color.parseColor(Glass.TITLE))
        setHintTextColor(Color.parseColor(Glass.MUTED))
        background = Glass.well(context, dp(14))
        setPadding(dp(13), dp(11), dp(13), dp(11))
        inputType = if (secret) {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        } else {
            InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES
        }
        if (secret) transformationMethod = PasswordTransformationMethod.getInstance()
        contentDescription = label.ifBlank { hint }
    }

    private fun textLink(text: String, onClick: () -> Unit): TextView = TextView(context).apply {
        this.text = text
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.BODY)
        setTextColor(Color.parseColor(Glass.ACCENT))
        setPadding(0, dp(10), 0, dp(6))
        isClickable = true
        isFocusable = true
        Glass.pressable(this)
        setOnClickListener { onClick() }
    }

    private fun choicePill(text: String, selected: Boolean): TextView = TextView(context).apply {
        this.text = text
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.BODY)
        setPadding(dp(8), dp(11), dp(8), dp(11))
        isClickable = true
        isFocusable = true
        Glass.pressable(this)
        setChoiceSelected(this, selected)
    }

    private fun setChoiceSelected(view: TextView, selected: Boolean) {
        view.background = if (selected) Glass.thumb(context, dp(16)) else Glass.panel(context, dp(16))
        view.setTextColor(Color.parseColor(if (selected) Glass.TITLE else Glass.SECONDARY))
        view.setTypeface(view.typeface, if (selected) Typeface.BOLD else Typeface.NORMAL)
    }

    private fun errorLabel(): TextView = TextView(context).apply {
        visibility = View.GONE
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.CAPTION)
        setTextColor(Color.parseColor(Glass.DANGER))
    }

    private fun primaryButton(text: String, onClick: () -> Unit): TextView = TextView(context).apply {
        this.text = "$text  →"
        gravity = Gravity.CENTER
        setTextSize(TypedValue.COMPLEX_UNIT_SP, Glass.Type.BODY)
        setTextColor(Color.parseColor(Glass.ON_TINT))
        setTypeface(typeface, Typeface.BOLD)
        background = Glass.tinted(context, dp(22))
        setPadding(dp(18), dp(14), dp(18), dp(14))
        isClickable = true
        isFocusable = true
        Glass.pressable(this)
        setOnClickListener { onClick() }
        layoutParams = LinearLayout.LayoutParams(MATCH, WRAP)
    }

    private fun spacedParams(top: Int) = LinearLayout.LayoutParams(MATCH, WRAP).apply {
        topMargin = dp(top)
    }

    private fun dp(value: Int): Int = Glass.dp(context, value)

    companion object {
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
        private const val OTHER = "__other__"

        private val REQUIRED_GATES = listOf("overlay", "accessibility")

        /** Gates that cost a capability rather than Andee itself, and may be skipped. */
        private val SKIPPABLE = setOf("accessibility")

        /** The ball's view; its centre is [BALL_LIFT_DP] above the card's edge. */
        private const val BALL_DP = 160
        private const val BALL_LIFT_DP = 8

        /** Room above the card for the ball's upper half. */
        private const val BALL_ABOVE_DP = BALL_DP / 2 + BALL_LIFT_DP + 4
    }
}
