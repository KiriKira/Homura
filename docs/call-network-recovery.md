# 通话中换网与弱网恢复

适用于 Madoka（主机）和 Homura（网关）共用的 `rtcmedia`。节点（SoulGem / GriefSeed）
不需要改动：`restart` 从信令 v1 起就在协议里，两端之前没有使用。

## 换网：ICE restart

手机离开 Wi-Fi 后，通话第一代候选地址全部失效。以前两端都不会重新收集候选，
10 秒后以 `ice_recovery_timeout` 结束通话。现在主机在同一条媒体 leg 上开新一代 ICE，
DTLS-SRTP 密钥、蜂窝通话和 `call_id` 都不变。

触发条件（`IceRecovery`）：

| 情况 | 何时重新协商 |
| --- | --- |
| 主机默认网络变化 | 立即，不等 ICE 判定断开 |
| ICE 报告失败 | 立即 |
| 路径中断（含网关一侧换网） | 持续 1.5 秒后；更短的抖动留给 ICE 自己恢复 |

同一次中断内的重试间隔为 5 秒、8 秒。节点每条 leg 最多 8 代，所以一通电话最多 7 次。
每一步 POST 都可能随旧网络丢失应答，重发使用同一个 `operation_id`，节点返回第一次的 ACK。

**兼容旧版：** 旧版看到第二代会直接结束通话，所以两端在 SDP 里加一行
`a=x-gsm-ice-restart:1` 声明支持。任一端没有这行，主机就不会发 restart，行为与以前相同。
WebRTC 和旧版应用都会忽略不认识的属性。

## 断网容忍统一为 30 秒

以前 leg 读取 10 秒、呼叫控制 15 秒、网络丢失 30 秒三个时限并存，实际生效的是最短的 10 秒。
已接通的通话现在统一为 30 秒，短于节点的授权期限（每次读取都会续到至少 30 秒）。
还在建立中的通话仍按 10 / 15 秒失败。

另外，以下单次失败不再结束通话：offer / answer 的 POST、媒体选择、网关上报蜂窝接通、
通话中的 429 限流。

## 建立更快

- 本地候选和连接成功会在 20 ms 内触发下一步，不再等 250 ms 的定时器。
- 网关生成 answer 的同时续读 leg，省去一次串行往返。
- `MAXBUNDLE` 并关闭 TCP host 候选：音频和按键共用一个传输，不再在每个中继上各申请一份。
- 默认网络变化时立即关闭旧网络上的控制 WebSocket 和未完成的 leg 请求，不等它们超时。

## 丢包

两端都支持时使用 RED：每个包带上一帧，单个丢包没有损失。Opus 上限设为 24 kbps
（蜂窝语音最多 7 kHz），加上冗余后音频码率约 50 kbps，原来是 32 kbps。对端是旧版时协商为纯 Opus。
卡顿后积压的音频会加速播放，不再变成持续延迟。

## 验证范围

`RtcSessionRestartTest` 让主机与网关两个会话经过一个遵循 `leg.go` 规则的模拟节点，覆盖换网、
网关换网、ICE 失败、ACK 丢失、离线后恢复、旧版对端和信令中断。SDP 行为（RED 协商、
未知属性、restart 期间保持连接、新旧四种组合）在 Chromium 159 的 libwebrtc 上核对过。
真机换网、实际丢包音质尚未验证。

日志：`network_changed`、`ice_restart reason=… generation=…`、`restart_offer_committed`、
`ice_restart_received`，其后的 `path_changed` 显示新路径。
