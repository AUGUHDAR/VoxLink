package icu.wuhui.voxlink.room;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import icu.wuhui.voxlink.VoxLinkMod;

import icu.wuhui.voxlink.network.NatClass;

import icu.wuhui.voxlink.platform.Text;

import icu.wuhui.voxlink.platform.ChatSink;

import java.util.List;

import java.util.concurrent.TimeUnit;

import icu.wuhui.voxlink.network.RelayBridge;
import icu.wuhui.voxlink.network.PunchTuner;
import icu.wuhui.voxlink.network.UdpPath;
import icu.wuhui.voxlink.network.PunchFailureClassifier;
import icu.wuhui.voxlink.platform.ClientThread;
import icu.wuhui.voxlink.network.ConnectionHelper;
import icu.wuhui.voxlink.network.TurnRelayClient;
import icu.wuhui.voxlink.network.PunchParams;
import icu.wuhui.voxlink.network.UdpHolePuncher;
import icu.wuhui.voxlink.network.P2PBridge;
import java.net.DatagramSocket;
import java.util.Iterator;
import java.util.concurrent.atomic.AtomicBoolean;
import java.net.InetSocketAddress;

import icu.wuhui.voxlink.network.ReliableUdpTransport;

import icu.wuhui.voxlink.network.SignalingClient;

import icu.wuhui.voxlink.network.ConnectionFallback;

import icu.wuhui.voxlink.network.PunchProfile;

import icu.wuhui.voxlink.network.ProtocolNegotiator;

import java.util.Set;

import java.util.HashSet;

import java.util.Map;

import java.util.ArrayList;

import java.util.concurrent.ScheduledFuture;

import java.util.concurrent.CompletableFuture;

/** 中继导演: 中继请求/接受/ready/setup、自动中继编排、换道、验证看门狗、fallback。(Phase4 从 ConnectionManager 拆出) */
public final class RelayOrchestrator {
   /** 玩家中继单轮打洞时长（与前台一轮同量级，不再用 15s 空耗）。 */
   static final int PLAYER_RELAY_ROUND_MS = 8000;

   private RelayOrchestrator() {
   }

   static boolean isRelayPeerFailed(ConnectionManager cm, String clientId) {

      Long t = cm.failedRelayPeers.get(clientId);

      if (t == null) {

         return false;

      } else if (System.currentTimeMillis() - t > 60000L) {

         cm.failedRelayPeers.remove(clientId, t);

         return false;

      } else {

         return true;

      }

   }
   /** TURN 判死只冷却 60s：瞬时故障不应判整个会话死刑，到期允许再试。 */
   static boolean turnUnhealthyActive(ConnectionManager cm) {
      return cm.autoRelayTurnUnhealthy
         && System.currentTimeMillis() - cm.autoRelayTurnUnhealthyAtMs < 60_000L;
   }

   /**
    * 服务端上报的 natType 是否属于"对称类"（含早期 API 遗留值 strict/moderate）。
    *
    * 必须整词判定，不能用 contains("strict")：StunProbe.NatType.key 里最常见的一档就叫
    * port_restricted_cone / restricted_cone，字面量里嵌着 "strict"（po-rt_re-strict-ed），
    * 子串匹配会把全部锥型候选/锥型目标误判成对称 NAT —— 线上 12 次 relay_request 里
    * 9 次 "No available Cone relay node" 就是这个假阳性的后果。
    */
   static boolean isSymmetricNatType(String nt) {
      if (nt == null) {
         return false;
      }
      String k = nt.trim().toLowerCase(java.util.Locale.ROOT);
      switch (k) {
         case "symmetric":
         case "symmetric_easy_inc":
         case "symmetric_easy_dec":
         case "strict": // 早期 API 遗留值，语义即对称/严格 NAT
            return true;
         case "unknown":
         case "":
         case "open":
         case "moderate": // 早期 API 里 open/moderate 都是锥型
         case "full_cone":
         case "restricted_cone":
         case "port_restricted_cone":
            return false;
         default:
            // 兜底：新出现的对称细分名（不含 cone 的 sym*）按对称处理
            return k.contains("sym") && !k.contains("cone");
      }
   }

   /** natType 是否"未知/空"（既不能当中继节点，也不能当被中继目标）。 */
   static boolean isUnknownNatType(String nt) {
      if (nt == null) {
         return true;
      }
      String k = nt.trim().toLowerCase(java.util.Locale.ROOT);
      return k.isEmpty() || k.equals("unknown");
   }

   /** 可当中继节点的 NAT：既非对称也非未知（锥型才算）。 */
   static boolean isConeNatType(String nt) {
      return !isSymmetricNatType(nt) && !isUnknownNatType(nt);
   }

