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
        val connection: String
    )

    data class State(val tone: Tone, val headline: String, val detail: String, val action: Action = Action.NONE,
                     val actionLabel: String? = null)

    fun of(input: Input): State = when {
        !input.paired -> State(Tone.SETUP, "还没有连接服务器",
            "配对后，主手机就能用这台手机的 SIM 卡收发短信、接打电话。", Action.PAIR, "去配对")
        !input.readable -> State(Tone.ATTENTION, "暂时读不到状态", "请稍后再看，或查看运行日志。")
        !input.backgroundEnabled -> State(Tone.ATTENTION, "没有在运行",
            "主手机现在收不到短信和来电。", Action.ENABLE_BACKGROUND, "启用后台运行")
        !input.backgroundRunning -> State(Tone.WORKING, "正在启动", "通常几秒内就会连上。")
        input.stepsLeft > 0 -> State(Tone.ATTENTION,
            if (input.stepsLeft == 1) "还差一步" else "还差 ${input.stepsLeft} 步", "完成下面的步骤后就能使用。")
        input.callControlReady -> State(Tone.GOOD, "通话和短信都在线", input.connection)
        input.voiceRunning -> State(Tone.WORKING, "正在连接通话",
            "短信已经在线。若长时间未就绪，请查看运行日志。", Action.RECONNECT, "重新连接")
        else -> State(Tone.GOOD, "短信在线", input.connection)
    }
}
