package com.callagent.gateway.ui

/**
 * The one sentence at the top of the status page: can the main phone use this
 * phone right now, and if not, what is missing. Free of Android types so that
 * every state is unit-tested.
 */
object GatewayHealth {
    enum class Tone {
        /** Works. */
        GOOD,
        /** On its way; nothing to do. */
        WORKING,
        /** Does not work, or not fully, until the user does something. */
        ATTENTION,
        /** Not set up yet. */
        SETUP
    }

    enum class Action { PAIR, RECONNECT, ENABLE_BACKGROUND, NONE }

    /** Where a tap on the card leads when it has no button. */
    enum class Page { BACKGROUND, SIMS, LOGS }

    /** What stops the service although the user turned it on. */
    enum class Trouble { NONE, START_BLOCKED, PAIRING_LOST, UNREACHABLE }

    /**
     * Reads [issue], as the background service records it. Only what keeps
     * messages from arriving counts: without its live connection the gateway
     * still polls, and with a healthy second node it still delivers.
     */
    fun troubleOf(running: Boolean, issue: String?): Trouble = when {
        issue.isNullOrBlank() -> Trouble.NONE
        issue.startsWith("Pair this device again") -> Trouble.PAIRING_LOST
        !running && START_REFUSALS.any(issue::startsWith) -> Trouble.START_BLOCKED
        running && issue.startsWith("Control sync failed") && "secondary node is healthy" !in issue -> Trouble.UNREACHABLE
        else -> Trouble.NONE
    }

    /** The service, the boot receiver and the settings each say it in their own words. */
    val START_REFUSALS = listOf("Android did not allow the foreground service to start",
        "Android did not allow the background service to start", "Android refused the foreground service start")

    data class Input(
        val paired: Boolean,
        /** False when the background state could not be read. */
        val readable: Boolean,
        val backgroundEnabled: Boolean,
        val backgroundRunning: Boolean,
        val voiceRunning: Boolean,
        val callControlReady: Boolean,
        /** Steps the user still has to take before SMS works. */
        val stepsLeft: Int,
        /** Readable connection state and last sync, e.g. "实时连接正常 · 14:02 同步过". */
        val connection: String,
        val trouble: Trouble = Trouble.NONE
    )

    data class State(val tone: Tone, val headline: String, val detail: String, val action: Action = Action.NONE,
                     val actionLabel: String? = null, val opens: Page = Page.BACKGROUND)

    fun of(input: Input): State = when {
        !input.paired -> State(Tone.SETUP, "还没有连接服务器",
            "配对后，主手机就能用这台手机的 SIM 卡收发短信、接打电话。", Action.PAIR, "去配对")
        !input.readable -> State(Tone.ATTENTION, "暂时读不到状态", "请稍后再看，或查看运行日志。", opens = Page.LOGS)
        !input.backgroundEnabled -> State(Tone.ATTENTION, "没有在运行",
            "主手机现在收不到短信和来电。", Action.ENABLE_BACKGROUND, "启用后台运行")
        input.trouble == Trouble.PAIRING_LOST -> State(Tone.ATTENTION, "需要重新配对",
            "服务器不再接受这台手机，主手机现在收不到短信和来电。", Action.PAIR, "重新配对")
        input.trouble == Trouble.START_BLOCKED -> State(Tone.ATTENTION, "后台服务未能启动",
            "Android 没有允许它启动，主手机现在收不到短信和来电。", Action.ENABLE_BACKGROUND, "重新启动")
        !input.backgroundRunning -> State(Tone.WORKING, "正在启动", "通常几秒内就会连上。")
        input.trouble == Trouble.UNREACHABLE -> State(Tone.ATTENTION, "无法连接服务器",
            listOf("短信暂时送不到主手机，会自动重试。", input.connection).filter(String::isNotBlank).joinToString("\n"),
            Action.RECONNECT, "立即重试")
        input.stepsLeft > 0 -> State(Tone.ATTENTION,
            if (input.stepsLeft == 1) "还差一步" else "还差 ${input.stepsLeft} 步", "完成下面的步骤后就能使用。", opens = Page.SIMS)
        input.callControlReady -> State(Tone.GOOD, "通话和短信都在线", input.connection)
        input.voiceRunning -> State(Tone.WORKING, "正在连接通话",
            "短信已经在线。若长时间未就绪，请查看运行日志。", Action.RECONNECT, "重新连接")
        else -> State(Tone.GOOD, "短信在线", input.connection)
    }
}