   /** 需要中继的 NAT：对称类或未知（与 {@link #isConeNatType} 互补）。 */
   static boolean isRelayNeederNatType(String nt) {
      return !isConeNatType(nt);
   }
   static ConnectionFallback trackFallback(ConnectionManager cm, ConnectionFallback f) {

      cm.activeFallbacks.add(f);

      return f;

   }
   static void cancelAllFallbacks(ConnectionManager cm) {

      for (ConnectionFallback f : cm.activeFallbacks) {

         try {

            f.cancel();

         } catch (Exception var4) {

         }

      }



      cm.activeFallbacks.clear();

   }
   static void triggerManualRelay(ConnectionManager cm) {

      if (VoxLinkMod.getConfig().isRelayEnabled()) {

         RoomManager.RoomState state = cm.roomManager.currentRoom.get();

         if (state != null && state != RoomManager.PENDING) {

            if (!cm.manualRelayInProgress) {

               cm.manualRelayInProgress = true;
               icu.wuhui.voxlink.ui.UiLogBus.push(0, "voxlink.logui.player_relay");

               // 启动 90s 总超时：tryRelay 递归批次(8s/批) 多了会无限循环, 必须有兜底。
               cm.manualRelayDeadline = System.currentTimeMillis() + 90_000L;

               int currentRound = cm.continuousRetryRound.get();

               boolean isSymmetric = cm.stunProbeResult != null && cm.stunProbeResult.natType.isSymmetric();

               cm.nextRelayEligibleRound = currentRound + (isSymmetric ? 2 : 4);

               VoxLinkMod.LOGGER.info("[Relay] Manual relay triggered at round={}, next eligible round={}", currentRound, cm.nextRelayEligibleRound);

               // 玩家中继阶段前台打洞必须继续跑（中继是兜底不是终点）。
               // 旧实现：非黄金期直接把所有打洞器杀光，中继还没开始试就先空窗
               // 8~90 秒，等于放弃直连；与"中继与打洞并行"的裁决相反。
               // 与建桥后口径一致：只取消连接超时，保留打洞器与周期。
               UdpPunchEngine.keepPunchingAfterRelayBridge(cm);

               state.roomInfo.setConnectionMode(Text.translatable("voxlink.relay.trying"));

               cm.tryRelay(state);

            }

         }

      }

   }
   static boolean isManualRelayInProgress(ConnectionManager cm) {

      return cm.manualRelayInProgress;

   }
   /**
    * 独占分配一个中继子通道号（1..7）。耗尽返回 -1。
    *
    * <p>不能用"计数器 % 7 循环"——那样第 8 个被中继房客会拿到第 1 个的通道号，
    * 两条会话的字节串进同一子通道，双方一起损坏。房间里有多个房客走中继并不罕见
    * （房主是对称 NAT 时人人要走中继），所以这里必须真独占：已被占用的绝不发放。
    * 调用方拿到 -1 时应诚实拒绝这次中继，而不是覆盖别人的会话。
    */
   static int allocateRelayMuxChan(ConnectionManager cm) {
      for (int i = 0; i < 7; i++) {
         int chan = cm.relayMuxChanNext.getAndUpdate(v -> v >= 7 ? 1 : v + 1);
         if (cm.relayMuxChansInUse.add(chan)) {
            return chan;
         }
      }
      VoxLinkMod.LOGGER.warn("[Relay] all 7 relay mux channels in use, refuse new relayed session");
      return -1;
   }
   static Text getRelayProgressText(ConnectionManager cm) {

      return cm.relayProgressText;

   }
   static void notifyRelayFailed(ConnectionManager cm) {

      cm.relayGlobalEpoch.incrementAndGet();
      if (cm.manualRelayInProgress) {

         cm.manualRelayInProgress = false;

         // 失败后把 nextRelayEligibleRound 拉回当前轮: 玩家立即可再点按钮或回到直连,

         // 与 "中继失败，继续尝试直连打洞..." 的按钮文案语义对齐。

         int currentRound = cm.continuousRetryRound.get();

         if (currentRound > 0) {

            cm.nextRelayEligibleRound = currentRound;

         }

         cm.relayProgressText = null;

         cm.manualRelayDeadline = 0L;

         VoxLinkMod.LOGGER.info("[Relay] Manual relay failed, resume hole punching");

      }

   }
   static void stopRelay(ConnectionManager cm) {

      VoxLinkMod.LOGGER.info("[Relay] stopRelay: cleanup relay state");

      cm.manualRelayInProgress = false;

      cm.clearRelayTracking();

      RelayBridge.getInstance(cm.scheduler).stopAllRelays();

      RoomManager.RoomState state = cm.roomManager.currentRoom.get();

      if (state != null && state != RoomManager.PENDING && state.roomInfo.isUsingRelay()) {

         state.roomInfo.setUsingRelay(false);

         ReliableUdpTransport t = cm.activeUdpTransports.remove("relay_cone");

         if (t != null) {

            try {

               t.close();

            } catch (Exception var4) {

            }

         }



         P2PBridge.disconnect();

      }

   }
   static void connectViaBridge(ConnectionManager cm, RoomManager.RoomState state, ConnectionFallback.ConnectResult result) {

      if (cm.dualRaceActive) {

         cm.killAllConnectionAttempts("terracotta");

      }



      cm.killAllConnectionAttempts();

      P2PBridge.cancelPendingUdpTimeouts();



      for (ReliableUdpTransport transport : cm.activeUdpTransports.values()) {

         try {

            transport.close();

         } catch (Exception var6) {

         }

      }



      cm.activeUdpTransports.clear();

      state.roomInfo.setConnectionMode(Text.translatable("voxlink.connection.punching"));

      String remoteHost = result.remoteHost;

      int remotePort = result.remotePort;

      if (result.mode == ConnectionFallback.ConnectionMode.IPV6_DIRECT) {

         P2PBridge.connectToHostIpv6(remoteHost, remotePort).thenAccept(localPort -> {

            if (localPort > 0) {

               if (cm.dualRaceActive) {

                  cm.claimVoxlinkDualWin();

               }



               cm.connectionWon.set(true);

               cm.markConnectionEstablished();



               cm.connectionCycleActive.set(false);

               cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), false, "connected", new JsonObject(), "host");

               state.roomInfo.setConnectionMode(Text.translatable("voxlink.connection.bridge_setup"));

               ConnectionHelper.connectToServer(localPort, state.roomInfo);

               cm.notifyDualVoxlinkBridge(true);

            } else {

               cm.connectionCycleActive.set(false);

               ConnectionHelper.resetConnecting();

               state.roomInfo.setConnectionMode(Text.translatable("voxlink.connection.bridge_start_failed"), true);

               cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), false, "disconnect", new JsonObject(), "host");

               if (!cm.dualRaceActive) {

                  cm.handleConnectViaBridgeFailed(state);

               }



               cm.notifyDualVoxlinkBridge(false);

            }

         });

      } else {

         P2PBridge.connectToHost(remoteHost, remotePort).thenAccept(localPort -> {

            if (localPort > 0) {

               if (cm.dualRaceActive) {

                  cm.claimVoxlinkDualWin();

               }



               cm.connectionWon.set(true);

               cm.markConnectionEstablished();



               cm.connectionCycleActive.set(false);

               cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), false, "connected", new JsonObject(), "host");

               state.roomInfo.setConnectionMode(Text.translatable("voxlink.connection.bridge_setup"));

               ConnectionHelper.connectToServer(localPort, state.roomInfo);

               cm.notifyDualVoxlinkBridge(true);

            } else {

               cm.connectionCycleActive.set(false);

               ConnectionHelper.resetConnecting();

               state.roomInfo.setConnectionMode(Text.translatable("voxlink.connection.bridge_start_failed"), true);

               cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), false, "disconnect", new JsonObject(), "host");

               if (!cm.dualRaceActive) {

                  cm.handleConnectViaBridgeFailed(state);

               }



               cm.notifyDualVoxlinkBridge(false);

            }

         });

      }

   }
   static void connectFed(ConnectionManager cm, RoomManager.RoomState state) {
      String addr = state.roomInfo.getFedAddress();
      int sep = addr == null ? -1 : addr.lastIndexOf(':');
      if (sep <= 0 || sep == addr.length() - 1) {
         state.roomInfo.setConnectionMode(Text.translatable("voxlink.connection.fed_failed"), true);
         return;
      }
      String host = addr.substring(0, sep);
      int port;
      try {
         port = Integer.parseInt(addr.substring(sep + 1));
      } catch (NumberFormatException e) {
         state.roomInfo.setConnectionMode(Text.translatable("voxlink.connection.fed_failed"), true);
         return;
      }
      state.roomInfo.setConnectionMode(Text.translatable("voxlink.connection.fed_setup"));
      P2PBridge.connectToHost(host, port).thenAccept(localPort -> {
         if (localPort > 0) {
            cm.connectionWon.set(true);
            cm.markConnectionEstablished();
            ConnectionHelper.connectToServer(localPort, state.roomInfo);
         } else {
            ConnectionHelper.resetConnecting();
            state.roomInfo.setConnectionMode(Text.translatable("voxlink.connection.fed_failed"), true);
         }
      });
   }
   static void handleConnectViaBridgeFailed(ConnectionManager cm, RoomManager.RoomState state) {

      cm.leaveRoomOnFailure(state);

   }
   static void startFallbackMonitor(ConnectionManager cm, ConnectionFallback fallback, RoomManager.RoomState state) {

      Thread t = new Thread(() -> {

         int loopCount = 0;



         while (!fallback.isSettled() && !fallback.isCancelled()) {

            if (loopCount >= 200) {

               VoxLinkMod.LOGGER.warn("Fallback monitor timeout (about 60s)");

               break;

            }



            Text status = fallback.getStatusText();

            if (status != null) {

               state.roomInfo.setConnectionMode(status);

            }



            loopCount++;



            try {

               Thread.sleep(300L);

            } catch (InterruptedException e) {

               return;

            }

         }



         Text finalStatus = fallback.getStatusText();

         if (finalStatus != null) {

            state.roomInfo.setConnectionMode(finalStatus);

         }

      }, "VoxLink-FallbackMonitor");

      t.setDaemon(true);

      t.start();

   }
   static void tryRelay(ConnectionManager cm, RoomManager.RoomState state) {
      tryRelay(cm, state, null);
   }

   /** requesterClientId 非空=按 relay_request 请求者定向派发(多 sym 修正)；null=旧扫描行为。 */
   static void tryRelay(ConnectionManager cm, RoomManager.RoomState state, String requesterClientId) {

      // 总超时: 90s 内没成功就停递归, 走 failed_timeout 分桶; 房客 20s 等待不受影响。
      if (cm.manualRelayInProgress && cm.manualRelayDeadline > 0L
         && System.currentTimeMillis() >= cm.manualRelayDeadline) {
         VoxLinkMod.LOGGER.warn("[Relay] Manual relay overall timeout (90s) reached, abort recursive tryRelay");
         cm.manualRelayDeadline = 0L;
         cm.notifyRelayFailed();
         cm.relayFailOrAuto(state, "voxlink.relay.failed_timeout");
         return;
      }

      if (!VoxLinkMod.getConfig().isRelayEnabled()) {

         VoxLinkMod.LOGGER.info("[Relay] Relay disabled by config, skip tryRelay");

         cm.notifyRelayFailed();

         cm.relayFailOrAuto(state, "voxlink.connection.relay_unavailable");

      } else if (cm.currentRelayPeer.get() != null) {

         VoxLinkMod.LOGGER.info("[Relay] Relay already trying (current={}), skip duplicate", cm.currentRelayPeer.get());

      } else {

         if (!state.roomInfo.isHost()) {

            if (cm.currentRelayPeer.get() != null) {

               return;

            }



            cm.currentRelayPeer.set("joiner_requesting");

            // 房客发起 relay_request 后下方槽位: "正在寻找适合中继的玩家…"
            cm.relayProgressText = Text.translatable("voxlink.relay.searching");

            JsonObject data = new JsonObject();

            data.addProperty("clientId", state.roomInfo.getClientId());

            cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), false, "relay_request", data, "host");

            cm.relayFailoverTask = cm.scheduler.schedule(() -> {

               if (!cm.connectionWon.get()) {

                  cm.currentRelayPeer.set(null);

                  cm.relayFailoverTask = null;

                  cm.notifyRelayFailed();

                  cm.relayFailOrAuto(state, "voxlink.relay.failed_host_no_response");

               }

            }, 20L, TimeUnit.SECONDS);

         } else {

            List<RoomInfo.PeerInfo> candidates = new ArrayList<>();



            for (RoomInfo.PeerInfo p : state.roomInfo.getPeers()) {

               String nt = p.natType;

               if (nt != null

                  && p.mappedIp != null

                  && p.mappedPort > 0

                  && !cm.isRelayPeerFailed(p.clientId)

                  && cm.activeUdpTransports.get(p.clientId) != null

                  && isConeNatType(nt)) {

                  if (!ProtocolNegotiator.supportsRelay(p)) {

                     VoxLinkMod.LOGGER.info("[Relay] Candidate {} is legacy, skip", p.clientId);

                  } else if (!ProtocolNegotiator.supportsRelayMux(p) || !cm.activeUdpTransports.get(p.clientId).isMuxEnabled()) {

                     // v2 数据面门槛：候选者必须声明 relayMuxV1 且其传输已 mux 化，
                     // 否则走不了子通道（v1 裸流转发已被实证为串流污染，绝不降级回去）
                     VoxLinkMod.LOGGER.info("[Relay] Candidate {} lacks relayMuxV1/mux transport, skip", p.clientId);

                  } else {

                     candidates.add(p);

                  }

               }

            }



            if (candidates.isEmpty()) {
               // v3 全局大厅候选池：房内无候选不再是终局——找需中继的 sym 玩家后
               // 转全局池派发（大厅里开中继、非对称 NAT、声明 relayMuxV1 的其他房玩家）
               RoomInfo.PeerInfo sym = null;
               for (RoomInfo.PeerInfo p : state.roomInfo.getPeers()) {
                  String nt = p.natType;
                  if (!isRelayNeederNatType(nt)) {
                     continue;
                  }
                  if (!ProtocolNegotiator.supportsRelay(p)) {
                     continue;
                  }
                  sym = p;
                  break;
               }
               if (sym == null || sym.mappedIp == null) {
                  VoxLinkMod.LOGGER.warn("[Relay] No symmetric NAT player needs relay");
                  cm.notifyRelayFailed();
                  cm.relayFailOrAuto(state, "voxlink.connection.relay_unavailable");
                  return;
               }
               dispatchGlobalRelay(cm, state, sym);
               return;
            }
            // 阶段文本: 筛选到候选, 即将并行尝试 → "正在寻找适合中继的玩家…" 闪一瞬, 然后立刻被 trying_batch 覆盖。
            cm.relayProgressText = Text.translatable("voxlink.relay.searching");



            RelayBridge relayBridge = RelayBridge.getInstance(cm.scheduler);

            candidates.sort((a, b) -> {

               int loadA = relayBridge.getRelayCountForPeer(a.clientId);

               int loadB = relayBridge.getRelayCountForPeer(b.clientId);

               if (loadA != loadB) {

                  return Integer.compare(loadA, loadB);

               }



               ReliableUdpTransport ta = cm.activeUdpTransports.get(a.clientId);

               ReliableUdpTransport tb = cm.activeUdpTransports.get(b.clientId);

               return Long.compare(ta != null ? ta.getRtoMs() : Long.MAX_VALUE, tb != null ? tb.getRtoMs() : Long.MAX_VALUE);

            });

            int parallelN = Math.min(3, candidates.size());

            List<RoomInfo.PeerInfo> relayCandidates = candidates.subList(0, parallelN);

               // 多 sym 修正: 请求者才是被中继对象。旧逻辑扫"第一个 sym 玩家"，
               // 双 sym 房间会把 A 的中继建到 B 头上(A 超时, B 莫名被中继)
               RoomInfo.PeerInfo symPeer = null;

               if (requesterClientId != null) {

                  RoomInfo.PeerInfo req = state.roomInfo.getPeer(requesterClientId);

                  if (req != null && req.mappedIp != null && req.mappedPort > 0 && ProtocolNegotiator.supportsRelay(req)) {

                     symPeer = req;

                     VoxLinkMod.LOGGER.info("[Relay] targeting requester {} directly (multi-sym fix)", requesterClientId);

                  }

               }

               Iterator i = state.roomInfo.getPeers().iterator();



            while (true) {

               if (i.hasNext()) {

                  RoomInfo.PeerInfo p = (RoomInfo.PeerInfo)i.next();

                  String nt = p.natType;

                  if (!isRelayNeederNatType(nt)) {

                     continue;

                  }



                  if (!ProtocolNegotiator.supportsRelay(p)) {

                     VoxLinkMod.LOGGER.info("[Relay] Target Sym player {} is legacy, skip relay", p.clientId);

                     continue;

                  }



                  if (symPeer == null) {
                     symPeer = p;
                  }

               }



               if (symPeer == null || symPeer.mappedIp == null) {

                  VoxLinkMod.LOGGER.warn("[Relay] No symmetric NAT player needs relay");

                  cm.notifyRelayFailed();

                  cm.relayFailOrAuto(state, "voxlink.connection.relay_unavailable");

                  return;

               }



               cm.currentRelayPeer.set(relayCandidates.get(0).clientId);

               int batchNo = cm.relayBatchIndex.incrementAndGet();

               cm.relayBatchSize.set(parallelN);

               // 阶段文案: 房主分支每次开始新批次时显示「第 N 轮：M 个候选…」, 失败/成功时清空。
               cm.relayProgressText = Text.translatable("voxlink.relay.trying_batch",

                  new Object[]{Integer.toString(batchNo), Integer.toString(parallelN)});

               VoxLinkMod.LOGGER.info("[Relay] Parallel try {} Cone relays, target Sym={}", parallelN, symPeer.clientId);



               for (int ix = 0; ix < parallelN; ix++) {

                  RoomInfo.PeerInfo relay = relayCandidates.get(ix);

                  JsonObject setup = new JsonObject();

                  setup.addProperty("targetClientId", symPeer.clientId);

                  setup.addProperty("targetIp", symPeer.mappedIp);

                  setup.addProperty("targetPort", symPeer.mappedPort);
                  setup.addProperty("replyHostId", cm.relayPeerId(state));

                  cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_setup", setup, relay.clientId);

                  JsonObject notify = new JsonObject();

                  notify.addProperty("relayIp", relay.mappedIp);

                  notify.addProperty("relayPort", relay.mappedPort);

                  cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_notify", notify, symPeer.clientId);

                  VoxLinkMod.LOGGER

                     .info(

                        "[Relay] Concurrent #{} relay={} (load={}) {}:{}",

                        new Object[]{ix + 1, relay.clientId, relayBridge.getRelayCountForPeer(relay.clientId), relay.mappedIp, relay.mappedPort}

                     );

               }



               cm.relayFailoverTask = cm.scheduler.schedule(() -> {

                  if (!cm.connectionWon.get() && cm.roomManager.currentRoom.get() == state) {

                     VoxLinkMod.LOGGER.warn("[Relay] Parallel relay all timeout, mark {} failed", parallelN);



                     for (RoomInfo.PeerInfo r : relayCandidates) {

                        cm.failedRelayPeers.put(r.clientId, System.currentTimeMillis());

                     }



                     cm.currentRelayPeer.set(null);

                     cm.relayFailoverTask = null;

                     cm.tryRelay(state);

                  }

               }, 8L, TimeUnit.SECONDS);

               break;

            }

         }

      }

   }
   static void clearRelayTracking(ConnectionManager cm) {

      cm.relayGlobalEpoch.incrementAndGet();
      cm.currentRelayPeer.set(null);

      if (cm.relayFailoverTask != null) {

         cm.relayFailoverTask.cancel(false);

         cm.relayFailoverTask = null;

      }

   }
   static void handleRelayRequest(ConnectionManager cm, String from, JsonObject data) {

      RoomManager.RoomState state = cm.roomManager.currentRoom.get();

      if (state != null && state != RoomManager.PENDING) {

         String requestingClientId = data.has("clientId") ? data.get("clientId").getAsString() : from;

         boolean standbyRequest = data.has("standby") && data.get("standby").getAsBoolean();
         VoxLinkMod.LOGGER.info("[Relay] Received relay_request, requester={}, standby={}", requestingClientId, standbyRequest);

         RoomInfo.PeerInfo requestingPeerCheck = state.roomInfo.getPeer(requestingClientId);

         if (requestingPeerCheck != null && !ProtocolNegotiator.supportsRelay(requestingPeerCheck)) {

            VoxLinkMod.LOGGER.info("[Relay] Requester {} is legacy, no relay_request response", requestingClientId);

         } else {

            // 仅房主向玩家展示中继提示；房客收到 relay_request 不弹"房主"提示
            if (state.roomInfo.isHost() && !standbyRequest) {

               // 信令线程不可直调 GUI：包一层主线程调度

               // 节流: 多房客同时发 relay_request 时, 房主 toast 不再每请求一次弹一次, 改为 10s 一次。
               long nowMs = System.currentTimeMillis();
               boolean shouldShowNotice = (nowMs - cm.lastHostNoticeAt) >= 10_000L;
               if (shouldShowNotice) {
                  cm.lastHostNoticeAt = nowMs;
               }

               if (shouldShowNotice) {

                  // 过程类消息: 房主静默, 仅日志
                  VoxLinkMod.LOGGER.info("[Relay] host relay_request notice suppressed (process message)");

               }

            }



            RoomInfo.PeerInfo requestingPeer = state.roomInfo.getPeer(requestingClientId);

            if (requestingPeer != null && requestingPeer.mappedIp != null && requestingPeer.mappedPort > 0) {

               // 玩家中继 v2 候选池（2026-10-05 用户裁决修订）：
               // 优先本房间内已连接的非对称 NAT 玩家（mux 数据面要求候选者与请求方 host
               // 之间有已建立传输）；跨房全局池需要"虚拟加入"对洞机制，下迭代接入同一套数据面。
            // v1 全局池路径（fetchGlobalRelayCandidates）已被实证为跨房间数据注入（候选者
            // 复用其连往自己房间 host 的传输转发），永久停用。
            cm.tryRelay(state, requestingClientId);

            } else {

               cm.signalingClient

                  .sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_declined", new JsonObject(), requestingClientId);

            }

         }

      }

   }
   static void dispatchRelaySetup(ConnectionManager cm, RoomManager.RoomState state, List<RoomInfo.PeerInfo> candidates, String requestingClientId, RoomInfo.PeerInfo requestingPeer) {

      RelayBridge relayBridge = RelayBridge.getInstance(cm.scheduler);

      candidates.sort((a, b) -> {

         int loadA = relayBridge.getRelayCountForPeer(a.clientId);

         int loadB = relayBridge.getRelayCountForPeer(b.clientId);

         return Integer.compare(loadA, loadB);

      });

      RoomInfo.PeerInfo relay = candidates.get(0);

      JsonObject setup = new JsonObject();

      setup.addProperty("targetClientId", requestingClientId);

      setup.addProperty("targetIp", requestingPeer.mappedIp);

      setup.addProperty("targetPort", requestingPeer.mappedPort);
      setup.addProperty("replyHostId", cm.relayPeerId(state));

      cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_setup", setup, relay.clientId);

      JsonObject notify = new JsonObject();

      notify.addProperty("relayIp", relay.mappedIp);

      notify.addProperty("relayPort", relay.mappedPort);

      cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_notify", notify, requestingClientId);

   }

   // ================= v3 全局大厅候选池（跨房玩家中继） =================

   /** 全局候选行（来自 /relay/candidates，caps 过滤后）。 */
   static RoomInfo.PeerInfo parseGlobalCandidate(JsonObject c) {
      RoomInfo.PeerInfo p = new RoomInfo.PeerInfo(c.has("clientId") ? c.get("clientId").getAsString() : "");
      p.natType = c.has("natType") ? c.get("natType").getAsString() : "unknown";
      p.mappedIp = c.has("mappedIp") ? c.get("mappedIp").getAsString() : "";
      p.mappedPort = c.has("mappedPort") ? c.get("mappedPort").getAsInt() : 0;
      return p;
   }

   static boolean isGlobalRelayCurrent(ConnectionManager cm, RoomManager.RoomState state, int epoch) {
      return cm.relayGlobalEpoch.get() == epoch && cm.roomManager.currentRoom.get() == state;
   }

   /** v3 派发：大厅全局候选（非本房、relayEnabled、非对称 NAT、caps 含 relayMuxV1）。 */
   static void dispatchGlobalRelay(ConnectionManager cm, RoomManager.RoomState state, RoomInfo.PeerInfo symPeer) {
      final String excludeRoom = state.roomInfo.getCode();
      final int globalEpoch = cm.relayGlobalEpoch.incrementAndGet();
      cm.signalingClient.getRelayCandidates(excludeRoom).thenAccept(resp -> {
         if (!isGlobalRelayCurrent(cm, state, globalEpoch)) {
            return;
         }
         List<RoomInfo.PeerInfo> global = new ArrayList<>();
         if (resp.success && resp.data != null && resp.data.has("candidates") && resp.data.get("candidates").isJsonArray()) {
            for (JsonElement el : resp.data.getAsJsonArray("candidates")) {
               if (!el.isJsonObject()) {
                  continue;
               }
               JsonObject c = el.getAsJsonObject();
               String caps = c.has("caps") ? c.get("caps").getAsString() : "";
               String nt = c.has("natType") ? c.get("natType").getAsString() : "";
               if (!caps.contains(ProtocolNegotiator.CAP_RELAY_MUX_V1)) {
                  continue;
               }
               if (!isConeNatType(nt)) {
                  continue;
               }
               RoomInfo.PeerInfo p = parseGlobalCandidate(c);
               if (!p.clientId.isEmpty() && !p.mappedIp.isEmpty() && p.mappedPort > 0) {
                  global.add(p);
               }
            }
         }

         if (global.isEmpty()) {
            VoxLinkMod.LOGGER.info("[Relay] Global lobby pool empty after relayMuxV1 filter (excluded failed={})", cm.failedRelayPeers.size());
            cm.failedRelayPeers.clear();
            cm.notifyRelayFailed();
            JsonObject decline = new JsonObject();
            decline.addProperty("reason", "voxlink.relay.failed_no_candidates");
            cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_declined", decline, symPeer.clientId);
            return;
         }

         String hostIp = state.roomInfo.getMyMappedIp();
         int hostPort = state.roomInfo.getMyMappedPort();
         if (hostIp == null || hostIp.isEmpty() || hostPort <= 0) {
            VoxLinkMod.LOGGER.warn("[Relay] Global relay needs host mapped addr, missing");
            cm.notifyRelayFailed();
            JsonObject decline = new JsonObject();
            decline.addProperty("reason", "voxlink.connection.relay_unavailable");
            cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_declined", decline, symPeer.clientId);
            return;
         }

         int parallelN = Math.min(3, global.size());
         cm.currentRelayPeer.set("global:" + global.get(0).clientId);
         int batchNo = cm.relayBatchIndex.incrementAndGet();
         cm.relayBatchSize.set(parallelN);
         cm.relayProgressText = Text.translatable("voxlink.relay.trying_batch",
            new Object[]{Integer.toString(batchNo), Integer.toString(parallelN)});

         for (int i = 0; i < parallelN; i++) {
            RoomInfo.PeerInfo cand = global.get(i);
            // ① host→候选者专用传输腿（独立 punch + mux，不复用任何既有连接）
            startXRelayLeg(cm, state, cand, globalEpoch);
            // ② 跨房 relay_setup：SignalAppend 自动转发到候选者所在房间（from=host）
            JsonObject setup = new JsonObject();
            setup.addProperty("targetClientId", symPeer.clientId);
            setup.addProperty("targetIp", symPeer.mappedIp);
            setup.addProperty("targetPort", symPeer.mappedPort);
            setup.addProperty("hostIp", hostIp);
            setup.addProperty("hostPort", hostPort);
            setup.addProperty("replyHostId", "host-" + state.roomInfo.getCode());
            setup.addProperty("crossRoom", true);
            cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_setup", setup, cand.clientId);
            // ③ sym 房客直接打候选者（与 v2 房内派发同款语义）
            JsonObject notify = new JsonObject();
            notify.addProperty("relayIp", cand.mappedIp);
            notify.addProperty("relayPort", cand.mappedPort);
            cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_notify", notify, symPeer.clientId);
            VoxLinkMod.LOGGER.info("[Relay] Global #{} candidate={} {}:{} (crossRoom relayMuxV1)",
               new Object[]{i + 1, cand.clientId, cand.mappedIp, cand.mappedPort});
         }

         // 8s 失败预算：无 accept 即按无候选收场（accept 到达会 clearRelayTracking 撤销本任务）
         cm.relayFailoverTask = cm.scheduler.schedule(() -> {
            if (!cm.connectionWon.get() && isGlobalRelayCurrent(cm, state, globalEpoch)) {
               VoxLinkMod.LOGGER.warn("[Relay] Global relay batch timeout (8s)");
               cm.currentRelayPeer.set(null);
               cm.relayFailoverTask = null;
               cm.notifyRelayFailed();
               JsonObject decline = new JsonObject();
               decline.addProperty("reason", "voxlink.relay.failed_no_candidates");
               cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_declined", decline, symPeer.clientId);
            }
         }, 8L, TimeUnit.SECONDS);
      }).exceptionally(e -> {
         if (!isGlobalRelayCurrent(cm, state, globalEpoch)) {
            return null;
         }
         VoxLinkMod.LOGGER.warn("[Relay] Global candidates fetch failed: {}", e == null ? "?" : e.getMessage());
         cm.notifyRelayFailed();
         JsonObject decline = new JsonObject();
         decline.addProperty("reason", "voxlink.relay.failed_no_candidates");
         cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_declined", decline, symPeer.clientId);
         return null;
      });
   }

   /** host→全局候选者的专用 mux 传输腿；就绪后挂 activeUdpTransports["xrelay-<id>"]。 */
   static void startXRelayLeg(ConnectionManager cm, RoomManager.RoomState state, RoomInfo.PeerInfo cand, int globalEpoch) {
      final String key = "xrelay_" + cand.clientId;
      if (!isGlobalRelayCurrent(cm, state, globalEpoch)) {
         return;
      }
      UdpHolePuncher puncher = new UdpHolePuncher();
      cm.applyPunchTemplate(puncher);
      try {
         puncher.createSocket();
      } catch (Exception e) {
         return;
      }
      cm.activeHolePunchers.put(key, puncher);
      puncher.punch(cand.mappedIp, cand.mappedPort)
         .orTimeout(8L, TimeUnit.SECONDS)
         .thenAccept(result -> {
            cm.activeHolePunchers.remove(key, puncher);
            if (!result.isSuccess() || !isGlobalRelayCurrent(cm, state, globalEpoch)) {
               puncher.close();
               return;
            }
            puncher.markSocketTransferred();
            ReliableUdpTransport t = new ReliableUdpTransport(result.getSuccessSocket(), new InetSocketAddress(cand.mappedIp, cand.mappedPort));
            t.enableMux();
            if (!isGlobalRelayCurrent(cm, state, globalEpoch)) {
               t.close();
               return;
            }
            cm.activeUdpTransports.put("xrelay-" + cand.clientId, t);
            t.start();
            VoxLinkMod.LOGGER.info("[Relay] xrelay leg to global candidate {} ready (mux)", cand.clientId);
         })
         .exceptionally(e -> {
            cm.activeHolePunchers.remove(key, puncher);
            puncher.close();
            return null;
         });
   }

   /** 候选者侧 v3：收到跨房 relay_setup → 建 host 专用 mux 腿 + sym 直连腿 → 桥接回执。 */
   static void handleCrossRoomRelaySetup(ConnectionManager cm, RoomManager.RoomState state, boolean setupAsHost,
                                         String setupReplyTo, String targetClientId, String targetIp, int targetPort, JsonObject data) {
      final String replyTo = setupAsHost && data.has("replyHostId")
         ? data.get("replyHostId").getAsString() : setupReplyTo;
      String hostIp = data.has("hostIp") ? data.get("hostIp").getAsString() : "";
      int hostPort = data.has("hostPort") ? data.get("hostPort").getAsInt() : 0;

      Runnable decline = () -> {
         cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), setupAsHost,
            "relay_declined", new JsonObject(), replyTo);
      };
      if (hostIp.isEmpty() || hostPort <= 0) {
         VoxLinkMod.LOGGER.warn("[Relay] crossRoom setup without host addr, decline");
         decline.run();
         return;
      }

      // ① 打通到请求方房主（专用腿，双方均 enableMux——线上字节=子通道帧）
      UdpHolePuncher hp = new UdpHolePuncher();
      cm.applyPunchTemplate(hp);
      try {
         hp.createSocket();
      } catch (Exception e) {
         decline.run();
         return;
      }
      cm.activeHolePunchers.put("xleg_host", hp);
      hp.punch(hostIp, hostPort)
         .orTimeout(8L, TimeUnit.SECONDS)
         .thenAccept(hr -> {
            cm.activeHolePunchers.remove("xleg_host");
            if (!hr.isSuccess()) {
               hp.close();
               VoxLinkMod.LOGGER.info("[Relay] xleg to requester host {}:{} failed, decline", hostIp, hostPort);
               decline.run();
               return;
            }
            hp.markSocketTransferred();
            ReliableUdpTransport hostLeg = new ReliableUdpTransport(hr.getSuccessSocket(), new InetSocketAddress(hostIp, hostPort));
            hostLeg.enableMux();
            hostLeg.start();
            cm.activeUdpTransports.put("xleg", hostLeg);

            // ② sym 直连腿（与 v2 房内同款：端口预测打洞）
            UdpHolePuncher cp = new UdpHolePuncher();
            cm.applyPunchTemplate(cp);
            try {
               cp.createSocket();
            } catch (Exception e) {
               decline.run();
               return;
            }
            cm.activeHolePunchers.put("xleg_sym", cp);
            cp.punchWithPortPrediction(targetIp, targetPort, cm.punchProfile().coneBackupPortRange)
               .orTimeout(15L, TimeUnit.SECONDS)
               .thenAccept(cr -> {
                  cm.activeHolePunchers.remove("xleg_sym");
                  if (!cr.isSuccess()) {
                     cp.close();
                     decline.run();
                     return;
                  }
                  cp.markSocketTransferred();
                  ReliableUdpTransport peerLeg = new ReliableUdpTransport(cr.getSuccessSocket(), new InetSocketAddress(targetIp, targetPort));
                  peerLeg.start();

                  // ③ 桥接：host 腿 mux 子通道 ↔ sym 直连腿
                  final int muxChan = cm.allocateRelayMuxChan();
                  if (muxChan < 0) {
                     // 通道号耗尽：诚实拒绝这次中继，绝不覆盖别人的会话。
                     // 本函数已建好两条腿，必须全部关掉，否则 socket/线程泄漏。
                     VoxLinkMod.LOGGER.warn("[Relay] crossRoom relay declined: no free mux channel");
                     try {
                        hostLeg.close();
                     } catch (Exception ignored) {
                     }
                     try {
                        peerLeg.close();
                     } catch (Exception ignored) {
                     }
                     cm.activeUdpTransports.remove("xleg", hostLeg);
                     decline.run();
                     return;
                  }
                  final String relayKey = "xmuxrelay-" + muxChan + "-" + (targetClientId != null ? targetClientId : "sym");
                  final ReliableUdpTransport fHostLeg = hostLeg;
                  RelayBridge.getInstance(cm.scheduler).startRelay(
                     relayKey,
                     "xhost-chan" + muxChan,
                     targetClientId != null ? targetClientId : "sym",
                     new RelayBridge.RelayLeg() {
                        @Override
                        public java.io.InputStream input() {
                           return fHostLeg.getSubstreamInput(muxChan);
                        }

                        @Override
                        public java.io.OutputStream output() {
                           return fHostLeg.getSubstreamOutput(muxChan);
                        }

                        @Override
                        public void close() {
                           try {
                              fHostLeg.closeSubstream(muxChan);
                           } catch (Exception e) {
                           }
                        }
                     },
                     RelayBridge.legOf(peerLeg),
                     // 会话结束即归还本进程分配的 mux 通道号
                     () -> cm.releaseRelayMuxChan(muxChan)
                  );

                  // ④ 回执请求方房主（跨房 relay_accept → host-<CODE> 归一投递）
                  JsonObject reply = new JsonObject();
                  reply.addProperty("forClientId", targetClientId != null ? targetClientId : "sym");
                  reply.addProperty("chan", muxChan);
                  reply.addProperty("crossRoom", true);
                  cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), setupAsHost, "relay_accept", reply, replyTo);
                  VoxLinkMod.LOGGER.info("[Relay] crossRoom relay armed: chan{} host-leg={} sym-leg={}:{}",
                     new Object[]{muxChan, hostLeg.isConnected(), targetIp, targetPort});
               })
               .exceptionally(e -> {
                  cm.activeHolePunchers.remove("xleg_sym");
                  cp.close();
                  decline.run();
                  return null;
               });
         })
         .exceptionally(e -> {
            cm.activeHolePunchers.remove("xleg_host");
            hp.close();
            decline.run();
            return null;
         });
   }
   static void handleRelayAccept(ConnectionManager cm, String from, JsonObject data) {

      RoomManager.RoomState state = cm.roomManager.currentRoom.get();

      if (state != null && state != RoomManager.PENDING) {

         String forClientId = data.has("forClientId") ? data.get("forClientId").getAsString() : null;

         // 玩家中继 v2：relay_accept 携带候选者在其 joiner 传输上分配的子通道号。
         // host 侧把该子通道桥到一个全新 MC socket（被中继房客的独立会话）。
         int muxChan = data.has("chan") ? data.get("chan").getAsInt() : 0;

         if (forClientId != null && muxChan > 0) {

            ReliableUdpTransport candidateTransport = cm.activeUdpTransports.get(from);

            if (candidateTransport == null) {
               // v3 跨房候选：专用传输腿挂在 xrelay-<clientId>
               candidateTransport = cm.activeUdpTransports.get("xrelay-" + from);
            }

            if (candidateTransport != null && candidateTransport.isMuxEnabled()) {

               int mcPort = state.roomInfo.getHostPort();

               P2PBridge.startUdpHostBridgeForRelayedClient(forClientId, from, candidateTransport, muxChan, mcPort, () -> {

                  // 被中继会话收尾：必须回收通道号，否则 7 个槽位迟早被占满，
                  // 后续房客就再也拿不到中继（表现为"房间越用越连不上"）。
                  // 同时只关自己这一条子通道，绝不碰候选者自己的 chan0 会话，
                  // 也不碰其他房客的子通道。
                  cm.releaseRelayMuxChan(muxChan);
                  VoxLinkMod.LOGGER.info("[Relay] relayed session {} via {} chan{} closed, channel released", forClientId, from, muxChan);

               });

               VoxLinkMod.LOGGER.info("[Relay] relay_accept from {} for {} chan={}, subchannel bridge armed", from, forClientId, muxChan);

               JsonObject notify = new JsonObject();

               notify.addProperty("connected", true);

               cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), true, "relay_notify", notify, forClientId);

            } else {

               // 候选者传输缺失/未 mux 化（如候选者刚好退出）：不通知 connected，
               // sym 侧 8s 超时自然走 failover 下一候选
               VoxLinkMod.LOGGER.warn("[Relay] relay_accept from {} but carrier transport missing/not mux, ignore", from);

            }

         } else if (forClientId != null) {

            // 旧版候选者（无 chan 字段）：v1 数据面已被实证为跨流污染，绝不接旧线

            VoxLinkMod.LOGGER.warn("[Relay] relay_accept without chan (legacy candidate {}), ignore (v1 relay data plane retired)", from);

         }

      }

   }
   static void handleRelayNotify(ConnectionManager cm, String from, JsonObject data) {

      RoomManager.RoomState state = cm.roomManager.currentRoom.get();

      if (state != null && state != RoomManager.PENDING) {

         if (cm.isTurnActive() && !cm.manualRelayInProgress) {
            if (VoxLinkMod.getConfig().isRelayEnabled() && cm.turnHotstandbyTransport == null) {
               String standbyIp = data.has("relayIp") ? data.get("relayIp").getAsString() : null;
               int standbyPort = data.has("relayPort") ? data.get("relayPort").getAsInt() : 0;
               if (standbyIp != null && standbyPort > 0) {
                  cm.establishHotstandby(state, standbyIp, standbyPort);
               }
            }
            VoxLinkMod.LOGGER.info("[Relay] Standby notify kept separate from active TURN state");
            return;
         }

         if (!cm.manualRelayInProgress) {
            VoxLinkMod.LOGGER.info("[Relay] Ignore late relay_notify after request completed");
            return;
         }

         if (data.has("connected") && data.get("connected").getAsBoolean()) {

            VoxLinkMod.LOGGER.info("[Relay] Received relay_notify(connected), relay ready");

            cm.relayConnectedSignaled = true;

            cm.clearRelayTracking();

            cm.connectionWon.set(true);

            // 成功路径补: 不重置 manualRelayInProgress 会让 AttemptingJoinScreen 误闪 3s 失败文字。
            cm.manualRelayInProgress = false;

            cm.relayProgressText = null;

            cm.manualRelayDeadline = 0L;

            state.roomInfo.setConnectionMode(Text.translatable("voxlink.relay.connected_via").withStyle(Text.Style.builder().color(Text.ChatFormat.YELLOW).build()));

            state.roomInfo.setUsingRelay(true);

         } else if (!VoxLinkMod.getConfig().isRelayEnabled()) {

            VoxLinkMod.LOGGER.info("[Relay] Relay disabled by config, reject relay_notify");

         } else {

            String relayIp = data.has("relayIp") ? data.get("relayIp").getAsString() : null;

            int relayPort = data.has("relayPort") ? data.get("relayPort").getAsInt() : 0;

            if (relayIp != null && relayPort > 0) {

               // TURN 已在承载：玩家中继仅作热备——punch 通中继玩家后只存不用，
               // 不进入下方建桥流程（防止与 TURN 桥双桥冲突）
               if (cm.isTurnActive() && cm.turnHotstandbyTransport == null) {
                  cm.establishHotstandby(state, relayIp, relayPort);
                  return;
               }

               VoxLinkMod.LOGGER.info("[Relay] Received relay_notify, punch to Cone {}:{}", relayIp, relayPort);

               state.roomInfo.setConnectionMode(Text.translatable("voxlink.relay.trying"));

               List<UdpHolePuncher> relayPunchers = new ArrayList<>();

               AtomicBoolean relayWon = new AtomicBoolean(false);

               String fRelayIp = relayIp;

               int fRelayPort = relayPort;



               for (int i = 0; i < cm.punchProfile().relaySocketCount; i++) {

                  UdpHolePuncher rp = new UdpHolePuncher();

                  cm.applyPunchTemplate(rp);



                  try {

                     rp.createSocket();

                  } catch (Exception e) {

                     continue;

                  }



                  relayPunchers.add(rp);

                  cm.activeHolePunchers.put("relay_to_cone_" + i, rp);

                  int idx = i;

                  // 复用前台打洞: 与 PunchCycleDirector 同参数、同端口预测
                  PunchParams relayParams = PunchParams.fromProfile(cm.punchProfile());
                  relayParams.timeoutMs = Math.min(relayParams.timeoutMs, PLAYER_RELAY_ROUND_MS);
                  rp.setPunchParams(relayParams);
                  rp.punchWithPortPrediction(fRelayIp, fRelayPort, cm.punchProfile().joinerMultiPortRange)

                     .orTimeout(PLAYER_RELAY_ROUND_MS + 2000L, TimeUnit.MILLISECONDS)

                     .thenAccept(

                        result -> {

                           if (!result.isSuccess()) {

                              PunchFailureClassifier.FailureReason reason = PunchFailureClassifier.classify(result);

                              cm.lastPunchResult = result.withReason(reason);

                              cm.activePunchParams = 

                                 PunchTuner.nextParams(cm.punchProfile(), cm.localNatClass, cm.remoteNatClass, 1, 8, reason, cm.lastPunchResult)

                              ;

                              cm.recordPunchFailure(reason, result.socketsReceivedPunch, result.socketsReceivedAck);

                           } else {

                              DatagramSocket socket = result.getSuccessSocket();

                              if (!relayWon.compareAndSet(false, true)) {

                                 try {

                                    rp.close();

                                 } catch (Exception var13x) {

                                 }

                              } else if (cm.connectionWon.compareAndSet(false, true)

                                 || cm.relayConnectedSignaled && !cm.activeUdpTransports.containsKey("relay_cone")) {

                                 VoxLinkMod.LOGGER.info("[Relay] Sym->Cone socket#{} punch success", idx);

                                 rp.markSocketTransferred();

                                 cm.stopAllPunchingAfterHostBridge();

                                 rp.stopPunch();



                                 for (UdpHolePuncher op : relayPunchers) {

                                    if (op != rp) {

                                       try {

                                          op.cancel();

                                          op.close();

                                       } catch (Exception var15) {

                                       }

                                    }

                                 }



                                 ReliableUdpTransport transport = new ReliableUdpTransport(socket, new InetSocketAddress(fRelayIp, fRelayPort));

                                 cm.activeUdpTransports.put("relay_cone", transport);

                                 transport.start();

                                 state.roomInfo.setConnectionMode(Text.translatable("voxlink.relay.connected_via"));

                                 state.roomInfo.setUsingRelay(true);

                                 cm.startUdpPunchBridge(state, transport);

                                 JsonObject readyData = new JsonObject();

                                 readyData.addProperty("clientId", state.roomInfo.getClientId());

                                 cm.signalingClient

                                    .sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), false, "relay_ready", readyData, "host")

                                    .exceptionally(e -> {

                                       VoxLinkMod.LOGGER.debug("relay_ready send failed: {}", e.getMessage());

                                       return null;

                                    });

                                 cm.scheduler.schedule(() -> {

                                    // 过程类消息: 房主静默, 仅日志
                                    if (!state.roomInfo.isHost()) {
                                       ClientThread.runOnClientThread(() -> {
                                          ChatSink.chat(Text.translatable("voxlink.relay.connected_via"));
                                       });
                                    } else {
                                       VoxLinkMod.LOGGER.info("[Relay] connected_via chat suppressed on host");
                                    }

                                 }, 2L, TimeUnit.SECONDS);

                              } else {

                                 try {

                                    rp.close();

                                 } catch (Exception var14) {

                                 }

                              }

                           }

                        }

                     )

                     .exceptionally(e -> {

                        if (!relayWon.get()) {

                           try {

                              rp.close();

                           } catch (Exception var6x) {

                           }



                           cm.activeHolePunchers.remove("relay_to_cone_" + idx);

                        }



                        return null;

                     });

               }



               cm.scheduler.schedule(() -> {

                  if (!relayWon.get() && !cm.connectionWon.get()) {

                     VoxLinkMod.LOGGER.warn("[Relay] Sym->Cone relay punch timeout (8s)");



                     for (UdpHolePuncher op : relayPunchers) {

                        try {

                           op.cancel();

                           op.close();

                        } catch (Exception var7x) {

                        }

                     }



                     cm.activeHolePunchers.entrySet().removeIf(e -> e.getKey().startsWith("relay_to_cone_"));

                     // 漏了这两步会让 manualRelayInProgress/currentRelayPeer 悬空:
                     // 导演每拍被 manualRelayInProgress 挡住, 下一次 fireAutoTurn 被静默吞
                     cm.clearRelayTracking();
                     cm.notifyRelayFailed();
                     cm.relayFailOrAuto(state, "voxlink.connection.relay_failed");

                  }

               }, 8L, TimeUnit.SECONDS);

            }

         }

      }

   }
   static void handleRelayDeclined(ConnectionManager cm, String from, JsonObject data) {

      RoomManager.RoomState state = cm.roomManager.currentRoom.get();
      if (state != null && state != RoomManager.PENDING && cm.isTurnActive() && !cm.manualRelayInProgress) {
         VoxLinkMod.LOGGER.info("[Relay] Standby player relay unavailable, keep active TURN state");
         return;
      }

      if (!cm.manualRelayInProgress) {
         VoxLinkMod.LOGGER.info("[Relay] Ignore late relay_declined after request completed");
         return;
      }

      cm.clearRelayTracking();

      cm.notifyRelayFailed();

      if (state != null && state != RoomManager.PENDING) {

         cm.relayFailOrAuto(state, "voxlink.connection.relay_failed");

      }

   }
   static String relayPeerId(ConnectionManager cm, RoomManager.RoomState state) {
      String cid = state != null ? state.roomInfo.getClientId() : null;
      if (cid != null && !cid.isEmpty()) {
         return cid;
      }
      return state != null && state.roomInfo.isHost() ? "host-" + state.roomInfo.getCode() : null;
   }
   static void scheduleRelayRegistrationRenewal(ConnectionManager cm, RoomManager.RoomState state, String natType, String ip, int port) {

      cm.scheduler

         .schedule(

            () -> {

               if (cm.roomManager.currentRoom.get() == state && !cm.connectionWon.get() && cm.relayPeerId(state) != null) {

                  if (ip != null && port > 0) {

                     boolean relayOk = VoxLinkMod.getConfig().isRelayEnabled();

                     cm.signalingClient

                        .registerRelayPeer(cm.relayPeerId(state), state.roomInfo.getCode(), state.roomInfo.getToken(), natType, ip, port, relayOk,
                           ProtocolNegotiator.selfSupports(ProtocolNegotiator.CAP_RELAY_MUX_V1) ? ProtocolNegotiator.CAP_RELAY_MUX_V1 : "")

                        .thenRun(() -> cm.scheduleRelayRegistrationRenewal(state, natType, ip, port))

                        .exceptionally(e -> {

                           VoxLinkMod.LOGGER.debug("relay renew failed: {}", e.getMessage());

                           return null;

                        });

                  }

               }

            },

            60L,

            TimeUnit.SECONDS

         );

   }
   static void handleRelayReady(ConnectionManager cm, String from, JsonObject data) {

      RoomManager.RoomState state = cm.roomManager.currentRoom.get();

      if (state != null && state != RoomManager.PENDING) {

         VoxLinkMod.LOGGER.info("[Relay] Received relay_ready from joiner {}, mark relay connected", from);

         cm.clearRelayTracking();

         // 成功路径补: 与 handleRelayNotify 同步, 避免 AttemptingJoinScreen 误闪失败文字。
         cm.manualRelayInProgress = false;

         cm.relayProgressText = null;

         cm.manualRelayDeadline = 0L;

         // 黄金打洞: 中继建桥不杀前台打洞, 只移交节奏控制权
         UdpPunchEngine.keepPunchingAfterRelayBridge(cm);
         if (cm.connectionWon.compareAndSet(false, true)) {
            state.roomInfo.setConnectionMode(Text.translatable("voxlink.relay.connected_via").withStyle(Text.Style.builder().color(Text.ChatFormat.YELLOW).build()));

            state.roomInfo.setUsingRelay(true);

         }

      }

   }
   /** 标准 TURN 失败后 60 秒内跳过它，让后续中继尝试直接走自研 v1；过期自动恢复。 */
   private static final long SKIP_STD_TURN_MS = 60_000L;
   private static final String SKIP_STD_TURN_UNTIL = "voxlink.stdTurn.skipUntil";

   private static boolean isStdTurnSkipped() {
      try {
         long until = Long.parseLong(System.getProperty(SKIP_STD_TURN_UNTIL, "0"));
         return System.currentTimeMillis() < until;
      } catch (NumberFormatException e) {
         return false;
      }
   }

   /** triggerTurnRelay 的 Future 形态：重置在途标记后重启一次中继（回落用）。 */
   static java.util.concurrent.CompletableFuture<Object> triggerTurnRelayFuture(ConnectionManager cm) {
      try {
         cm.turnInProgress = false;
         RelayOrchestrator.triggerTurnRelay(cm);
      } catch (Exception e) {
         VoxLinkMod.LOGGER.warn("[Turn] 回落自研 v1 失败: {}", e.getMessage());
      }
      return java.util.concurrent.CompletableFuture.completedFuture(Boolean.FALSE);
   }

   static void triggerTurnRelay(ConnectionManager cm) {
      cm.turnReadyApplied.set(false);
      if (cm.turnInProgress || cm.turnSession != null || cm.manualRelayInProgress) {
         return;
      }
      // 新 TURN 会话复位旧标记: turnSwitchedToP2p=true 会短路 20s turn_ready 兜底、
      // 自cancel 后台升级监视器、让按钮永久失效(1.1.5 TURN 审计 P1-3)
      cm.turnSwitchedToP2p = false;

      RoomManager.RoomState state = cm.roomManager.currentRoom.get();
      if (state == null || state == RoomManager.PENDING || state.roomInfo.isHost()) {
         return;
      }

      // 边缘情况：玩家点按钮的瞬间原打洞恰好打通——直连已赢，TURN 没有必要，直接放弃
      if (cm.connectionWon.get()) {
         VoxLinkMod.LOGGER.info("[Turn] direct connection already won, skip TURN request");
         return;
      }

      cm.turnInProgress = true;
      final int turnEpoch = cm.turnSessionEpoch.get();
      icu.wuhui.voxlink.ui.UiLogBus.push(0, "voxlink.logui.turn_relay");
      state.roomInfo.setConnectionMode(Text.translatable("voxlink.turn.connecting"));
      SignalingClient sc = cm.signalingClient;
      CompletableFuture
         .supplyAsync(() -> {
            List<TurnRelayClient.NodeInfo> nodes = TurnRelayClient.fetchNodeList(sc).join();
            if (nodes.isEmpty()) {
               throw new IllegalStateException("NO_NODES");
            }

            // 复用预热阶段的探测结果(60s 内), 避免重复 UDP RTT
            List<TurnRelayClient.ProbeResult> probed = TurnRelayClient.probeNodesCached(nodes).join();
            if (probed.isEmpty()) {
               throw new IllegalStateException("UNREACHABLE");
            }

            // 探测全超时不直接判死（弱网丢包下探测包全丢很常见）：照常 allocate+bind，
            // bind 自带重试，网络缓过来即可成功；真不通会以 BIND_FAILED_* 落到同一失败分支
            if (probed.get(0).rttMs < 0) {
               VoxLinkMod.LOGGER.warn("[Turn] all {} node probes timed out, attempting bind anyway (lossy network?)", probed.size());
            } else {
               VoxLinkMod.LOGGER.info("[Turn] guest picked node {} rtt={}ms load={}/{} (nodes={})",
                  probed.get(0).node.id, probed.get(0).rttMs, probed.get(0).node.sessions, probed.get(0).node.maxSessions, nodes.size());
               icu.wuhui.voxlink.ui.UiLogBus.push(0, "voxlink.logui.turn_node", probed.get(0).rttMs);
            }
            // 粘性：记住选中节点，下次选优享 8 折优惠（防近邻节点间反复横跳）
            TurnRelayClient.rememberGoodNode(probed.get(0).node.id);
            return probed.get(0).node;
         })
         .thenCompose(node -> {
            // 标准 TURN（双方 stdTurnV1 + 节点双栈 stdTurnPort>0）→ RFC 5766 流程；
            // 任一端旧版/节点未启用 → 自定义协议 v1（现有路径，零行为变化）
            // 标准 TURN 与自研 v1 互补：标准那条路失败（凭证/allocate/ChannelBind 任一环
            // 不通）时自动回落单端口自研协议，而不是判死整次中继。这是双协议混跑的前提。
            if (node.stdTurnPort > 0 && ProtocolNegotiator.hostSupportsStdTurn(state.roomInfo)
                  && !RelayOrchestrator.isStdTurnSkipped()) {
               VoxLinkMod.LOGGER.info("[Turn] node {} stdTurnPort={}, host stdTurnV1: 优先标准 TURN (RFC 5766)", node.id, node.stdTurnPort);
               return cm.startStdTurnGuestFlow(state, sc, node)
                  .<Object>handle((ok, err) -> {
                     boolean stdOk = err == null && Boolean.TRUE.equals(ok);
                     if (stdOk) {
                        return Boolean.TRUE;
                     }
                     VoxLinkMod.LOGGER.warn("[Turn] 标准 TURN 未建立({}), 回落自研 TURN v1（单端口）",
                        err != null ? err.getMessage() : "returned false");
                     
                     RelayOrchestrator.triggerTurnRelayFuture(cm);
                     return Boolean.FALSE;
                  })
                  .whenComplete((r, e) -> System.setProperty(SKIP_STD_TURN_UNTIL, Long.toString(
                     System.currentTimeMillis() + SKIP_STD_TURN_MS)));
            }
            icu.wuhui.voxlink.ui.UiLogBus.push(0, "voxlink.logui.turn_allocating");
            return TurnRelayClient.allocate(sc, state.roomInfo.getCode(), state.roomInfo.getClientId(), state.roomInfo.getToken(), node.id)
               .thenCompose(alloc -> {
            if (alloc == null) {
               throw new IllegalStateException("ALLOC_FAILED");
            }

            // 竞态二次检查：列表+测延迟+allocate 耗费数秒，期间直连可能已打通
            if (cm.connectionWon.get() && cm.turnSession == null) {
               TurnRelayClient
                  .release(sc, state.roomInfo.getCode(), state.roomInfo.getClientId(), state.roomInfo.getToken(), alloc.sessionIdHex)
                  .exceptionally(e -> null);
               throw new IllegalStateException("P2P_WON");
            }

            byte[] sid = new byte[16];

            for (int i = 0; i < 16; i++) {
               sid[i] = (byte)Integer.parseInt(alloc.sessionIdHex.substring(i * 2, i * 2 + 2), 16);
            }

            TurnRelayClient.TurnSession session =
               new TurnRelayClient.TurnSession(alloc.sessionIdHex, sid, alloc.host, alloc.port, TurnRelayClient.ROLE_GUEST, alloc.guestTicket, alloc.expireSec);
                        // 3 轮重试(每轮5发): 弱网单轮全丢很常见(实证 09-11 22:42 guest 5发全丢)
            int code = TurnRelayClient.bindWithRetry(session, 3);
            // code=4 对齐 host 容忍: 首发响应丢失重放被判冲突, 会话实际已绑定
            if (code == TurnRelayClient.BIND_ROLE_CONFLICT) {
               code = TurnRelayClient.BIND_OK;
               VoxLinkMod.LOGGER.info("[Turn] guest bind ROLE_CONFLICT tolerated (session already bound)");
            }
            if (code != TurnRelayClient.BIND_OK) {
               session.unbind();
               throw new IllegalStateException("BIND_FAILED_" + code);
            }

            // 1.1.5 写回屏障: 35s 总超时触发的 teardown 已把 turnInProgress 置 false 时,
            // 异步链在此中止写回(否则"复活"出无看门狗的孤儿会话, 审计 P1-1)
            if (!cm.turnInProgress || turnEpoch != cm.turnSessionEpoch.get()) {
               session.unbind();
               VoxLinkMod.LOGGER.warn("[Turn] guest flow cancelled during bind (timeout teardown won), discard session");
               throw new IllegalStateException("TURN_CANCELLED");
            }

            cm.turnSession = session;
            cm.startTurnKeepalive(session);
            VoxLinkMod.LOGGER.info("[Turn] guest session {} bound via {}:{}, sending turn_alloc", alloc.sessionIdHex.substring(0, 8), alloc.host, alloc.port);
            UdpPath.Codec codec = new TurnRelayClient.TurnPathCodec(sid, TurnRelayClient.ROLE_GUEST, TurnRelayClient.ROLE_HOST);
            ReliableUdpTransport transport = new ReliableUdpTransport(session.socket, session.endpoint(), codec);
            // TURN 路径密钥现场重派生, 不沿用打洞阶段的 activePunchAuthKey:
            // 打洞阶段密钥可能陈旧(重进房/join_request 被 defer), 沿用会与 host 互丢
            // (实证 RBW6HX 1.1.4: TURN path up 后双方互丢 rudp-data, 30s 内链路死亡)
            byte[] turnAuthKey = cm.derivePunchAuthKey(state, null, true);
            if (turnAuthKey != null) {
               transport.setAuthKey(turnAuthKey);
               cm.activePunchAuthKey = turnAuthKey;
               VoxLinkMod.LOGGER.info("[PunchAuth] TURN transport auth enabled (guest side)");
            } else {
               VoxLinkMod.LOGGER.info("[PunchAuth] TURN transport without auth (host caps missing)");
            }
            // 互操作降级开关: 对端为旧引擎(未武装密钥)时连续认证失败自动回明文, 不再互丢致死
            transport.allowAuthDowngradeForInterop();
            // TURN载具补接ICE重启回调
            transport.setOnIceRestartRequested(cm::triggerIceRestart);

            cm.turnTransport = transport;
            cm.turnPeerId = "host";

            JsonObject data = new JsonObject();
            data.addProperty("sessionId", alloc.sessionIdHex);
            data.addProperty("host", alloc.host);
            data.addProperty("port", alloc.port);
            data.addProperty("ticket", alloc.hostTicket);
            data.addProperty("expire", alloc.expireSec);
            data.addProperty("clientId", state.roomInfo.getClientId());
            // 显式声明本端 punchAuthV1 能力: host 侧 TURN 建链时据此直接派生密钥,
            // 不再依赖 host 本地 peer 表(join_request 被 defer 时表项可能缺失/陈旧)
            data.addProperty("punchAuth", ProtocolNegotiator.selfSupports(ProtocolNegotiator.CAP_PUNCH_AUTH_V1));
            // 显式声明 residentBridgeV1：host 据此对 TURN 载具开 mux（本端按 hostCapabilities 对称开门）
            data.addProperty("residentBridge", ProtocolNegotiator.selfSupports(ProtocolNegotiator.CAP_RESIDENT_BRIDGE_V1));
            return sc
               .sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), false, "turn_alloc", data, "host")
               .thenApply(r -> session);
               })
               .thenApply(s -> (Object)s);
         })
                  // 35s: bind 升级为 3 轮重试后最长 ~16s, 加上列表/探测/allocate 需要更大总预算
         .orTimeout(35L, TimeUnit.SECONDS)
         .whenComplete((session, ex) -> {
            if (ex != null || session == null) {
               VoxLinkMod.LOGGER.warn("[Turn] guest flow failed: {}", ex != null ? ex.getMessage() : "null");
               cm.teardownTurn(state, "voxlink.turn.failed");
            } else {
               // host 数据面就绪回执有 20s 兜底（handleTurnReady 到达即 start+桥接）
               // 保险 v2: 20s 先强制补拉一次再判死; 信令不健康时延寿重查, 总窗≤65s(≤90s 有界)
               cm.scheduler.schedule(() -> cm.turnReadyWatchdog(state, 0), 20L, TimeUnit.SECONDS);
            }
         });
   }
   static void startAutoRelayDirector(ConnectionManager cm, RoomManager.RoomState state) {
      cm.stopAutoRelayDirector();
      // 实验室：禁自动中继，让打洞有完整时间打穿（同网段 sameIp 恒真会 2.4s 抢走机会）
      if (cm.labDisableAutoRelay) {
         VoxLinkMod.LOGGER.info("[Lab] auto relay director disabled for this session");
         return;
      }
      cm.autoRelayDirectorTask = cm.scheduler.scheduleAtFixedRate(() -> {
         try {
            if (cm.roomManager.currentRoom.get() != state) {
               cm.stopAutoRelayDirector();
               return;
            }
            if (cm.connectionWon.get()) {
               // 判胜未证实（直连还没收到对端帧）：待命，不动作
               if (cm.isTurnActive() || !cm.isDirectUnconfirmed()) {
                  cm.stopAutoRelayDirector();
               }
               return;
            }

            // 已有任何中继在途/在跑：不重复触发
            if (cm.isTurnActive() || cm.isTurnInProgress() || cm.manualRelayInProgress) {
               return;
            }

            long punchMs = cm.punchUiStartMs > 0L ? System.currentTimeMillis() - cm.punchUiStartMs : 0L;
            maybeRunSelfLoopback(cm, state);
            // 智能触发 v2: 与旧三档并存, 更早且更准
            String v2 = RelayTriggerV2.decide(v2Evidence(cm, state, punchMs));
            if (v2 != null) {
               VoxLinkMod.LOGGER.info("[AutoRelay] v2 trigger: reason={}, punchMs={}", v2, punchMs);
            }
            String early = v2 != null ? v2 : RelayEarlyTier.decide(earlyEvidence(cm, state, punchMs));
            if (punchMs < 10_000L && early == null) {
               return;
            }

            // 零收包只作早档(tierA)前提：半开场景(收过控制包但 MC 建连无望)
            // 此前所有档位被一票否决，玩家无限空转打洞
            boolean recvEver = cm.sessionPunchRecvEver.get();
            boolean tierA = !recvEver && cm.isDeadNatCombo(state) && punchMs >= 15_000L;
            boolean tierB = (cm.sessionPredictionOffCount.get() >= 10 || cm.isSamePublicIpAsHost(state)) && punchMs >= 30_000L;
            boolean tierC = punchMs >= 45_000L;
            if (!(tierA || tierB || tierC) && early == null) {
               return;
            }

            // 轮次推进时重置尝试位
            int round = cm.continuousRetryRound.get();
            if (round != cm.autoRelayArmedRound) {
               cm.autoRelayArmedRound = round;
               cm.autoRelayTurnAttempted = false;
               cm.autoRelayPlayerAttempted = false;
            }
            if (cm.autoRelayTurnAttempted && cm.autoRelayTurnUnhealthy && !turnUnhealthyActive(cm)) {
               cm.autoRelayTurnAttempted = false;
               cm.autoRelayTurnUnhealthy = false;
            }
            boolean canFireTurn = !turnUnhealthyActive(cm) && !cm.autoRelayTurnAttempted;
            if (!canFireTurn && cm.autoRelayPlayerAttempted) {
               return;
            }

            VoxLinkMod.LOGGER.info(
               "[AutoRelay] evidence tier hit (punchMs={}, predOff={}, deadCombo={}, sameIp={}, recvEver={}, early={}), auto relay",
               punchMs, cm.sessionPredictionOffCount.get(), cm.isDeadNatCombo(state), cm.isSamePublicIpAsHost(state), recvEver,
               early != null ? early : "none"
            );
            cm.fireAutoRelay(state);
         } catch (Exception e) {
            VoxLinkMod.LOGGER.debug("[AutoRelay] director tick error: {}", e.getMessage());
         }
      }, 1L, 1L, TimeUnit.SECONDS);
   }
   /** v2 证据: 全部取会话内单调时钟, 回环探测有歧义一律当"打得通"。 */
   /**
    * 同公网 IP 时跑一次回环自探测: 从打洞 socket 打自己的公网映射。
    * 收到回包=本侧可回环(按通用规则继续等); 无回包=确认打不通(立即切中继)。
    */
   static void maybeRunSelfLoopback(ConnectionManager cm, RoomManager.RoomState state) {
      if (cm.selfLoopbackState != 0) {
         return;
      }
      if (!cm.isSamePublicIpAsHost(state)) {
         return;
      }
      String ip = state.roomInfo.getMyMappedIp();
      int port = state.roomInfo.getMyMappedPort();
      if (ip == null || port <= 0) {
         return;
      }
      icu.wuhui.voxlink.network.UdpHolePuncher puncher = null;
      for (icu.wuhui.voxlink.network.UdpHolePuncher p : cm.activeHolePunchers.values()) {
         if (p != null && p.getSocket() != null && !p.getSocket().isClosed()) {
            puncher = p;
            break;
         }
      }
      if (puncher == null) {
         return;
      }
      final icu.wuhui.voxlink.network.UdpHolePuncher target = puncher;
      final String fIp = ip;
      final int fPort = port;
      cm.selfLoopbackState = 1;
      cm.scheduler.execute(() -> {
         boolean looped = target.probeSelfLoopback(fIp, fPort, 300L);
         // 有歧义(异常/无 socket)一律当"打得通", 不误切
         cm.selfLoopbackState = looped ? 1 : 2;
         VoxLinkMod.LOGGER.info("[AutoRelay] self loopback probe {}:{} -> {}", fIp, fPort, looped ? "reachable" : "unreachable");
      });
   }

   static RelayTriggerV2.Evidence v2Evidence(ConnectionManager cm, RoomManager.RoomState state, long punchMs) {
      boolean sameIp = cm.isSamePublicIpAsHost(state);
      // selfLoopbackState: 0=未探测 1=能回环 2=确认打不通
      boolean sameIpUnreachable = sameIp && cm.selfLoopbackState == 2;
      boolean deadCombo = cm.isDeadNatCombo(state);
      return new RelayTriggerV2.Evidence(
         punchMs, sameIpUnreachable, deadCombo,
         cm.peerConfirmedPunching, cm.sessionPunchRecvEver.get(),
         cm.firstSweepDoneMs > 0L, cm.firstSweepDoneMs,
         MonotonicClock.nowMs()
      );
   }

   static RelayEarlyTier.Evidence earlyEvidence(ConnectionManager cm, RoomManager.RoomState state, long punchMs) {
      int reachable = 0;
      int attempted = 0;
      if (cm.stunProbeResult != null) {
         reachable = cm.stunProbeResult.reachableStunUrls.size();
         attempted = cm.stunProbeResult.serverResults.size();
      }
      // offer期sameCgnat也算同IP
      boolean sameCgnat = state != null && state.roomInfo != null && state.roomInfo.isSameCgnat();
      return new RelayEarlyTier.Evidence(
         // 单调时钟: 起点与 now 必须同源, 否则 NTP 跳变会让 wait 瞬间满足
         MonotonicClock.nowMs(), punchMs, cm.hostPunchingSinceMs, cm.hostTrickleFirstMs,
         cm.lastPunchInfoSentMs(), cm.sessionPunchSent(), reachable, attempted,
         cm.isSamePublicIpAsHost(state) || sameCgnat, cm.isDeadNatCombo(state), cm.sessionPunchRecvEver.get()
      );
   }
   static void stopAutoRelayDirector(ConnectionManager cm) {
      ScheduledFuture<?> f = cm.autoRelayDirectorTask;
      if (f != null) {
         f.cancel(false);
         cm.autoRelayDirectorTask = null;
      }
   }
   static void fireAutoRelay(ConnectionManager cm, RoomManager.RoomState state) {
      if (!turnUnhealthyActive(cm) && !cm.autoRelayTurnAttempted) {
         cm.fireAutoTurn(state);
      } else if (!cm.autoRelayPlayerAttempted) {
         cm.fireAutoPlayerRelay(state);
      }
   }
   static void fireAutoTurn(ConnectionManager cm, RoomManager.RoomState state) {
      cm.autoRelayTurnAttempted = true;
      cm.autoRelayMode = true;
      icu.wuhui.voxlink.ui.UiLogBus.push(0, "voxlink.logui.auto_turn");
      state.roomInfo.setConnectionMode(Text.translatable("voxlink.auto_relay.turn"));
      VoxLinkMod.LOGGER.info("[AutoRelay] auto TURN fired");
      cm.triggerTurnRelay();
   }
   static void fireAutoPlayerRelay(ConnectionManager cm, RoomManager.RoomState state) {
      cm.autoRelayPlayerAttempted = true;
      cm.autoRelayMode = true;
      icu.wuhui.voxlink.ui.UiLogBus.push(0, "voxlink.logui.auto_player_relay");
      state.roomInfo.setConnectionMode(Text.translatable("voxlink.auto_relay.player"));
      VoxLinkMod.LOGGER.info("[AutoRelay] auto player relay fired");
      cm.triggerManualRelay();
   }
   static void relayFailOrAuto(ConnectionManager cm, RoomManager.RoomState state, String reasonKey) {
      if (cm.autoRelayMode) {
         cm.autoRelayFailoverOrEnd(state, reasonKey);
      } else {
         cm.showConnectFailed(state, reasonKey);
      }
   }
   static void autoRelayFailoverOrEnd(ConnectionManager cm, RoomManager.RoomState state, String reasonKey) {
      if (state == null || state == RoomManager.PENDING) {
         state = cm.roomManager.currentRoom.get();
      }
      if (state == null || state == RoomManager.PENDING) {
         cm.autoRelayMode = false;
         return;
      }

      if (!turnUnhealthyActive(cm) && !cm.autoRelayTurnAttempted) {
         cm.fireAutoTurn(state);
         return;
      }
      if (!cm.autoRelayPlayerAttempted) {
         cm.fireAutoPlayerRelay(state);
         return;
      }

      // 两条道都尽：不弹失败屏，交回打洞，诚实文案
      cm.autoRelayMode = false;
      VoxLinkMod.LOGGER.warn("[AutoRelay] both relay paths exhausted ({}), back to punching", reasonKey);
      icu.wuhui.voxlink.ui.UiLogBus.push(2, "voxlink.logui.auto_relay_exhausted");
      state.roomInfo.setConnectionMode(Text.translatable("voxlink.auto_relay.exhausted"));

      // 旧注释声称"持续重试仍活着"——实际首桥建立时 stopAllPunchingAfterHostBridge 已杀打洞,
      // 轮次随之冻结, 两道耗尽后会话静默挂死(无打洞/无中继/无失败屏)。房客侧诚实复位并复活:
      // 桥已拆/从未建立才复位 connectionWon; 再走与打洞失败同一条 enterContinuousRetryRound 链
      // (零收包终局/能力缺失由其内部分流); 复活不了至少给终态失败屏, 不再无声挂死
      if (!state.roomInfo.isHost()) {
         if (cm.connectionWon.get() && !cm.isTurnActive() && !cm.isManualRelayInProgress()
            && (P2PBridge.getJoinerCarrier() == null || !P2PBridge.getJoinerCarrier().isConnected())) {
            cm.connectionWon.set(false);
         }

         if (!cm.connectionWon.get() && !cm.isTurnActive() && !cm.isTurnInProgress()
            && !cm.isManualRelayInProgress() && !cm.connectionCycleActive.get()) {
            cm.stopAllPunchingForRelay();
            cm.continuousRetryCancelled.set(false);
            cm.connectionCycleActive.set(true);
            try {
               if (!cm.enterContinuousRetryRound(state)) {
                  cm.connectionCycleActive.set(false);
                  cm.showConnectFailedFinal(state, reasonKey);
               }
            } catch (Exception reviveEx) {
               cm.connectionCycleActive.set(false);
               VoxLinkMod.LOGGER.warn("[AutoRelay] revive punching failed: {}", String.valueOf(reviveEx));
               cm.showConnectFailedFinal(state, reasonKey);
            }
         }
      }
   }
   /**
    * 中继"真连接验证"看门狗。
    *
    * <p>判据只有一条：<b>已见到下行字节之后</b>，下行停滞超过 RELAY_DOWNLINK_FRESH_MS 才判这道死。
    * 此前有一道"武装后 25s 内没见到任何下行字节就判死换道"的窗口，已移除——它把
    * "玩家还没来得及/还没连上 MC"误判成"中继链路建立但不可用"。中继桥从建好到玩家真正
    * 连上之间隔着一段任何人都无法压缩的时间（复制地址、切窗口、粘贴、MC 加载、世界同步），
    * 25s 完全不够，而判死的代价是拆掉一条其实完全健康的中继链路并触发换道。
    *
    * <p>链路本身的存活由传输层负责：RUDP 沉默判死/重传超限会关掉载具，
    * 桥侧的accept 循环随之收尾。这里只额外负责"链路活着但数据停了"这一种情况。
    */
   static void armRelayVerifyWatchdog(ConnectionManager cm, RoomManager.RoomState state, boolean turnPath) {
      cm.cancelRelayVerifyWatchdog();
      P2PBridge.resetJoinerDownlink();
      final long armMs = System.currentTimeMillis();
      final java.util.concurrent.atomic.AtomicBoolean verified = new java.util.concurrent.atomic.AtomicBoolean(false);
      cm.relayVerifyWatchdogTask = cm.scheduler.scheduleAtFixedRate(() -> {
         try {
            if (ConnectionHelper.isMcTrulyConnected()) {
               // 连接已验证。**不要就此结束看门狗**——中继者随时可能掉线，
               // 掉线后必须有人立刻发现并救援，否则玩家会卡在断链上等传输层
               // 慢慢判死（24~60 秒），"无感"无从谈起。
               // 这里只做一次性的验证收尾，然后转成"存活守护"继续跑。
               if (!verified.get()) {
                  verified.set(true);
                  cm.autoRelayMode = false;
                  P2PBridge.stopJoinerJournal();
                  if (!turnPath) {
                     // 玩家中继模式：起后台直连探测（GoldenPunch 并行的胜出升级路径）
                     cm.startRelayBgProbe(state);
                  }
                  VoxLinkMod.LOGGER.info("[AutoRelay] relay verified ({} path, {}ms), now guarding carrier liveness",
                     turnPath ? "turn" : "player", System.currentTimeMillis() - armMs);
               }

               // 已验证连接：只盯"承载是否还活着"。死了就走救援链（先退 TURN 接住）。
               if (!P2PBridge.isJoinerCarrierAlive()) {
                  VoxLinkMod.LOGGER.warn("[AutoRelay] carrier died after connect ({} path), rescue now", turnPath ? "turn" : "player");
                  cm.cancelRelayVerifyWatchdog();
                  P2PBridge.stopJoinerJournal();
                  cm.onRelayVerifyDead(state, turnPath);
               }
               return;
            }

            if (!P2PBridge.isRunning() || cm.roomManager.currentRoom.get() != state) {
               cm.cancelRelayVerifyWatchdog();
               return;
            }

            // 管道本身已死（中继者掉线 / 传输沉默判死 / 重传超限）：
            // 这时候不论玩家有没有连上都该立刻换道——死管道不会自己变活。
            // 这是移除早期"25s 无下行即判死"后留下的空白：那道窗口误伤太狠（玩家
            // 还没来得及点加入就判死健康链路），但完全删掉又会漏掉"管道确实死了"。
            // 用传输存活状态作判据即可两者兼顾：没连上 + 管道死 = 真失败，必须换。
            if (!P2PBridge.isJoinerCarrierAlive()) {
               VoxLinkMod.LOGGER.warn(
                  "[AutoRelay] relay carrier dead ({} path, connectedToMc={}), failover now",
                  turnPath ? "turn" : "player", ConnectionHelper.isMcTrulyConnected()
               );
               cm.cancelRelayVerifyWatchdog();
               cm.autoRelayMode = false;
               P2PBridge.stopJoinerJournal();
               cm.onRelayVerifyDead(state, turnPath);
               return;
            }

            if (P2PBridge.hasJoinerDownlink()) {
               // 见过下行字节 = 这一道确实在搬数据；此后只盯"停滞"这一种失败
               if (!P2PBridge.isJoinerDownlinkFresh(ConnectionManager.RELAY_DOWNLINK_FRESH_MS)) {
                  VoxLinkMod.LOGGER.warn("[AutoRelay] relay downlink stalled {}ms after first byte, failover", ConnectionManager.RELAY_DOWNLINK_FRESH_MS);
                  cm.cancelRelayVerifyWatchdog();
                  cm.autoRelayMode = false;
                  P2PBridge.stopJoinerJournal();
                  cm.onRelayVerifyDead(state, turnPath);
               }
               return;
            }

            // 尚未见到下行字节：不判死。可能是玩家还没连进来，也可能是链路单通坏了。
            // 用长周期留痕供诊断，但不做任何破坏性动作——真坏了由传输层判死收口。
            long waitedMs = System.currentTimeMillis() - armMs;
            if (waitedMs >= 60_000L && waitedMs / 60_000L != (waitedMs - 1000L) / 60_000L) {
               VoxLinkMod.LOGGER.info(
                  "[AutoRelay] relay armed {}s, no downlink yet (waiting for MC client), bridge={} carrierAlive={}",
                  waitedMs / 1000L, P2PBridge.isRunning(), P2PBridge.isJoinerCarrierAlive()
               );
            }
         } catch (Exception e) {
            VoxLinkMod.LOGGER.debug("[AutoRelay] verify watchdog error: {}", e.getMessage());
         }
      }, 1L, 1L, TimeUnit.SECONDS);
   }
   static void cancelRelayVerifyWatchdog(ConnectionManager cm) {
      ScheduledFuture<?> f = cm.relayVerifyWatchdogTask;
      if (f != null) {
         f.cancel(false);
         cm.relayVerifyWatchdogTask = null;
      }
   }
   static void onRelayVerifyDead(ConnectionManager cm, RoomManager.RoomState state, boolean turnPath) {
      VoxLinkMod.LOGGER.warn("[AutoRelay] relay path verified DEAD ({}), seamless failover starting", turnPath ? "turn" : "player");
      icu.wuhui.voxlink.ui.UiLogBus.push(2, "voxlink.logui.auto_relay_dead");
      cm.carrierSwapFrom = turnPath ? "turn" : "player";
      if (turnPath) {
         cm.autoRelayTurnUnhealthy = true;
         cm.autoRelayTurnUnhealthyAtMs = System.currentTimeMillis();
         if (!cm.autoRelayPlayerAttempted) {
            cm.fireAutoPlayerRelay(state);
         } else {
            // 玩家中继也试过：诚实失败
            cm.teardownTurn(state, "voxlink.turn.failed");
         }
      } else {
         // 玩家中继（中继者）死了。用户定的优先级：**先退 TURN 把玩家接住**，
         // 保证不中断、玩家无感；接住之后由 TURN 路径的黄金打洞继续跑
         // （0~3min 强打抢直连、3~6min 再找玩家中继做热备），任一抢到就热切换升级。
         //
         // 顺序不能反过来：直接去切另一个玩家中继意味着玩家要等一整轮打洞+建桥
         // （十几秒起），中间完全是断的——"无感"就没了。TURN 是现成的、能立刻接住的。
         if (!turnUnhealthyActive(cm) && !cm.autoRelayTurnAttempted) {
            cm.fireAutoTurn(state);
            return;
         }
         // TURN 不可用（本会话已试过/被标记不健康）：只能再找玩家中继或回到打洞。
         // 用户同时要求"不能无条件无限找"——房间资源要留给所有人，因此这里
         // 复用原有的"两道都尽"兜底（autoRelayFailoverOrEnd 内含轮次推进与终局判定）。
         cm.stopRelay();
         cm.autoRelayFailoverOrEnd(state, "voxlink.relay.failed");
      }
   }
   static boolean tryCarrierSwap(ConnectionManager cm, RoomManager.RoomState state, ReliableUdpTransport newTransport) {
      String from = cm.carrierSwapFrom;
      if (from == null || !P2PBridge.isRunning() || P2PBridge.getJoinerCarrier() == null) {
         return false;
      }

      cm.carrierSwapFrom = null;
      byte[] uplinkJournal = P2PBridge.takeJoinerUplinkJournal();
      boolean swapped = P2PBridge.swapJoinerCarrier(newTransport, uplinkJournal);
      if (!swapped) {
         VoxLinkMod.LOGGER.warn("[AutoRelay] carrier swap failed (no local bridge?), falling back to fresh bridge");
         return false;
      }

      if (uplinkJournal != null && uplinkJournal.length > 0) {
         VoxLinkMod.LOGGER.info("[AutoRelay] uplink journal seeded {} bytes onto new carrier", uplinkJournal.length);
      }

      // 拆旧道
      if ("turn".equals(from)) {
         cm.teardownTurnQuietly();
      } else if ("player".equals(from)) {
         cm.stopRelay();
      }

      cm.armRelayVerifyWatchdog(state, !"player".equals(from));
      icu.wuhui.voxlink.ui.UiLogBus.push(1, "voxlink.logui.auto_relay_swapped");
      return true;
   }
   static void stopAutoRelayAll(ConnectionManager cm) {
      cm.cancelAutoRelayDirectorArm();
      cm.stopAutoRelayDirector();
      cm.cancelRelayVerifyWatchdog();
      cm.cancelRelayBgProbe();
      cm.pendingCarrierSwapTransport = null;
      cm.carrierSwapFrom = null;
      cm.autoRelayMode = false;
      cm.autoRelayTurnAttempted = false;
      cm.autoRelayTurnUnhealthy = false;
      cm.autoRelayPlayerAttempted = false;
      cm.autoRelayArmedRound = -1;
   }
   static void scheduleAutoRelayDirectorArm(ConnectionManager cm) {
      ScheduledFuture<?> old = cm.autoRelayArmWaiterTask;
      if (old != null) {
         old.cancel(false);
      }

      cm.autoRelayArmWaiterTask = cm.scheduler.scheduleWithFixedDelay(() -> {
         try {
            RoomManager.RoomState state = cm.roomManager.currentRoom.get();
            if (state == null || cm.connectionWon.get()) {
               cm.cancelAutoRelayDirectorArm();
               return;
            }

            if (state != RoomManager.PENDING) {
               cm.cancelAutoRelayDirectorArm();
               if (!state.roomInfo.isHost()) {
                  cm.startAutoRelayDirector(state);
               }
            }
         } catch (Exception e) {
            VoxLinkMod.LOGGER.debug("[AutoRelay] arm waiter error: {}", e.getMessage());
         }
      }, 1L, 1L, TimeUnit.SECONDS);
   }
   static void cancelAutoRelayDirectorArm(ConnectionManager cm) {
      ScheduledFuture<?> f = cm.autoRelayArmWaiterTask;
      if (f != null) {
         f.cancel(false);
         cm.autoRelayArmWaiterTask = null;
      }
   }
   static void startRelayBgProbe(ConnectionManager cm, RoomManager.RoomState state) {
      cm.cancelRelayBgProbe();
      final long deadlineMs = System.currentTimeMillis() + 600_000L;
      cm.relayBgProbeTask = cm.scheduler.scheduleAtFixedRate(() -> {
         try {
            if (cm.roomManager.currentRoom.get() != state || System.currentTimeMillis() > deadlineMs) {
               cm.cancelRelayBgProbe();
               return;
            }

            ReliableUdpTransport relayLeg = cm.activeUdpTransports.get("relay_cone");
            if (relayLeg == null || !relayLeg.isConnected()) {
               cm.cancelRelayBgProbe();
               return;
            }

            String ip = state.roomInfo.getHostMappedIp();
            int port = state.roomInfo.getHostMappedPort();
            if (ip == null || port <= 0) {
               return;
            }

            UdpHolePuncher probe = new UdpHolePuncher();
            cm.applyPunchTemplate(probe);
            try {
               probe.createSocket();
            } catch (Exception e) {
               return;
            }

            probe
               .punch(ip, port)
               .orTimeout(5L, TimeUnit.SECONDS)
               .thenAccept(r -> {
                  if (r.isSuccess()) {
                     VoxLinkMod.LOGGER.info("[Relay] bg direct probe: host answered — direct viable (seamless upgrade lands with cross-room iteration)");
                  }
                  probe.close();
               })
               .exceptionally(e -> {
                  probe.close();
                  return null;
               });
         } catch (Exception e) {
            VoxLinkMod.LOGGER.debug("[Relay] bg probe tick error: {}", e.getMessage());
         }
      }, 30L, 30L, TimeUnit.SECONDS);
   }
   static void cancelRelayBgProbe(ConnectionManager cm) {
      ScheduledFuture<?> f = cm.relayBgProbeTask;
      if (f != null) {
         f.cancel(false);
         cm.relayBgProbeTask = null;
      }
   }
   static void handleRelaySetup(ConnectionManager cm, String from, JsonObject data) {
      // 候选者若本身就是房主，它没有"自家房主"可回执：只能按 relay_setup 里的 replyHostId
      // 直投请求方房主（服务端把 to=host-<CODE> 落到对方房间并归一成该房房主的 pollerID）
      RoomManager.RoomState setupState = cm.roomManager.currentRoom.get();
      final boolean setupAsHost = setupState != null
         && setupState != RoomManager.PENDING
         && setupState.roomInfo.isHost();
      final String setupReplyTo = setupAsHost && data.has("replyHostId")
         ? data.get("replyHostId").getAsString()
         : "host";
      if (setupAsHost && "host".equals(setupReplyTo)) {
         VoxLinkMod.LOGGER.warn("[Relay] 被选为候选但对方未留 replyHostId（旧版房主），回执可能落到本房房主");
      }


      if (!VoxLinkMod.getConfig().isRelayEnabled()) {

         RoomManager.RoomState state = cm.roomManager.currentRoom.get();

         if (state != null && state != RoomManager.PENDING) {

            cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), setupAsHost, "relay_declined", new JsonObject(), setupAsHost ? setupReplyTo : from);

         }

      } else {

         RoomManager.RoomState state0 = cm.roomManager.currentRoom.get();

         if (state0 != null && state0 != RoomManager.PENDING) {

            String targetClientId = data.has("targetClientId") ? data.get("targetClientId").getAsString() : null;

            String targetIp = data.has("targetIp") ? data.get("targetIp").getAsString() : null;

            int targetPort = data.has("targetPort") ? data.get("targetPort").getAsInt() : 0;

            if (targetIp != null && targetPort > 0) {

               // v3 跨房分支：请求来自他房房主（crossRoom 标记）——不复用本端 joiner
               // 传输（那连的是自己房主，v1 跨房注入的病根），改建专用 mux 腿
               if (data.has("crossRoom") && !data.get("crossRoom").isJsonNull() && data.get("crossRoom").getAsBoolean()) {
                  handleCrossRoomRelaySetup(cm, state0, setupAsHost, setupReplyTo, targetClientId, targetIp, targetPort, data);
                  return;
               }

               RoomManager.RoomState state = cm.roomManager.currentRoom.get();

               // 玩家中继 v2（2026-10-05）：被中继会话必须走本端"joiner"传输的 mux 子通道。
               // v1 曾在此处复用任意已连接传输转发裸流——包括连到别的房间 host 的传输，
               // 两条 MC 会话字节交错+InputStream 双读者互抢，从未真正可用（本地实验实证）。
               // 旧版 host（未声明 relayMuxV1）或本端传输未 mux 化：一律婉拒，绝不走 v1 坏接线。
               ReliableUdpTransport hostTransport = cm.activeUdpTransports.get("joiner");

               boolean muxUsable = hostTransport != null && hostTransport.isConnected() && hostTransport.isMuxEnabled();

               if (!muxUsable) {

                  if (!ProtocolNegotiator.hostSupportsRelayMux(state0.roomInfo)) {

                     VoxLinkMod.LOGGER.info("[Relay] host lacks relayMuxV1, decline relay_setup (v1 relay data plane was broken, never wire it)");

                  } else {

                     VoxLinkMod.LOGGER.warn("[Relay] own transport to host not mux-enabled, decline relay_setup");

                  }

                  cm.signalingClient.sendSignal(state0.roomInfo.getCode(), state0.roomInfo.getToken(), setupAsHost, "relay_declined", new JsonObject(), setupAsHost ? setupReplyTo : from);

                  return;

               }



               if (hostTransport != null) {

                  List<UdpHolePuncher> conePunchers = new ArrayList<>();

                  AtomicBoolean coneWon = new AtomicBoolean(false);

                  String fTargetIp = targetIp;

                  int fTargetPort = targetPort;

                  String fTargetClientId = targetClientId;

                  ReliableUdpTransport fHostTransport = hostTransport;



                  for (int i = 0; i < cm.punchProfile().relaySocketCount; i++) {

                     UdpHolePuncher cp = new UdpHolePuncher();

                     cm.applyPunchTemplate(cp);



                     try {

                        cp.createSocket();

                     } catch (Exception e) {

                        continue;

                     }



                     conePunchers.add(cp);

                     cm.activeHolePunchers.put("relay_to_sym_" + i, cp);

                     int idx = i;

                     cp.punchWithPortPrediction(fTargetIp, fTargetPort, cm.punchProfile().coneBackupPortRange)

                        .orTimeout(15L, TimeUnit.SECONDS)

                        .thenAccept(

                           result -> {

                              if (!result.isSuccess()) {

                                 PunchFailureClassifier.FailureReason reason = PunchFailureClassifier.classify(result);

                                 cm.lastPunchResult = result.withReason(reason);

                                 cm.activePunchParams = 

                                    PunchTuner.nextParams(cm.punchProfile(), cm.localNatClass, cm.remoteNatClass, 1, 8, reason, cm.lastPunchResult)

                                 ;

                                 cm.recordPunchFailure(reason, result.socketsReceivedPunch, result.socketsReceivedAck);

                              } else {

                                 DatagramSocket socket = result.getSuccessSocket();

                                 if (!coneWon.compareAndSet(false, true)) {

                                    try {

                                       cp.close();

                                    } catch (Exception var15x) {

                                    }

                                 } else {

                                    VoxLinkMod.LOGGER.info("[Relay] Cone->Sym socket#{} punch success", idx);

                                    cp.markSocketTransferred();



                                    for (UdpHolePuncher op : conePunchers) {

                                       if (op != cp) {

                                          try {

                                             op.cancel();

                                             op.close();

                                          } catch (Exception var16x) {

                                          }

                                       }

                                    }



                                    ReliableUdpTransport peerTransport = new ReliableUdpTransport(socket, new InetSocketAddress(fTargetIp, fTargetPort));

                                    peerTransport.start();

                                    cm.activeUdpTransports.put(fTargetClientId != null ? fTargetClientId : "sym_relayed", peerTransport);

                                    // v2：被中继会话挂到本端 joiner 传输的 mux 子通道（chan 1..7），
                                    // 与自己（chan 0）的 MC 会话字节级隔离；任一腿 EOF/死亡由 RelayBridge 双向收尾
                                    final int muxChan = cm.allocateRelayMuxChan();
                                    if (muxChan < 0) {
                                       // 通道号耗尽：拒绝这次中继，绝不覆盖其他房客的会话。
                                       // 已建的 peerTransport 必须关掉，否则 socket/线程泄漏。
                                       VoxLinkMod.LOGGER.warn("[Relay] in-room relay declined: no free mux channel");
                                       try {
                                          peerTransport.close();
                                       } catch (Exception ignored) {
                                       }
                                       cm.activeUdpTransports.remove(fTargetClientId != null ? fTargetClientId : "sym_relayed");
                                       cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), setupAsHost, "relay_declined", new JsonObject(), setupReplyTo);
                                       return;
                                    }
                                    // key 带 clientId: 通道号独占分配但仍可能随会话结束而重用,
                                    // 纯 chan key 会撞残留会话
                                    final String relayKey = "muxrelay-" + muxChan + "-" + (fTargetClientId != null ? fTargetClientId : "sym");
                                    RelayBridge.getInstance(cm.scheduler).startRelay(
                                       relayKey,
                                       "host-chan" + muxChan,
                                       fTargetClientId != null ? fTargetClientId : "sym",
                                       new RelayBridge.RelayLeg() {
                                          @Override
                                          public java.io.InputStream input() {
                                             return fHostTransport.getSubstreamInput(muxChan);
                                          }

                                          @Override
                                          public java.io.OutputStream output() {
                                             return fHostTransport.getSubstreamOutput(muxChan);
                                          }

                                          @Override
                                          public void close() {
                                             try {
                                                fHostTransport.closeSubstream(muxChan);
                                             } catch (Exception e) {
                                             }
                                          }
                                       },
                                       RelayBridge.legOf(peerTransport),
                                       // 会话结束即归还本进程分配的 mux 通道号
                                       () -> cm.releaseRelayMuxChan(muxChan)
                                    );

                                    JsonObject reply = new JsonObject();

                                    reply.addProperty("forClientId", fTargetClientId != null ? fTargetClientId : "sym");

                                    reply.addProperty("chan", muxChan);

                                    cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), setupAsHost, "relay_accept", reply, setupReplyTo);

                                 }

                              }

                           }

                        )

                        .exceptionally(e -> {

                           if (!coneWon.get()) {

                              try {

                                 cp.close();

                              } catch (Exception var6x) {

                              }



                              cm.activeHolePunchers.remove("relay_to_sym_" + idx);

                           }



                           return null;

                        });

                  }



                  cm.scheduler.schedule(() -> {

                     if (!coneWon.get()) {

                        VoxLinkMod.LOGGER.warn("[Relay] Cone->Sym relay punch timeout (8s)");



                        for (UdpHolePuncher op : conePunchers) {

                           try {

                              op.cancel();

                              op.close();

                           } catch (Exception var7x) {

                           }

                        }



                        cm.activeHolePunchers.entrySet().removeIf(e -> e.getKey().startsWith("relay_to_sym_"));

                        cm.signalingClient.sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), setupAsHost, "relay_declined", new JsonObject(), setupReplyTo);

                     }

                  }, 8L, TimeUnit.SECONDS);

               }

            }

         }

      }

   }
   /**
    * 中继参与者掉线（中继者或经中继的房客）。
    *
    * <p>历史形态只处理 {@code !connectionWon}（还没连上）的情况，于是在"已经通过中继
    * 连上、中继者随后掉线"这个最需要救援的场景里，这个方法什么也不做——玩家会一直
    * 卡在断开的连接上，直到传输层沉默判死才慢慢被发现（24~60 秒）。
    *
    * <p>现在分两种：
    * <ul>
    *   <li><b>还没连上</b>：原有逻辑，拉黑当前中继者、等 500ms 换下一个候选。</li>
    *   <li><b>已经连上</b>：走与"中继道判死"完全相同的救援链——先退 TURN 把玩家接住
    *       （保证无感），再由 TURN 路径的黄金打洞继续抢直连/新中继者。
    *       这里不直接找新中继者，因为那要等一整轮打洞+建桥，中间是断的。</li>
    * </ul>
    */
   static void onRelayDisconnected(ConnectionManager cm, String peerA, String peerB) {

      VoxLinkMod.LOGGER.warn("[Relay] Relay disconnect notify: {}<->{}", peerA, peerB);

      RoomManager.RoomState state = cm.roomManager.currentRoom.get();
      if (state == null || state == RoomManager.PENDING) {
         return;
      }

      if (!cm.connectionWon.get()) {
         // 还没连上：拉黑当前中继者，换下一个候选
         if (cm.currentRelayPeer.get() != null) {
            cm.failedRelayPeers.put(cm.currentRelayPeer.get(), System.currentTimeMillis());
         }
         cm.clearRelayTracking();
         cm.scheduler.schedule(() -> {
            if (cm.roomManager.currentRoom.get() == state && !cm.connectionWon.get()) {
               VoxLinkMod.LOGGER.info("[Relay] Auto switch to backup relay...");
               cm.tryRelay(state);
            }
         }, 500L, TimeUnit.MILLISECONDS);
         return;
      }

      // 已经连上：中继者掉线 = 当前承载不可用。
      // 不能直接去找新中继者（玩家会空等十几秒），必须先退 TURN 接住。
      boolean viaRelay = state.roomInfo.isUsingRelay();
      if (!viaRelay) {
         // 不是中继在承载（例如已升级直连）：这条通知与我们无关，不打扰
         VoxLinkMod.LOGGER.info("[Relay] relay participant lost but session not on relay, ignore");
         return;
      }

      VoxLinkMod.LOGGER.warn("[Relay] relay carrier lost while connected, rescue via TURN to keep player online");
      icu.wuhui.voxlink.ui.UiLogBus.push(2, "voxlink.logui.auto_relay_dead");
      cm.cancelRelayVerifyWatchdog();
      P2PBridge.stopJoinerJournal();
      cm.onRelayVerifyDead(state, false);
   }
}
