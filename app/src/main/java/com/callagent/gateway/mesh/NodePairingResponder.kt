package com.callagent.gateway.mesh

import android.content.Context
import android.os.SystemClock
import com.callagent.gateway.data.CredentialStore
import com.callagent.gateway.data.GatewayDatabase
import com.callagent.gateway.net.ControlApiClient
import com.callagent.gateway.net.ControlApiException
import com.callagent.gateway.net.NodePairingRequest
import com.callagent.gateway.net.NodePairingSeal
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.ConcurrentHashMap

/**
 * Answers remote re-pairing requests (node_pairing_v1): a Madoka that lost
 * its pairing with one node asks, through a node it still uses, for a client
 * pairing code on the lost node. This gateway mints the code there with its
 * own gateway credentials and returns it sealed to the phone's one-time key.
 *
 * Always on: Homura usually sits unattended at home while the phone is away,
 * so nobody could confirm a prompt. What a request can get is bounded by the
 * servers: only an active phone of the same owner can ask, the code is
 * client-only, single-use and short-lived, and each side is rate limited.
 */
class NodePairingResponder(
    context: Context,
    private val log: (String) -> Unit,
    private val issued: (clientName: String, host: String) -> Unit = { _, _ -> }
) {
    private val app = context.applicationContext
    private data class Target(val baseUrl: String, val client: () -> ControlApiClient)
    private data class Answer(val sealed: String?, val failure: String?)

    private val nodeIds = ConcurrentHashMap<String, String>()
    /** Minted answers whose delivery failed: resent as they are, never minted again. */
    private val answers = ConcurrentHashMap<String, Answer>()
    private val lastPoll = ConcurrentHashMap<String, Long>()
    private val unsupportedUntil = ConcurrentHashMap<String, Long>()

    /** Check [relay] for requests, at most every [POLL_MS] per node. Never throws. */
    fun process(relay: ControlApiClient, force: Boolean = false) {
        val base = relay.controlBaseUrl
        val now = SystemClock.elapsedRealtime()
        if ((unsupportedUntil[base] ?: 0L) > now) return
        if (!force && now - (lastPoll[base] ?: -POLL_MS) < POLL_MS) return
        lastPoll[base] = now
        val requests = try {
            relay.nodePairingRequests()
        } catch (e: ControlApiException) {
            if (e.httpStatus == 404) unsupportedUntil[base] = now + UNSUPPORTED_RETRY_MS
            return
        } catch (_: Exception) {
            return
        }
        for (request in requests) {
            val answer = answers[request.requestId] ?: fulfil(request).also { answers[request.requestId] = it }
            try {
                relay.answerNodePairingRequest(request.requestId, answer.sealed, answer.failure)
                answers.remove(request.requestId)
            } catch (e: ControlApiException) {
                // Already answered or expired: nothing more to deliver.
                if (e.httpStatus == 409 || e.httpStatus == 404) answers.remove(request.requestId)
            } catch (_: Exception) {
                // Delivered on the next round.
            }
        }
        while (answers.size > 32) answers.keys.firstOrNull()?.let(answers::remove)
    }

    private fun fulfil(request: NodePairingRequest): Answer {
        val targets = targets()
        val index = chooseTarget(request.targetNodeId, request.targetUrl, targets.map { it.baseUrl to nodeId(it.baseUrl) })
        if (index == null) {
            log("NODE: ${request.clientName} 请求重新配对的节点不在本机节点列表中")
            return Answer(null, "node_unknown")
        }
        val target = targets[index]
        val host = hostOf(target.baseUrl)
        val minted = try {
            target.client().mintClientPairingCode()
        } catch (e: ControlApiException) {
            log("NODE: 未能在 $host 为 ${request.clientName} 生成配对码（${e.code}）")
            return Answer(null, failureFor(e))
        } catch (_: Exception) {
            log("NODE: 未能连接 $host 为 ${request.clientName} 生成配对码")
            return Answer(null, "node_unreachable")
        }
        val code = minted.optString("pairing_code").takeIf { it.isNotBlank() } ?: return Answer(null, "node_refused")
        val plaintext = JSONObject().put("pairing_code", code).put("expires_at", minted.optString("expires_at"))
            .toString().toByteArray(Charsets.UTF_8)
        val sealed = try {
            NodePairingSeal.seal(request.clientKey, request.requestId, plaintext)
        } catch (_: Exception) {
            return Answer(null, "bad_client_key")
        }
        log("NODE: 已为 ${request.clientName} 在 $host 生成重新配对码")
        runCatching { issued(request.clientName, host) }
        return Answer(sealed, null)
    }

    /** Every node this gateway is paired with: the primary pairing and each mesh node. */
    private fun targets(): List<Target> = buildList {
        CredentialStore.load(app)?.let { primary -> add(Target(primary.controlBaseUrl) { ControlApiClient(app, primary.controlBaseUrl) }) }
        GatewayDatabase.get(app).meshNodes().forEach { node ->
            add(Target(node.controlBaseUrl) { ControlApiClient(app, node.controlBaseUrl, MeshVaults.forNode(node.gatewayId)) })
        }
    }

    private fun nodeId(baseUrl: String): String? = nodeIds[baseUrl] ?: runCatching {
        ControlApiClient(app, baseUrl).capabilityFlags().optString("node_id").lowercase().takeIf { it.isNotBlank() }
    }.getOrNull()?.also { nodeIds[baseUrl] = it }

    companion object {
        private const val POLL_MS = 10_000L
        private const val UNSUPPORTED_RETRY_MS = 60 * 60_000L

        /**
         * The target a request names: by node_id first, as a phone and this
         * gateway may reach the same server under different addresses (a LAN
         * address at home, a public one outside); by address otherwise.
         */
        internal fun chooseTarget(targetNodeId: String?, targetUrl: String, targets: List<Pair<String, String?>>): Int? {
            val wanted = targetNodeId?.lowercase()
            if (wanted != null) targets.indexOfFirst { it.second == wanted }.takeIf { it >= 0 }?.let { return it }
            val url = normalize(targetUrl)
            return targets.indexOfFirst { (base, id) -> normalize(base) == url && (wanted == null || id == null || id == wanted) }
                .takeIf { it >= 0 }
        }

        internal fun failureFor(e: ControlApiException): String = when (e.httpStatus) {
            404 -> "node_unsupported"
            429 -> "rate_limited"
            401, 403 -> "node_refused"
            0 -> "node_unreachable"
            else -> if (e.httpStatus >= 500 || e.retryable) "node_unreachable" else "node_refused"
        }

        internal fun normalize(url: String): String = runCatching {
            val uri = URI(url.trim())
            val path = uri.rawPath.orEmpty().trimEnd('/').removeSuffix("/v1")
            "${uri.scheme.lowercase()}://${uri.rawAuthority.lowercase()}$path"
        }.getOrDefault(url.trim().lowercase())

        private fun hostOf(url: String): String = runCatching { URI(url).host }.getOrNull() ?: url
    }
}
