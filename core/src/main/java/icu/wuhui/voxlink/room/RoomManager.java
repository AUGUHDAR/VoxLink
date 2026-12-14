package icu.wuhui.voxlink.room;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import icu.wuhui.voxlink.VoxLinkConstants;
import icu.wuhui.voxlink.VoxLinkMod;
import icu.wuhui.voxlink.command.LanHostRegistry;
import icu.wuhui.voxlink.compat.GeyserCompat;
import icu.wuhui.voxlink.compat.PlayerChat;
import icu.wuhui.voxlink.compat.ScreenAccess;
import icu.wuhui.voxlink.compat.ViaCompat;
import icu.wuhui.voxlink.network.ConnectionFallback;
import icu.wuhui.voxlink.network.ConnectionHelper;
import icu.wuhui.voxlink.network.FedTunnelClient;
import icu.wuhui.voxlink.network.LogUploadManager;
import icu.wuhui.voxlink.network.P2PBridge;
import icu.wuhui.voxlink.network.PeerServer;
import icu.wuhui.voxlink.network.ReliableUdpTransport;
import icu.wuhui.voxlink.network.SignalingClient;
import icu.wuhui.voxlink.network.StunProbe;
import icu.wuhui.voxlink.network.TopologyClient;
import icu.wuhui.voxlink.network.UPnPManager;
import icu.wuhui.voxlink.terracotta.TerracottaManager;
import icu.wuhui.voxlink.ui.AttemptingJoinScreen;
import icu.wuhui.voxlink.ui.ChatCompat;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;
import java.util.UUID;
import java.util.UUID;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;

public class RoomManager {
   private final SignalingClient signalingClient;
   private final TopologyClient topologyClient;
   private final ScheduledExecutorService scheduler;
   private final ConnectionManager connectionManager;
   final AtomicReference<RoomManager.RoomState> currentRoom = new AtomicReference<>(null);
   private volatile ScheduledFuture<?> heartbeatFuture;
   private volatile ScheduledFuture<?> signalPollFuture;
   private final AtomicBoolean signalPollInFlight = new AtomicBoolean(false);
   // WS补拉标记: 下次轮询强制HTTP
   private final AtomicBoolean forcePollOnce = new AtomicBoolean(false);
   private final AtomicInteger heartbeatFailCount = new AtomicInteger(0);
   private static final int MAX_HEARTBEAT_FAILS = 8;
   private static final long MIN_HEARTBEAT_INTERVAL = 5L;
   private static final int CREATE_ROOM_TIMEOUT_SECONDS = 120;
   private static final int JOIN_ROOM_TIMEOUT_SECONDS = 90;
   private static final int INITIAL_SIGNAL_POLL_MS = 200;
   private static final int BACKOFF_MULTIPLIER = 2;
   private static final int MAX_SIGNAL_POLL_MS = 10000;
   private static final int JOINER_SIGNAL_POLL_MS = 250;
   private static final int SIGNAL_POLL_JITTER_MS = 100;
   private static final int NAT_UPDATE_DELAY_SEC = 2;
   private static final int HOST_ALONE_HEARTBEATS = 3;
   private int hostAloneCount = 0;
   private volatile long currentHeartbeatInterval;
   private volatile long currentSignalPollInterval;
   // updateRoom 限流冷却: 记录最近一次 RATE_LIMITED 时刻, 10s 内本地快速失败不再打服务器
   private volatile long lastUpdateRateLimitedMs = 0L;
   private final AtomicLong signalPollTimestamp = new AtomicLong(0L);
   private final AtomicInteger heartbeatSeq = new AtomicInteger(0);
   private final AtomicInteger heartbeatGeneration = new AtomicInteger(0);
   final AtomicBoolean roomLostHandled = new AtomicBoolean(false);
   volatile boolean intentionalLeave = false;
   private volatile CompletableFuture<?> pendingCreateFuture;
   private final AtomicInteger pollCount = new AtomicInteger(0);
   static final RoomManager.RoomState PENDING = new RoomManager.RoomState(null);
   private static final Set<String> TRANSIENT_ERRORS = Set.of("NETWORK_ERROR", "CDN_ERROR", "RATE_LIMITED");
   private static final String GAME_VERSION = VoxLinkConstants.GAME_VERSION;
   private volatile String lastModerationStatus = "";
   private volatile String lastModeratedName = "";
   volatile Runnable roomLostCallback;
   private volatile String roomLostReason = "";
   /**
    * 信令降级保活：服务器传输类故障累计达阈值后进入——房间对象、已建立的
    * P2P 桥、Terracotta 会话全部保留，只停高频信号轮询并把心跳切为 30s 探活；
    * 任一次探活成功即自动退出并重启轮询。权威性错误（房主关房/房间不存在/
    * token 失效）不走此路径，照常按真实掉线处理。
    */
   private volatile boolean signalingDegraded = false;
   private volatile String guestOpPolicyRoomCode = "";
   // H2: OP策略按房缓存应用记录。同一房间+同一(hostOp,guestOp)策略下,仅对未应用过
   // 的玩家执行 op/deop,保留房主手动调整。策略变更时清空已应用集合,触发全量重应用。
   private volatile String opPolicyAppliedRoomCode = "";
   private volatile boolean opPolicyAppliedHostOp = false;
   private volatile boolean opPolicyAppliedGuestOp = false;
   private final Set<String> opPolicyAppliedPlayers = ConcurrentHashMap.newKeySet();

   public SignalingClient getSignalingClient() {
      return this.signalingClient;
   }

   public RoomManager(SignalingClient signalingClient, TopologyClient topologyClient) {
      this.signalingClient = signalingClient;
      this.topologyClient = topologyClient;
      this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
         Thread t = new Thread(() -> {
            try {
               r.run();
            } catch (Throwable e) {
               VoxLinkMod.LOGGER.error("Scheduled task threw uncaught exception", e);
            }
         }, "VoxLink-RoomManager");
         t.setDaemon(true);
         return t;
      });
      this.connectionManager = new ConnectionManager(this, signalingClient, this.scheduler);
   }

   public void shutdown() {
      this.connectionManager.setConnectionCycleActive(false);
      ConnectionHelper.resetConnecting();
      ConnectionState.reset();
      this.connectionManager.shutdown();
      this.stopScheduledTasks();
      this.scheduler.shutdownNow();
   }

   private void cancelPendingCreate() {
      CompletableFuture<?> f = this.pendingCreateFuture;
      if (f != null && !f.isDone()) {
         f.cancel(true);
         this.pendingCreateFuture = null;
      }
   }

   public CompletableFuture<RoomInfo> createRoom(String name, String password, int maxPlayers, int hostPort, boolean visible, String authType, String category) {
      if (!this.currentRoom.compareAndSet(null, PENDING)) {
         return CompletableFuture.failedFuture(new IllegalStateException(Component.translatable("voxlink.error.already_in_room_or_pending").getString()));
      }

      // 新会话入口：状态与计时归零，避免沿用上一会话的终态/陈旧stateEnterTime
      ConnectionState.reset();

      try {
         TerracottaManager.shutdown();
      } catch (Exception e) {
         VoxLinkMod.LOGGER.warn("Failed to stop Terracotta before create room: {}", e.getMessage());
      }

      int protocolVersion = ViaCompat.isViaLoaded() ? ViaCompat.getServerProtocolVersion() : 0;
      int peerPort = PeerServer.getPort();
      VoxLinkMod.LOGGER.info("[createRoom] Instant create (NAT probe deferred)");
      CompletableFuture<RoomManager.NatResult> natFuture = CompletableFuture.completedFuture(new RoomManager.NatResult("unknown", hostPort, -1));
      CompletableFuture.runAsync(
         () -> {
            try {
               VoxLinkMod.LOGGER.info("[createRoom] Background NAT probe started");
               String natType = "unknown";
               int effectivePort = hostPort;
               int geyserPort = -1;
               if (VoxLinkMod.getConfig().isAutoUPnP()) {
                  UPnPManager.UPnPResult upnpResult = UPnPManager.openPort(hostPort, name);
                  UPnPManager.UPnPResult upnpUdpResult = UPnPManager.openUdpPort(hostPort, name + "-UDP");
                  if (upnpResult.success()) {
                     effectivePort = upnpResult.externalPort();
                     VoxLinkMod.LOGGER.info("[createRoom] UPnP TCP mapped, externalPort={}", effectivePort);
                  } else if (upnpUdpResult.success()) {
                     effectivePort = upnpUdpResult.externalPort();
                     VoxLinkMod.LOGGER.info("[createRoom] UPnP UDP mapped, externalPort={}", effectivePort);
                  }

                  if (GeyserCompat.isGeyserLoaded()) {
                     int bedrockPort = GeyserCompat.getBedrockPort();
                     UPnPManager.UPnPResult geyserUpnp = UPnPManager.openUdpPort(bedrockPort, name + "-Bedrock");
                     if (geyserUpnp.success()) {
                        geyserUpnp.externalPort();
                     }
                  }
               }

               try {
                  StunProbe.ProbeResult probeResult = StunProbe.probeAsync(StunDetector.getStunServerGroups()).join();
                  if (probeResult != null && probeResult.natType != null) {
                     natType = probeResult.natType.key;
                     this.connectionManager.setStunProbeResult(probeResult);
                     VoxLinkMod.LOGGER.info("[createRoom] STUN probe result saved: NAT={}, reachable={}", natType, probeResult.reachableStunUrls.size());
                  }
               } catch (Exception ex2) {
                  VoxLinkMod.LOGGER.warn("[createRoom] probeAsync failed: {}", ex2.getMessage());
               }

               VoxLinkMod.LOGGER.info("[createRoom] Background NAT probe done: natType={}, port={}", natType, effectivePort);
               RoomManager.RoomState state = this.currentRoom.get();
               if (state != null && state != PENDING && state.roomInfo != null) {
                  state.roomInfo.setNatType(natType);
                  // 开房即预收集映射并保活, 房客到达时端口已就绪
                  this.connectionManager.startHostPortPrecollect(state);

                  try {
                     this.signalingClient
                        .updateRoom(
                           state.roomInfo.getCode(),
                           state.roomInfo.getToken(),
                           state.roomInfo.getName(),
                           null,
                           state.roomInfo.getMaxPlayers(),
                           state.roomInfo.isVisible(),
                           state.roomInfo.getAuthType(),
                           state.roomInfo.getCategory()
                        );
                     VoxLinkMod.LOGGER.info("[createRoom] NAT type updated: {}", natType);
                  } catch (Exception e) {
                     VoxLinkMod.LOGGER.warn("[createRoom] NAT type update failed: {}", e.getMessage());
                  }
               } else {
                  VoxLinkMod.LOGGER.info("[createRoom] Room not ready, retry NAT update in 2s");
                  String finalNatType = natType;
                  this.scheduler
                     .schedule(
                        () -> {
                           RoomManager.RoomState st = this.currentRoom.get();
                           if (st != null && st != PENDING && st.roomInfo != null) {
                              st.roomInfo.setNatType(finalNatType);
                              VoxLinkMod.LOGGER.info("[createRoom] Delayed NAT type update: {}", finalNatType);

                              try {
                                 this.signalingClient
                                    .updateRoom(
                                       st.roomInfo.getCode(),
                                       st.roomInfo.getToken(),
                                       st.roomInfo.getName(),
                                       null,
                                       st.roomInfo.getMaxPlayers(),
                                       st.roomInfo.isVisible(),
                                       st.roomInfo.getAuthType(),
                                       st.roomInfo.getCategory()
                                    );
                              } catch (Exception e) {
                                 VoxLinkMod.LOGGER.warn("[createRoom] Delayed NAT type update failed: {}", e.getMessage());
                              }
                           }
                        },
                        2L,
                        TimeUnit.SECONDS
                     );
               }
            } catch (Exception e) {
               VoxLinkMod.LOGGER.warn("[createRoom] Background NAT probe failed: {}", e.getMessage());
            }
         }
      );
      CompletableFuture<SignalingClient.ApiResponse> ipFuture = this.signalingClient.getPublicIp().exceptionally(e -> {
         VoxLinkMod.LOGGER.warn("[createRoom] Public IP fetch failed: {}, continue without IP", e.getMessage());
         return new SignalingClient.ApiResponse(false, null, null, null);
      });
      CompletableFuture<RoomInfo> future = natFuture.<SignalingClient.ApiResponse, RoomManager.CreateRoomResult>thenCombine(ipFuture, (ctx, ipResponse) -> {
            String hostIp = null;
            String hostIpv6 = null;
            if (ipResponse.success && ipResponse.data != null) {
               if (ipResponse.data.has("ip") && !ipResponse.data.get("ip").isJsonNull()) {
                  hostIp = ipResponse.data.get("ip").getAsString();
               }

               if (ipResponse.data.has("ipv6") && !ipResponse.data.get("ipv6").isJsonNull()) {
                  hostIpv6 = ipResponse.data.get("ipv6").getAsString();
               }
            }

            VoxLinkMod.LOGGER.info("[createRoom] NAT+IP ready: nat={}, ip={}, ipv6={}", new Object[]{ctx.nat, hostIp, hostIpv6});
            if ((hostIpv6 == null || hostIpv6.isEmpty()) && StunDetector.verifyIPv6Connectivity()) {
               hostIpv6 = ConnectionFallback.getLocalGlobalIpv6();
               if (hostIpv6 != null) {
                  VoxLinkMod.LOGGER.info("[createRoom] Server returned no IPv6, using local global IPv6: {} (reachability unverified)", hostIpv6);
               }
            }

            return new RoomManager.CreateRoomResult(ctx, null, hostIp, hostIpv6);
         })
         .thenCompose(
            result -> {
               String finalHostIp = result.hostIp;
               String finalHostIpv6 = result.hostIpv6;
               RoomManager.NatResult ctx = result.natResult;
               VoxLinkMod.LOGGER.info("[createRoom] Step 2: call API to create room");
               return this.signalingClient
                  .createRoom(
                     name,
                     password != null && !password.isEmpty() ? password : null,
                     maxPlayers,
                     ctx.port,
                     ctx.nat,
                     ctx.geyserPort,
                     visible,
                     authType,
                     category,
                     protocolVersion,
                     peerPort,
                     finalHostIpv6,
                     GAME_VERSION
                  )
                  .thenApply(response -> {
                     VoxLinkMod.LOGGER.info("[createRoom] Step 2 done: success={}", response.success);
                     return new RoomManager.CreateRoomResult(ctx, response, finalHostIp, finalHostIpv6);
                  });
            }
         )
         .thenApply(
            result -> {
               RoomManager.NatResult ctx = result.natResult;
               SignalingClient.ApiResponse response = result.apiResponse;
               if (!response.success) {
                  if (TRANSIENT_ERRORS.contains(response.error)) {
                     this.currentRoom.compareAndSet(PENDING, null);
                     throw new RoomManager.TransientException(
                        response.error + ": " + response.message, Math.max(0, response.retryAfter));
                  }

                  this.currentRoom.compareAndSet(PENDING, null);
                  String errMsg = response.error != null
                     ? response.error
                     : (response.message != null ? response.message : Component.translatable("voxlink.error.unknown").getString());
                  if (response.message != null && !response.message.equals(response.error)) {
                     errMsg = response.error + ": " + response.message;
                  }

                  if ("QUEUED".equals(response.error) && response.queuePosition > 0) {
                     errMsg = "QUEUED:" + response.queuePosition;
                  }

                  throw new RuntimeException(errMsg);
               } else {
                  if (response.data == null) {
                     this.currentRoom.compareAndSet(PENDING, null);
                     throw new RuntimeException(Component.translatable("voxlink.error.server_response_abnormal").getString());
                  }

                  String code = response.data.has("code") ? response.data.get("code").getAsString() : "";
                  String hostToken = response.data.has("hostToken") ? response.data.get("hostToken").getAsString() : "";
                  if (response.data.has("expiresIn") && !response.data.get("expiresIn").isJsonNull()) {
                     long expiresIn = response.data.get("expiresIn").getAsLong();
                     VoxLinkMod.LOGGER.info("Room created, expires in {}s", expiresIn);
                  }

                  RoomInfo roomInfo = new RoomInfo(code, name, password != null && !password.isEmpty(), maxPlayers, hostToken, true, ctx.port, ctx.nat);
                  roomInfo.setHostIp(result.hostIp);
                  roomInfo.setHostIpv6(result.hostIpv6);
                  roomInfo.setBedrockPort(ctx.geyserPort > 0 ? ctx.geyserPort : -1);
                  roomInfo.setCategory(category);
                  roomInfo.setVisible(visible);
                  // 互通（双向）：服务端开通了 HL 镜像则启动房主侧隧道（凭据来自 create 回包 fed 字段）
                  if (response.data.has("fed") && response.data.get("fed").isJsonObject()) {
                     JsonObject fed = response.data.getAsJsonObject("fed");
                     roomInfo.setFedHost(fed.has("host") && !fed.get("host").isJsonNull() ? fed.get("host").getAsString() : "");
                     roomInfo.setFedTunnelPort(fed.has("tunnelPort") ? fed.get("tunnelPort").getAsInt() : 0);
                     roomInfo.setFedToken(fed.has("token") && !fed.get("token").isJsonNull() ? fed.get("token").getAsString() : "");
                     roomInfo.setFedPort(fed.has("port") ? fed.get("port").getAsInt() : 0);
                     roomInfo.setFedCode(fed.has("code") && !fed.get("code").isJsonNull() ? fed.get("code").getAsString() : "");
                     if (roomInfo.isFedMirror()) {
                        this.startFedTunnel(roomInfo, ctx.port);
                     }
                  }
                  RoomManager.RoomState state = new RoomManager.RoomState(roomInfo);
                  if (!this.currentRoom.compareAndSet(PENDING, state)) {
                     VoxLinkMod.LOGGER.warn("[createRoom] State cleared (timeout?), discard late result");
                     return null;
                  }

                  if (code != null && !code.isEmpty()) {
                     LogUploadManager.arm(code, true);
                  }

                  if (response.data.has("nameApproved") && !response.data.get("nameApproved").isJsonNull() && !response.data.get("nameApproved").getAsBoolean()
                     )
                   {
                     roomInfo.setNameApproved(false);
                  }

                  this.intentionalLeave = false;
                  this.roomLostHandled.set(false);
                  this.heartbeatFailCount.set(0);
                  this.startHeartbeat();
                  this.startSignalPoll();
                  String hostId = "host_" + code;
                  this.topologyClient.onRoomJoined(code, hostToken, true, hostId, 0);

                  // ModSync：建房成功即后台构建/发布必装清单（异步，失败不影响本房间）
                  icu.wuhui.voxlink.modsync.ModSyncManifestService.onRoomCreated(roomInfo);

                  try {
                     int bridgePort = P2PBridge.startHostBridge(ctx.port).get(5L, TimeUnit.SECONDS);
                     if (bridgePort > 0) {
                        VoxLinkMod.LOGGER.info("Host bridge started port={}, MC port: {}", bridgePort, ctx.port);
                     } else {
                        VoxLinkMod.LOGGER.warn("Host bridge start failed, client needs direct MC port {}", ctx.port);
                     }
                  } catch (Exception e) {
                     VoxLinkMod.LOGGER.warn("Host bridge start exception: {}", e.getMessage());
                  }

                  if (TerracottaManager.isBinaryReady() && VoxLinkMod.getConfig().isParallelP2P()) {
                     String tpName = Minecraft.getInstance().getUser().getName();
                     TerracottaManager.createRoom(tpName)
                        .thenAccept(
                           tc -> {
                              if (this.currentRoom.get() != state) {
                                 VoxLinkMod.LOGGER.info("Terracotta room left, closing background process");
                                 TerracottaManager.shutdown();
                              } else {
                                 roomInfo.setTerracottaCode(tc);
                                 VoxLinkMod.LOGGER.info("Terracotta code: {}", tc);
                                 this.signalingClient.updateTerracottaCode(roomInfo.getCode(), roomInfo.getToken(), tc).thenAccept(r -> {
                                    if (r.success) {
                                       VoxLinkMod.LOGGER.info("Terracotta code uploaded to server");
                                    } else {
                                       VoxLinkMod.LOGGER.warn("Terracotta code upload failed: {}", r.error);
                                    }
                                 }).exceptionally(e -> {
                                    VoxLinkMod.LOGGER.warn("Terracotta code upload exception: {}", e.getMessage());
                                    return null;
                                 });
                                 Minecraft.getInstance()
                                    .execute(
                                       () -> {
                                          Minecraft mc = Minecraft.getInstance();
                                          if (mc.player != null) {
                                             PlayerChat.send(mc.player, 
                                                   Component.translatable("voxlink.chat.terracotta_code_label", new Object[]{""})
                                                      .append(
                                                         Component.literal(
                                                               ChatFormatting.AQUA.toString()
                                                                  + ChatFormatting.BOLD.toString()
                                                                  + "["
                                                                  + Component.translatable("voxlink.chat.click_to_copy").getString()
                                                                  + "]"
                                                            )
                                                            .withStyle(ChatCompat.styleWithCopy(tc, Component.translatable("voxlink.chat.click_to_copy")))
                                                      )
                                             );
                                          }
                                       }
                                    );
                              }
                           }
                        )
                        .exceptionally(e -> {
                           VoxLinkMod.LOGGER.warn("Terracotta create failed, using VoxLink code only: {}", e.getMessage());

                           try {
                              TerracottaManager.shutdown();
                           } catch (Exception ex) {
                              VoxLinkMod.LOGGER.debug("cleanup terracotta error: {}", ex.getMessage());
                           }

                           return null;
                        });
                  }

                  AtomicReference<Boolean> ipv4Result = new AtomicReference<>(null);
                  AtomicReference<Boolean> ipv6Result = new AtomicReference<>(null);
                  int checkCount = 0;
                  if (result.hostIp != null && !result.hostIp.isEmpty()) {
                     checkCount++;
                  }

                  if (result.hostIpv6 != null && !result.hostIpv6.isEmpty()) {
                     checkCount++;
                  }

                  int totalChecks = checkCount;
                  AtomicInteger completedChecks = new AtomicInteger(0);
                  if (result.hostIp != null && !result.hostIp.isEmpty()) {
                     roomInfo.setIpv4Status(RoomInfo.PortStatus.UNKNOWN);
                     String fIpv4 = result.hostIp;
                     this.signalingClient
                        .checkPortReachable(result.hostIp, ctx.port)
                        .thenAccept(
                           checkResp -> {
                              boolean reachable = checkResp.success
                                 && checkResp.data != null
                                 && checkResp.data.has("reachable")
                                 && checkResp.data.get("reachable").getAsBoolean();
                              roomInfo.setIpv4Status(reachable ? RoomInfo.PortStatus.REACHABLE : RoomInfo.PortStatus.UNREACHABLE);
                              VoxLinkMod.LOGGER.info("IPv4 port check: {}:{} = {}", new Object[]{fIpv4, ctx.port, reachable});
                              ipv4Result.set(reachable);
                              if (completedChecks.incrementAndGet() == totalChecks) {
                                 this.warnPortBlockedCombined(ipv4Result.get(), ipv6Result.get(), fIpv4, result.hostIpv6);
                              }
                           }
                        );
                  } else {
                     roomInfo.setIpv4Status(RoomInfo.PortStatus.NO_ADDRESS);
                  }

                  if (result.hostIpv6 != null && !result.hostIpv6.isEmpty()) {
                     roomInfo.setIpv6Status(RoomInfo.PortStatus.UNKNOWN);
                     String fIpv6 = result.hostIpv6;
                     this.signalingClient
                        .checkPortReachable(result.hostIpv6, ctx.port)
                        .thenAccept(
                           checkResp -> {
                              boolean reachable = checkResp.success
                                 && checkResp.data != null
                                 && checkResp.data.has("reachable")
                                 && checkResp.data.get("reachable").getAsBoolean();
                              roomInfo.setIpv6Status(reachable ? RoomInfo.PortStatus.REACHABLE : RoomInfo.PortStatus.UNREACHABLE);
                              VoxLinkMod.LOGGER.info("IPv6 port check: [{}]:{} = {}", new Object[]{fIpv6, ctx.port, reachable});
                              ipv6Result.set(reachable);
                              if (completedChecks.incrementAndGet() == totalChecks) {
                                 this.warnPortBlockedCombined(ipv4Result.get(), ipv6Result.get(), result.hostIp, fIpv6);
                              }
                           }
                        );
                  } else {
                     roomInfo.setIpv6Status(RoomInfo.PortStatus.NO_ADDRESS);
                  }

                  return roomInfo;
               }
            }
         )
         .orTimeout(120L, TimeUnit.SECONDS)
         .exceptionally(e -> {
            this.cleanupCreateRoomResources(hostPort);
            VoxLinkMod.LOGGER.error("[createRoom] failed: {}", e.getMessage());
            if (e instanceof RuntimeException) {
               throw (RuntimeException)e;
            } else {
               throw new RuntimeException(e);
            }
         });
      this.pendingCreateFuture = future;
      return future;
   }

   private void cleanupCreateRoomResources(int hostPort) {
      RoomManager.RoomState st = this.currentRoom.get();
      boolean wasPending = st == PENDING;
      if (wasPending) {
         this.currentRoom.compareAndSet(PENDING, null);
      } else if (st != null) {
         this.currentRoom.compareAndSet(st, null);
      }

      this.stopScheduledTasks();
      P2PBridge.disconnect();
      if (VoxLinkMod.getConfig().isAutoUPnP()) {
         UPnPManager.closePort(hostPort);
         if (GeyserCompat.isGeyserLoaded()) {
            UPnPManager.closeUdpPort(GeyserCompat.getBedrockPort());
         }
      }

      try {
         TerracottaManager.shutdown();
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("cleanup terracotta error: {}", e.getMessage());
      }
   }

   public CompletableFuture<RoomInfo> updateRoom(
      String code, String token, String name, String password, int maxPlayers, boolean visible, String authType, String category
   ) {
      RoomManager.RoomState state = this.currentRoom.get();
      if (state == null || state == PENDING || state.roomInfo == null) {
         return CompletableFuture.failedFuture(new RuntimeException("not in room"));
      }
      // 限流冷却: 上次撞 RATE_LIMITED 后 10s 内本地快速失败, 不再打服务器
      // (实测 CU9NCC: UI 保存重试 5s 内连打 3 次, 每次都完整打服务器并刷 ERROR 堆栈)
      long sinceLimited = System.currentTimeMillis() - this.lastUpdateRateLimitedMs;
      if (sinceLimited < 10000L) {
         VoxLinkMod.LOGGER.info("[RoomManager] updateRoom in rate-limit cooldown ({}ms left), skip", 10000L - sinceLimited);
         return CompletableFuture.failedFuture(new RuntimeException("RATE_LIMITED: local cooldown"));
      }
      return this.signalingClient
         .updateRoom(code, token, name, password, maxPlayers, visible, authType, category)
         .thenApply(
               response -> {
                  if (!response.success) {
                     if ("RATE_LIMITED".equals(response.error)) {
                        this.lastUpdateRateLimitedMs = System.currentTimeMillis();
                     }
                     String errMsg = response.error != null
                        ? response.error
                        : (response.message != null ? response.message : Component.translatable("voxlink.error.unknown").getString());
                     if (response.message != null && !response.message.equals(response.error)) {
                        errMsg = response.error + ": " + response.message;
                     }

                     throw new RuntimeException(errMsg);
                  } else {
                     RoomInfo ri = state.roomInfo;
                     if (name != null && !name.isEmpty()) {
                        ri.setName(name);
                     }

                     if (password != null) {
                        ri.setPassword(password);
                     }

                     ri.setMaxPlayers(maxPlayers);
                     ri.setVisible(visible);
                     if (authType != null) {
                        ri.setAuthType(authType);
                     }

                     if (category != null) {
                        ri.setCategory(category);
                     }

                     if (response.data != null
                        && response.data.has("nameApproved")
                        && !response.data.get("nameApproved").isJsonNull()
                        && !response.data.get("nameApproved").getAsBoolean()) {
                        ri.setNameApproved(false);
                     } else {
                        ri.setNameApproved(true);
                     }

                     return ri;
                  }
               }
            )
            .exceptionally(e -> {
               if (e instanceof RuntimeException) {
                  throw (RuntimeException)e;
               } else {
                  throw new RuntimeException(e);
               }
            });
   }

   public CompletableFuture<RoomInfo> joinRoom(String code, String password) {
      if (!this.currentRoom.compareAndSet(null, PENDING)) {
         return CompletableFuture.failedFuture(new IllegalStateException(Component.translatable("voxlink.error.already_in_room_or_pending").getString()));
      }

      // 新会话入口：状态与计时归零，避免沿用上一会话的终态/陈旧stateEnterTime(出现超长时长日志)
      ConnectionState.reset();

      try {
         TerracottaManager.shutdown();
      } catch (Exception e) {
         VoxLinkMod.LOGGER.warn("Failed to stop Terracotta before join: {}", e.getMessage());
      }

      if (code != null && !code.isBlank()) {
         String normalizedCode = code.toUpperCase();
         // 互通房导入码(HL+5位)与VoxLink码(6位)都放行，由服务端join分流
         if (!normalizedCode.matches("^[A-HJ-NP-Z2-9]{6}$") && !icu.wuhui.voxlink.terracotta.RoomCodeRouter.isFedCode(normalizedCode)) {
            this.currentRoom.compareAndSet(PENDING, null);
            return CompletableFuture.failedFuture(new IllegalArgumentException(Component.translatable("voxlink.error.invalid_room_code").getString()));
         }

         this.connectionManager.setStunProbeResult(null);
         if (StunProbe.isNetworkChanged()) {
            VoxLinkMod.LOGGER.info("[joinRoom] Network changed, invalidate STUN cache");
            StunProbe.invalidateCache();
         }

         StunProbe.ProbeResult cachedProbe = StunProbe.getCachedResult();
         if (cachedProbe != null) {
            this.connectionManager.setStunProbeResult(cachedProbe);
            this.connectionManager.getStunProbeFutureRef().set(null);
            VoxLinkMod.LOGGER.info("[joinRoom] Using cached STUN probe: NAT={}, reachable={}", cachedProbe.natType.key, cachedProbe.reachableStunUrls.size());
         } else {
            CompletableFuture<StunProbe.ProbeResult> probeFuture = StunProbe.probeAsync(StunDetector.getStunServerGroups());
            this.connectionManager.getStunProbeFutureRef().set(probeFuture);
            probeFuture.thenAccept(result -> {
               this.connectionManager.setStunProbeResult(result);
               VoxLinkMod.LOGGER.info("[joinRoom] STUN probe done: NAT={}, reachable={}", result.natType.key, result.reachableStunUrls.size());
            }).exceptionally(e -> {
               VoxLinkMod.LOGGER.warn("[joinRoom] STUN probe failed: {}", e.getMessage());
               return null;
            });
         }

         // 信令往返期间先把反打 socket 备好, offer 到达即可直接打
         this.connectionManager.prearmJoinerSocket();

         return this.signalingClient
            .joinRoom(normalizedCode, password)
            .thenApply(
               response -> {
                  if (!response.success) {
                     if (TRANSIENT_ERRORS.contains(response.error)) {
                        this.currentRoom.compareAndSet(PENDING, null);
                        VoxLinkMod.LOGGER.warn("[joinRoom] transient failure {}: {} (retryable, retryAfter={}s)",
                           new Object[]{response.error, response.message, response.retryAfter});
                        throw new RoomManager.TransientException(
                           response.error + ": " + response.message, Math.max(0, response.retryAfter));
                     }

                     this.currentRoom.compareAndSet(PENDING, null);
                     String errMsg = response.error != null
                        ? response.error
                        : (response.message != null ? response.message : Component.translatable("voxlink.error.unknown").getString());
                     if (response.message != null && !response.message.equals(response.error)) {
                        errMsg = response.error + ": " + response.message;
                     }

                     VoxLinkMod.LOGGER.warn("[joinRoom] join rejected {}: {}", response.error, response.message);
                     throw new RuntimeException(errMsg);
                  } else {
                     if (response.data == null) {
                        this.currentRoom.compareAndSet(PENDING, null);
                        throw new RuntimeException(Component.translatable("voxlink.error.server_response_abnormal").getString());
                     }

                     String clientToken = response.data.has("clientToken") ? response.data.get("clientToken").getAsString() : "";
                     String clientId = response.data.has("clientId") ? response.data.get("clientId").getAsString() : "";
                     JsonObject roomData = response.data.has("room") && response.data.get("room").isJsonObject()
                        ? response.data.getAsJsonObject("room")
                        : new JsonObject();
                     // MC版本观测(S822QF)：仅记录日志供排障，不拦截。
                     // 产品决策2026-08-26：兼容性归原版与Via——房主装了Via自然能进；
                     // 未装Via时原版登录阶段自有提示；mod不越俎代庖。
                     String hostGameVersion = roomData.has("gameVersion") && !roomData.get("gameVersion").isJsonNull()
                        ? roomData.get("gameVersion").getAsString().trim()
                        : "";
                     int nativeHostProto = (hostGameVersion.isEmpty() || "unknown".equals(hostGameVersion))
                        ? 0
                        : VoxLinkConstants.getProtocolVersion(hostGameVersion);
                     int advertisedHostProto = roomData.has("protocolVersion") && !roomData.get("protocolVersion").isJsonNull()
                        ? roomData.get("protocolVersion").getAsInt()
                        : 0;
                     if (nativeHostProto > 0 && nativeHostProto != VoxLinkConstants.PROTOCOL_VERSION) {
                        VoxLinkMod.LOGGER.info("[joinRoom] Host MC version differs from local (host={}, proto={}, you={}, proto={}{}) — proceeding",
                           hostGameVersion, nativeHostProto, GAME_VERSION, VoxLinkConstants.PROTOCOL_VERSION,
                           advertisedHostProto > 0 ? ", host runs Via" : "");
                     }
                     RoomInfo roomInfo = new RoomInfo(
                        roomData.has("code") ? roomData.get("code").getAsString() : "",
                        roomData.has("name") ? roomData.get("name").getAsString() : "VoxLink",
                        roomData.has("hasPassword") && roomData.get("hasPassword").getAsBoolean(),
                        roomData.has("maxPlayers") ? roomData.get("maxPlayers").getAsInt() : 20,
                        clientToken,
                        false,
                        roomData.has("hostPort") ? roomData.get("hostPort").getAsInt() : 25565,
                        roomData.has("natType") ? roomData.get("natType").getAsString() : "unknown"
                     );
                     roomInfo.setClientId(clientId);
                     if (roomData.has("bedrockPort") && !roomData.get("bedrockPort").isJsonNull()) {
                        roomInfo.setBedrockPort(roomData.get("bedrockPort").getAsInt());
                     }

                     if (roomData.has("protocolVersion") && !roomData.get("protocolVersion").isJsonNull()) {
                        roomInfo.setServerProtocolVersion(roomData.get("protocolVersion").getAsInt());
                     }

                     if (roomData.has("currentPlayers") && !roomData.get("currentPlayers").isJsonNull()) {
                        roomInfo.setCurrentPlayers(roomData.get("currentPlayers").getAsInt());
                     }

                     if (roomData.has("category") && !roomData.get("category").isJsonNull()) {
                        roomInfo.setCategory(roomData.get("category").getAsString());
                     }

                     if (roomData.has("loader") && !roomData.get("loader").isJsonNull()) {
                        roomInfo.setLoader(roomData.get("loader").getAsString());
                     }

                     if (roomData.has("source") && !roomData.get("source").isJsonNull()) {
                        roomInfo.setFedSource(roomData.get("source").getAsString());
                     }
                     if (roomData.has("fedAddress") && !roomData.get("fedAddress").isJsonNull()) {
                        roomInfo.setFedAddress(roomData.get("fedAddress").getAsString());
                     }

                     if (roomData.has("authType") && !roomData.get("authType").isJsonNull()) {
                        roomInfo.setAuthType(roomData.get("authType").getAsString());
                     }

if (roomData.has("gameVersion") && !roomData.get("gameVersion").isJsonNull()) {
                        roomInfo.setHostGameVersion(roomData.get("gameVersion").getAsString().trim());
                     }
                     if (roomData.has("modVersion") && !roomData.get("modVersion").isJsonNull()) {
                        roomInfo.setHostModVersion(roomData.get("modVersion").getAsString().trim());
                     }
                     if (roomData.has("peerPort") && !roomData.get("peerPort").isJsonNull()) {
                        roomInfo.setPeerPort(roomData.get("peerPort").getAsInt());
                     }

                     if (roomData.has("terracottaCode") && !roomData.get("terracottaCode").isJsonNull()) {
                        String tc = roomData.get("terracottaCode").getAsString();
                        if (tc != null && !tc.isEmpty()) {
                           roomInfo.setTerracottaCode(tc);
                           VoxLinkMod.LOGGER.info("[joinRoom] Got Terracotta code: {}", tc);
                        }
                     }

                     int hostProto = roomData.has("hostProtocolVersion") && !roomData.get("hostProtocolVersion").isJsonNull()
                        ? roomData.get("hostProtocolVersion").getAsInt()
                        : 0;
                     Set<String> hostCaps = Collections.emptySet();
                     if (roomData.has("hostCapabilities") && roomData.get("hostCapabilities").isJsonArray()) {
                        hostCaps = new HashSet<>();

                        for (JsonElement c : roomData.getAsJsonArray("hostCapabilities")) {
                           if (!c.isJsonNull()) {
                              hostCaps.add(c.getAsString());
                           }
                        }
                     }

                     roomInfo.setHostCapabilities(hostProto, hostCaps);
                     if (hostProto > 0) {
                        VoxLinkMod.LOGGER.info("[joinRoom] Host capability: v{} caps={}", hostProto, hostCaps);
                     } else {
                        VoxLinkMod.LOGGER.info("[joinRoom] Host is legacy version, using direct connect mode");
                     }

                     RoomManager.RoomState state = new RoomManager.RoomState(roomInfo);
                     if (!this.currentRoom.compareAndSet(PENDING, state)) {
                        VoxLinkMod.LOGGER.warn("[joinRoom] State already cleared (timeout?), discarding late success");
                        return null;
                     } else {
                        this.intentionalLeave = false;
                        this.roomLostHandled.set(false);
                        this.heartbeatFailCount.set(0);
                        this.startHeartbeat();
                        this.startSignalPoll();
                        this.topologyClient.onRoomJoined(normalizedCode, clientToken, false, clientId, 0);
                        LogUploadManager.reportStatus();
                        if (roomInfo.isHappyLink()) {
                           VoxLinkMod.LOGGER.info("[joinRoom] Relay-tunnel room: fedAddress={}", roomInfo.getFedAddress());
                           this.connectionManager.connectFed(state);
                        }
                        return roomInfo;
                     }
                  }
               }
            )
            .orTimeout(90L, TimeUnit.SECONDS)
            .exceptionally(e -> {
               if (this.currentRoom.compareAndSet(PENDING, null)) {
                  this.stopScheduledTasks();
               }

               try {
                  TerracottaManager.shutdown();
               } catch (Exception ex) {
                  VoxLinkMod.LOGGER.debug("cleanup terracotta error: {}", ex.getMessage());
               }

               if (e instanceof RuntimeException) {
                  throw (RuntimeException)e;
               } else {
                  throw new RuntimeException(e);
               }
            });
      } else {
         this.currentRoom.compareAndSet(PENDING, null);
         return CompletableFuture.failedFuture(new IllegalArgumentException(Component.translatable("voxlink.error.room_not_found").getString()));
      }
   }

   // 无参 leaveRoom() 已删除：它把所有内部竞态路径的离开都硬编码成"用户主动离开"，
   // 日志甩锅给用户且无法排查。所有调用点必须写明真实原因（detail 会进入 ConnState 日志）。

   public void leaveRoom(String detail) {
      // handoff 宽限防线：连接桥刚建立（含陶瓦通道）、MC 尚未真正连上的 5 秒窗口内，
      // 忽略内部路径的 leaveRoom（LoggingOut 幽灵/迟到回调曾拆掉陶瓦进程导致 refused）。
      // 豁免用户在界面上点的显式操作——点取消必须立即生效，不能让玩家觉得按钮是死的。
      boolean userInitiated = "取消加入".equals(detail) || "返回上一界面".equals(detail);
      if (!userInitiated && this.connectionManager.isConnectionInHandoff()) {
         VoxLinkMod.LOGGER.warn("[RoomManager] leaveRoom({}) ignored: connection in handoff grace window", detail);
         return;
      }

      this.intentionalLeave = true;
      this.stopScheduledTasks();
      this.roomLostHandled.set(true);
      this.connectionManager.setConnectionCycleActive(false);
      this.connectionManager.setReversePunchAttempted(false);
      ConnectionHelper.resetConnecting();
      ConnectionHelper.clearConnectInitiated();
      ConnectionState.transitionTo(ConnectionState.DISCONNECTED, detail);
      this.connectionManager.setStunProbeResult(null);
      this.connectionManager.getStunProbeFutureRef().set(null);
      this.connectionManager.killDualRace();
      this.connectionManager.resetDualRaceState();
      this.connectionManager.resetContinuousRetryState();
      this.connectionManager.resetIceRestartState();
      this.guestOpPolicyRoomCode = "";
      // H2: 离开房间时清空已应用OP记录
      this.opPolicyAppliedPlayers.clear();
      this.opPolicyAppliedRoomCode = "";
      RoomManager.RoomState state = this.currentRoom.getAndSet(null);
      if (state != null && state != PENDING) {
         this.cleanupRoomResources();

         try {
            this.performLeave(state);
         } catch (Exception e) {
            VoxLinkMod.LOGGER.warn("Leave room error: {}", e.getMessage());
         }
      } else {
         this.cancelPendingCreate();

         try {
            TerracottaManager.shutdown();
         } catch (Exception e) {
            VoxLinkMod.LOGGER.debug("cleanup terracotta error: {}", e.getMessage());
         }
      }
   }

   private void cleanupRoomResources() {
      try {
         this.connectionManager.stopHostPortPrecollect();
         this.connectionManager.stopJoinerPrearm();
      } catch (Exception e) {
      }
      try {
         this.connectionManager.clearActiveHolePunchers();
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("cleanup punchers error: {}", e.getMessage());
      }

      try {
         this.connectionManager.clearActiveUdpTransports();
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("cleanup udp transports error: {}", e.getMessage());
      }

      try {
         // 正常退房也要释放 TURN 会话（此前只在收到对端 disconnect 信令时清理，keepalive 会泄漏）
         this.connectionManager.cleanupTurnQuietly();
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("cleanup turn error: {}", e.getMessage());
      }

      try {
         P2PBridge.disconnect();
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("cleanup P2PBridge disconnect error: {}", e.getMessage());
      }

      try {
         RoomManager.RoomState state = this.currentRoom.get();
         if (state != null && state != PENDING && state.roomInfo.isHost()) {
            int bridgePort = P2PBridge.getHostPort();
            if (bridgePort > 0) {
               UPnPManager.closePort(bridgePort);
            }

            UPnPManager.closePort(state.roomInfo.getHostPort());
            if (state.roomInfo.getBedrockPort() > 0) {
               UPnPManager.closeUdpPort(state.roomInfo.getBedrockPort());
            }
         }
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("cleanup UPnP error: {}", e.getMessage());
      }

      try {
         this.topologyClient.onRoomLeft();
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("cleanup topology error: {}", e.getMessage());
      }

      try {
         TerracottaManager.shutdown();
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("cleanup terracotta error: {}", e.getMessage());
      }
   }

   public void leaveRoomSync() {
      this.intentionalLeave = true;
      this.stopScheduledTasks();
      this.roomLostHandled.set(true);
      this.connectionManager.setConnectionCycleActive(false);
      this.connectionManager.setReversePunchAttempted(false);
      ConnectionHelper.resetConnecting();
      this.connectionManager.setStunProbeResult(null);
      this.connectionManager.getStunProbeFutureRef().set(null);
      this.connectionManager.killDualRace();
      this.connectionManager.resetDualRaceState();
      this.connectionManager.resetContinuousRetryState();
      this.connectionManager.resetIceRestartState();
      this.guestOpPolicyRoomCode = "";
      // H2: 离开房间时清空已应用OP记录
      this.opPolicyAppliedPlayers.clear();
      this.opPolicyAppliedRoomCode = "";
      RoomManager.RoomState state = this.currentRoom.getAndSet(null);
      if (state != null && state != PENDING) {
         this.cleanupRoomResources();

         try {
            this.performLeave(state);
         } catch (Exception e) {
            VoxLinkMod.LOGGER.warn("Sync leave error: {}", e.getMessage());
         }
      } else {
         this.cancelPendingCreate();

         try {
            TerracottaManager.shutdown();
         } catch (Exception e) {
            VoxLinkMod.LOGGER.debug("cleanup terracotta error: {}", e.getMessage());
         }
      }
   }

   private void performLeave(RoomManager.RoomState state) {
      CompletableFuture<Void> leaveFuture;
      if (state.roomInfo.isHost()) {
         leaveFuture = this.signalingClient.leaveRoom(state.roomInfo.getCode(), state.roomInfo.getToken(), true).thenAccept(response -> {
            if (!response.success) {
               String leaveErr = response.error != null ? response.error : "";
               if (leaveErr.contains("INVALID_TOKEN") || leaveErr.contains("ROOM_NOT_FOUND") || leaveErr.contains("ROOM_EXPIRED")) {
                  VoxLinkMod.LOGGER.debug("Server leave room skipped (room gone): {}", leaveErr);
               } else {
                  VoxLinkMod.LOGGER.warn("Server leave room failed: {}", leaveErr);
               }
            }
         }).exceptionally(e -> {
            VoxLinkMod.LOGGER.warn("Server leave room failed: {}", e.getMessage());
            return null;
         });
      } else {
         leaveFuture = this.signalingClient
            .sendSignal(state.roomInfo.getCode(), state.roomInfo.getToken(), false, "disconnect", new JsonObject(), "host")
            .exceptionally(e -> {
               VoxLinkMod.LOGGER.warn("Send disconnect signal failed: {}", e.getMessage());
               return null;
            })
            .thenCompose(v -> this.signalingClient.leaveRoom(state.roomInfo.getCode(), state.roomInfo.getToken(), false).thenAccept(response -> {
               if (!response.success) {
                  VoxLinkMod.LOGGER.warn("Server leave room failed: {}", response.error);
               }
            }).exceptionally(e -> {
               VoxLinkMod.LOGGER.warn("Server leave room failed: {}", e.getMessage());
               return null;
            }));
      }

      leaveFuture.whenComplete((v, ex) -> {
         if (state.roomInfo.isHost()) {
            int bridgePort = P2PBridge.getHostPort();
            if (VoxLinkMod.getConfig().isAutoUPnP()) {
               if (bridgePort > 0) {
                  UPnPManager.closePort(bridgePort);
               }

               UPnPManager.closePort(state.roomInfo.getHostPort());
               if (state.roomInfo.getBedrockPort() > 0) {
                  UPnPManager.closeUdpPort(state.roomInfo.getBedrockPort());
               }
            }
         }

         P2PBridge.disconnect();
         this.topologyClient.onRoomLeft();
      });
   }

   public void closeRoom(String detail) {
      this.leaveRoom(detail);
   }


   public RoomInfo getCurrentRoom() {
      RoomManager.RoomState state = this.currentRoom.get();
      return state != null && state != PENDING ? state.roomInfo : null;
   }

   public RoomInfo setupTerracottaGuestRoom(String roomCode) {
      RoomInfo roomInfo = new RoomInfo(roomCode, "Terracotta", false, 20, "", false, 0, "unknown");
      RoomManager.RoomState state = new RoomManager.RoomState(roomInfo);
      RoomManager.RoomState old = this.currentRoom.getAndSet(state);
      if (old != null && old != PENDING && old.roomInfo.isHost()) {
         try {
            this.cleanupRoomResources();
         } catch (Exception e) {
            VoxLinkMod.LOGGER.debug("Terracotta takeover cleanup old resources failed: {}", e.getMessage());
         }
      }

      this.intentionalLeave = false;
      this.roomLostHandled.set(true);
      return roomInfo;
   }

   public boolean isInRoom() {
      RoomManager.RoomState state = this.currentRoom.get();
      return state != null && state != PENDING;
   }

   private synchronized void stopScheduledTasks() {
      if (this.heartbeatFuture != null) {
         this.heartbeatFuture.cancel(false);
         this.heartbeatFuture = null;
      }

      if (this.signalPollFuture != null) {
         this.signalPollFuture.cancel(false);
         this.signalPollFuture = null;
      }

      // 离开房间/关闭时清理 WS 推送监听器
      this.signalingClient.setSignalPushHandler(null);
      this.connectionManager.stopAllConnectionWork();
      // 互通（双向）：房主侧 HL 镜像隧道随房间拆解一并停止
      this.stopFedTunnel();
      // 任何完整拆解（主动离开/权威掉线）都应复位降级状态，避免影响下一房间
      this.signalingDegraded = false;
   }

   // 互通（双向）：房主侧 HL 镜像隧道（建房开通，退房/关房即停）
   private volatile FedTunnelClient fedTunnel;

   private synchronized void startFedTunnel(RoomInfo roomInfo, int localPort) {
      this.stopFedTunnel();
      Minecraft mc = Minecraft.getInstance();
      String fedCode = roomInfo.getFedCode().isEmpty() ? roomInfo.getCode() : roomInfo.getFedCode();
      this.fedTunnel = new FedTunnelClient(
         roomInfo.getFedHost(), roomInfo.getFedTunnelPort(), fedCode, roomInfo.getFedToken(), localPort,
         () -> mc != null && mc.getSingleplayerServer() != null && mc.level != null,
         () -> {
            IntegratedServer s = mc == null ? null : mc.getSingleplayerServer();
            return s == null ? 0 : s.getPlayerCount();
         },
         (msg, fatal) -> {
            if (fatal) {
               VoxLinkMod.LOGGER.warn("[fed-tunnel] {}", msg);
            }
         });
      this.fedTunnel.start();
      VoxLinkMod.LOGGER.info("[fed-tunnel] started code={} host={} tunnelPort={} localPort={}",
         roomInfo.getCode(), roomInfo.getFedHost(), roomInfo.getFedTunnelPort(), localPort);
   }

   public synchronized void stopFedTunnel() {
      FedTunnelClient t = this.fedTunnel;
      this.fedTunnel = null;
      if (t != null) {
         t.stop();
      }
   }

   private synchronized void handleNameModerationUpdate(RoomManager.RoomState state, String status, String reason, String newName, boolean approved) {
      if (status != null && !status.isEmpty()) {
         if (!status.equals(this.lastModerationStatus) || newName == null || !newName.equals(this.lastModeratedName)) {
            if (!status.equals(this.lastModerationStatus) || "approved".equals(status)) {
               this.lastModerationStatus = status;
               if (newName != null) {
                  this.lastModeratedName = newName;
               }

               Minecraft mc = Minecraft.getInstance();
               if (mc != null && mc.player != null) {
                  state.roomInfo.setNameApproved(approved);
                  if (approved && newName != null && !newName.isEmpty() && !"name_pending_review".equals(newName)) {
                     state.roomInfo.setName(newName);
                  }

                  mc.execute(
                     () -> {
                        if (mc.player != null) {
                           switch (status) {
                              case "approved":
                                 PlayerChat.send(mc.player, Component.translatable("voxlink.chat.name_approved"));
                                 if (newName != null && !newName.isEmpty()) {
                                    PlayerChat.send(mc.player, Component.literal("  " + newName).withStyle(ChatFormatting.GRAY));
                                 }
                                 break;
                              case "rejected":
                                 String reasonText = reason != null && !reason.isEmpty()
                                    ? reason
                                    : Component.translatable("voxlink.chat.unknown_reason").getString();
                                 PlayerChat.send(mc.player, Component.translatable("voxlink.chat.name_rejected_with_hint"));
                                 PlayerChat.send(mc.player, Component.translatable("voxlink.chat.reason_label", new Object[]{reasonText}));
                                 break;
                              case "unavailable":
                                 PlayerChat.send(mc.player, Component.translatable("voxlink.chat.name_unavailable"));
                                 PlayerChat.send(mc.player, Component.translatable("voxlink.chat.please_retry"));
                           }
                        }
                     }
                  );
               }
            }
         }
      }
   }

   public void setRoomLostCallback(Runnable callback) {
      this.roomLostCallback = callback;
   }


   public boolean isSignalingDegraded() {
      return this.signalingDegraded;
   }

   /** 传输类失败达到阈值：进入降级保活（数据面不动，停高频轮询，30s 探活）。 */
   private void enterSignalingDegraded() {
      if (this.signalingDegraded || this.currentRoom.get() == null) {
         return;
      }

      this.signalingDegraded = true;
      VoxLinkMod.LOGGER.warn("Signaling unreachable: entering degraded keep-alive — room & data plane kept, new joins paused until recovery");
      try {
         synchronized (this) {
            if (this.signalPollFuture != null) {
               this.signalPollFuture.cancel(false);
               this.signalPollFuture = null;
            }
         }
      } catch (Exception ignored) {
      }

      this.notifyChatYellow(Component.translatable("voxlink.signaling.degraded"));
      this.rescheduleHeartbeat(30L);
   }

   /** 心跳成功即退出降级：清计数、重启信号轮询、知会恢复。若房间实际已被服务器清理，后续权威错误会照常走掉线流程。 */
   private void exitSignalingDegradedIfAny() {
      if (!this.signalingDegraded) {
         return;
      }

      this.signalingDegraded = false;
      this.heartbeatFailCount.set(0);
      VoxLinkMod.LOGGER.info("Signaling recovered: resume heartbeat/poll and normal join flow");
      this.startSignalPoll();
      this.notifyChatYellow(Component.translatable("voxlink.signaling.recovered"));
   }

   private void notifyChatYellow(Component msg) {
      try {
         Minecraft mc = Minecraft.getInstance();
         if (mc != null && mc.player != null) {
            mc.execute(() -> {
               if (mc.player != null) {
                  PlayerChat.send(mc.player, msg.copy().withStyle(ChatFormatting.YELLOW));
               }
            });
         }
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("notify chat failed: {}", e.getMessage());
      }
   }

   private void handleRoomLost() {
      this.handleRoomLost("HEARTBEAT_FAILED");
   }

   void handleRoomLost(String reason) {
      if (this.roomLostHandled.compareAndSet(false, true)) {
         this.connectionManager.setConnectionCycleActive(false);
         ConnectionHelper.resetConnecting();
         this.roomLostReason = reason;
         this.stopScheduledTasks();
         ConnectionState.reset();
         RoomManager.RoomState captured = this.currentRoom.get();

         try {
            this.scheduler
               .execute(
                  () -> {
                     RoomManager.RoomState st = this.currentRoom.get();
                     if (st != null && st != PENDING && st == captured) {
                        if (!st.roomInfo.isHost()) {
                           try {
                              this.signalingClient
                                 .sendSignal(st.roomInfo.getCode(), st.roomInfo.getToken(), st.roomInfo.isHost(), "disconnect", new JsonObject(), "host");
                           } catch (Exception e) {
                              VoxLinkMod.LOGGER.debug("Send disconnect signal failed on room lost: {}", e.getMessage());
                           }

                           try {
                              this.signalingClient.leaveRoom(st.roomInfo.getCode(), st.roomInfo.getToken(), false);
                           } catch (Exception e) {
                              VoxLinkMod.LOGGER.debug("Leave failed on room lost: {}", e.getMessage());
                           }
                        }

                        if (st.roomInfo.isHost()) {
                           // 仅房主主动离开才发host_closing踢房客; 意外断连(心跳失败)不关房, 让已连房客存活
                           if (this.intentionalLeave) {
                              try {
                                 if (this.intentionalLeave) { this.signalingClient.leaveRoom(st.roomInfo.getCode(), st.roomInfo.getToken(), true); }
                              } catch (Exception e) {
                                 VoxLinkMod.LOGGER.debug("Leave failed on room lost (host): {}", e.getMessage());
                              }
                           }

                           int bridgePort = P2PBridge.getHostPort();
                           if (VoxLinkMod.getConfig().isAutoUPnP()) {
                              if (bridgePort > 0) {
                                 UPnPManager.closePort(bridgePort);
                              }

                              UPnPManager.closePort(st.roomInfo.getHostPort());
                              if (st.roomInfo.getBedrockPort() > 0) {
                                 UPnPManager.closeUdpPort(st.roomInfo.getBedrockPort());
                              }
                           }
                        }

                        // host失联仅关入口/停信令, 不拆已建立数据面, 让已连玩家存活; 加入端照常断
                        if (!st.roomInfo.isHost()) {
                           P2PBridge.disconnect();
                        }

                        try {
                           TerracottaManager.shutdown();
                        } catch (Exception ex) {
                           VoxLinkMod.LOGGER.debug("handleRoomLost terracotta shutdown: {}", ex.getMessage());
                        }

                        this.topologyClient.onRoomLeft();
                        this.currentRoom.compareAndSet(captured, null);
                        this.heartbeatFailCount.set(0);
                        boolean wasIntentional = this.intentionalLeave;
                        if (this.roomLostCallback != null && !wasIntentional) {
                           this.roomLostCallback.run();
                        }

                        this.intentionalLeave = false;
                     }
                  }
               );
         } catch (RejectedExecutionException e) {
            VoxLinkMod.LOGGER.warn("Scheduler closed, sync execute room lost cleanup");
            this.currentRoom.compareAndSet(captured, null);
            if (captured != null && captured != PENDING) {
               if (!captured.roomInfo.isHost()) {
                  try {
                     this.signalingClient.sendSignal(captured.roomInfo.getCode(), captured.roomInfo.getToken(), false, "disconnect", new JsonObject(), "host");
                  } catch (Exception ex) {
                     VoxLinkMod.LOGGER.debug("Send disconnect signal failed on room lost (sync fallback): {}", ex.getMessage());
                  }

                  try {
                     this.signalingClient.leaveRoom(captured.roomInfo.getCode(), captured.roomInfo.getToken(), false);
                  } catch (Exception ex) {
                     VoxLinkMod.LOGGER.debug("Leave failed on room lost (sync fallback): {}", ex.getMessage());
                  }
               }

               if (captured.roomInfo.isHost()) {
                  if (this.intentionalLeave) {
                     try {
                        if (this.intentionalLeave) { this.signalingClient.leaveRoom(captured.roomInfo.getCode(), captured.roomInfo.getToken(), true); }
                     } catch (Exception ex) {
                        VoxLinkMod.LOGGER.debug("Leave failed on room lost (sync fallback): {}", ex.getMessage());
                     }
                  }

                  int bridgePort = P2PBridge.getHostPort();
                  if (VoxLinkMod.getConfig().isAutoUPnP()) {
                     if (bridgePort > 0) {
                        UPnPManager.closePort(bridgePort);
                     }

                     UPnPManager.closePort(captured.roomInfo.getHostPort());
                     if (captured.roomInfo.getBedrockPort() > 0) {
                        UPnPManager.closeUdpPort(captured.roomInfo.getBedrockPort());
                     }
                  }
               }
            }

            P2PBridge.disconnect();

            try {
               TerracottaManager.shutdown();
            } catch (Exception ex) {
               VoxLinkMod.LOGGER.debug("handleRoomLost sync terracotta shutdown: {}", ex.getMessage());
            }

            this.topologyClient.onRoomLeft();
            if (!this.intentionalLeave) {
               this.notifyRoomLostActionBar(reason);
               if (this.roomLostCallback != null) {
                  try {
                     this.roomLostCallback.run();
                  } catch (Exception ex) {
                     VoxLinkMod.LOGGER.debug("roomLostCallback exception (sync fallback): {}", ex.getMessage());
                  }
               }
            }
         }
      }
   }

   private void notifyRoomLostActionBar(String reason) {
      try {
         Minecraft mc = Minecraft.getInstance();
         if (mc == null || mc.player == null) {
            return;
         }

         Object s = ScreenAccess.current(mc);
         if (s instanceof AttemptingJoinScreen ajs) {
            ajs.onRoomLost();
         }

         Component msg;
         if ("HOST_CLOSED".equals(reason) || "ROOM_CLOSED".equals(reason)) {
            msg = Component.translatable("voxlink.room_lost.host_closed");
         } else if ("HOST_DISCONNECTED".equals(reason)) {
            msg = Component.translatable("voxlink.room_lost.host_disconnected");
         } else if ("ROOM_NOT_FOUND".equals(reason)) {
            msg = Component.translatable("voxlink.room_lost.host_gone");
         } else if (!"TOKEN_INVALID".equals(reason) && !"INVALID_TOKEN".equals(reason)) {
            msg = Component.translatable("voxlink.room_lost.default");
         } else {
            msg = Component.translatable("voxlink.room_closed");
         }

         PlayerChat.send(mc.player, Component.translatable("voxlink.chat.error_prefix").append(msg));
         PlayerChat.send(mc.player, Component.translatable("voxlink.room_lost.hint"));
      } catch (NoClassDefFoundError | Exception e) {
         VoxLinkMod.LOGGER.debug("Show chat message failed: {}", e.getMessage());
      }
   }

   public String getRoomLostReason() {
      return this.roomLostReason;
   }

   private synchronized void startHeartbeat() {
      ScheduledFuture<?> oldHeartbeat = this.heartbeatFuture;
      this.heartbeatFuture = null;
      if (oldHeartbeat != null) {
         oldHeartbeat.cancel(false);
      }

      this.heartbeatGeneration.incrementAndGet();
      this.heartbeatFailCount.set(0);
      this.heartbeatSeq.set(0);
      long interval = Math.max(VoxLinkMod.getConfig().getHeartbeatInterval(), 5L);
      this.currentHeartbeatInterval = interval;
      this.heartbeatFuture = this.scheduler.scheduleAtFixedRate(this::heartbeatTask, interval, interval, TimeUnit.SECONDS);
   }

   private void rescheduleHeartbeat(long newInterval) {
      if (this.currentRoom.get() != null) {
         synchronized (this) {
            this.currentHeartbeatInterval = newInterval;
            ScheduledFuture<?> oldFuture = this.heartbeatFuture;
            this.heartbeatFuture = null;
            if (oldFuture != null) {
               oldFuture.cancel(false);
            }

            this.heartbeatFuture = this.scheduler.scheduleAtFixedRate(this::heartbeatTask, newInterval, newInterval, TimeUnit.SECONDS);
         }
      }
   }

   private void rescheduleSignalPoll(long newInterval) {
      if (this.currentRoom.get() != null) {
         synchronized (this) {
            this.currentSignalPollInterval = newInterval;
            ScheduledFuture<?> oldFuture = this.signalPollFuture;
            this.signalPollFuture = null;
            if (oldFuture != null) {
               oldFuture.cancel(false);
            }

            this.scheduleSignalPoll();
         }
      }
   }

   private void heartbeatTask() {
      try {
         RoomManager.RoomState state = this.currentRoom.get();
         if (state == null || state == PENDING) {
            return;
         }

         String natType = state.roomInfo.getNatType() != null ? state.roomInfo.getNatType() : "unknown";
         JsonObject peerLatency = this.topologyClient.pollAndGetPeerLatency();
         int seq = this.heartbeatSeq.incrementAndGet();
         RoomManager.RoomState capturedState = state;
         int mcPlayerCount = 0;
         if (state.roomInfo.isHost()) {
            MinecraftServer server = Minecraft.getInstance().getSingleplayerServer();
            if (server != null) {
               mcPlayerCount = server.getPlayerList().getPlayerCount();
            }
         }

         this.signalingClient
            .heartbeat(
               state.roomInfo.getCode(),
               state.roomInfo.getToken(),
               state.roomInfo.isHost(),
               natType,
               0.1,
               peerLatency,
               seq,
               this.topologyClient.getOverlayManager().getLocalPort(),
               mcPlayerCount
            )
            .thenAccept(
               response -> {
                  if (this.currentRoom.get() == capturedState) {
                     if (!response.success) {
                        if (!"RATE_LIMITED".equals(response.error) && !"CDN_ERROR".equals(response.error)) {
                           if ("ROOM_EVICTED".equals(response.error)) {
                              VoxLinkMod.LOGGER.warn("Kicked by server (heartbeat)");
                              this.notifyRoomEvicted();
                              return;
                           }

                           if (!"ROOM_NOT_FOUND".equals(response.error)
                              && !"ROOM_EXPIRED".equals(response.error)
                              && !"INVALID_TOKEN".equals(response.error)
                              && !"ROOM_CLOSED".equals(response.error)) {
                              int fails = this.heartbeatFailCount.incrementAndGet();
                              int shown = Math.min(fails, 8);
                              VoxLinkMod.LOGGER.warn("Heartbeat failed ({}/{}): {}", new Object[]{shown, 8, response.error});
                              if ("SERVER_403".equals(response.error) || "SERVER_404".equals(response.error)) {
                                 VoxLinkMod.LOGGER.warn("Server temp error ({}), not counted as heartbeat fail", response.error);
                                 this.heartbeatFailCount.decrementAndGet();
                                 // 服务器有应答即链路活着：若处于降级态（轮询已被取消）必须恢复轮询，
                                 // 否则限流/CDN 抖动期间进入降级后会因软错误分支永不退出而信号黑洞
                                 this.exitSignalingDegradedIfAny();
                              }

                              if (fails >= 8 && !this.signalingDegraded) {
                                 VoxLinkMod.LOGGER.error("Heartbeat failed {} times: degraded keep-alive (room kept, joins paused)", fails);
                                 this.enterSignalingDegraded();
                              }

                              return;
                           }

                           VoxLinkMod.LOGGER.warn("Room no longer exists (heartbeat): {}", response.error);
                           this.handleRoomLost(
                              "ROOM_CLOSED".equals(response.error)
                                 ? "HOST_CLOSED"
                                 : ("INVALID_TOKEN".equals(response.error) ? "TOKEN_INVALID" : response.error)
                           );
                           return;
                        }

                        this.heartbeatFailCount.set(0);
                        // 限流/CDN 5xx 说明链路本身可达：若处于降级态（轮询已被取消）必须恢复轮询。
                        // 轮询自身对 429/5xx 有指数退避（backoffSignalPollInterval），不会打爆；
                        // 否则降级后遇到持续限流将永不退出，信号黑洞直到重进房间
                        this.exitSignalingDegradedIfAny();
                        long newInterval = Math.min(this.currentHeartbeatInterval * 2L, 30L);
                        if (response.retryAfter > 0) {
                           newInterval = Math.max(newInterval, response.retryAfter);
                        }

                        if (newInterval != this.currentHeartbeatInterval) {
                           VoxLinkMod.LOGGER.warn("Heartbeat {}/backoff to {}s", response.error, newInterval);
                           this.rescheduleHeartbeat(newInterval);
                        }

                        return;
                     } else {
                        this.exitSignalingDegradedIfAny();
                        this.heartbeatFailCount.set(0);
                        long baseInterval = Math.max(VoxLinkMod.getConfig().getHeartbeatInterval(), 5L);
                        if (this.currentHeartbeatInterval > baseInterval) {
                           VoxLinkMod.LOGGER.info("Heartbeat recovered, restore interval to {}s", baseInterval);
                           this.rescheduleHeartbeat(baseInterval);
                        }

                        if (response.data != null && response.data.has("topology") && !response.data.get("topology").isJsonNull()) {
                           JsonObject topoInstruction = response.data.getAsJsonObject("topology");

                           try {
                              Minecraft.getInstance().execute(() -> this.topologyClient.handleTopologyInstruction(topoInstruction));
                           } catch (NoClassDefFoundError var9) {
                           }
                        }

                        if (response.data != null && response.data.has("heartbeatInterval")) {
                           long serverInterval = response.data.get("heartbeatInterval").getAsLong();
                           long effectiveInterval = Math.max(serverInterval, 5L);
                           if (effectiveInterval != this.currentHeartbeatInterval) {
                              VoxLinkMod.LOGGER.info("Adjust heartbeat interval: server={}s, actual={}s", serverInterval, effectiveInterval);
                              this.rescheduleHeartbeat(effectiveInterval);
                           }
                        }

                        if (response.data != null && response.data.has("currentPlayers")) {
                           try {
                              int players = response.data.get("currentPlayers").getAsInt();
                              capturedState.roomInfo.setCurrentPlayers(players);
                              if (capturedState.roomInfo.isHost()
                                 && players <= 1
                                 && capturedState.roomInfo.getPeerCount() == 0
                                 && capturedState.roomInfo.hasEverHadPeer()) {
                                 if (++this.hostAloneCount >= 3) {
                                    this.hostAloneCount = 0;
                                    this.connectionManager.notifyAllPeersGone();
                                 }
                              } else {
                                 this.hostAloneCount = 0;
                              }
                           } catch (Exception var11) {
                           }
                        }

                        if (response.data != null && response.data.has("nameModerationStatus")) {
                           try {
                              String status = response.data.get("nameModerationStatus").getAsString();
                              String newName = response.data.has("name") ? response.data.get("name").getAsString() : null;
                              this.handleNameModerationUpdate(
                                 capturedState,
                                 status,
                                 response.data.has("nameModerationReason") ? response.data.get("nameModerationReason").getAsString() : null,
                                 newName,
                                 response.data.has("nameApproved") && response.data.get("nameApproved").getAsBoolean()
                              );
                           } catch (Exception var10) {
                           }
                        }
                     }
                  }
               }
            )
            .exceptionally(ex -> {
               int fails = this.heartbeatFailCount.incrementAndGet();
               int shown = Math.min(fails, 8);
               VoxLinkMod.LOGGER.warn("Heartbeat exception ({}/{}): {}", new Object[]{shown, 8, ex.getMessage()});
               if (fails >= 8 && !this.signalingDegraded) {
                  this.enterSignalingDegraded();
               }

               return null;
            });
      } catch (Exception e) {
         VoxLinkMod.LOGGER.error("Heartbeat task sync error", e);
      }
   }

   // WS健康期轮询静默休眠,第6拍(30s)安全网补拉,防推送漏收与半开黑洞
   private static final int WS_SAFETY_NET_TICKS = 6;
   private int wsSafetyTicks = 0;

   private void startSignalPoll() {
      this.signalPollTimestamp.set(System.currentTimeMillis() - 10000L);
      // 首拍真拉清积压(WS订阅前写入的信号推送不会送达)
      this.forcePollOnce.set(true);
      RoomManager.RoomState state = this.currentRoom.get();
      if (this.signalingClient.isWsConnected()) {
         // WS 健康：轮询静默休眠，5s 空转节拍
         this.currentSignalPollInterval = 5000L;
      } else if (state != null && !state.roomInfo.isHost()) {
         this.currentSignalPollInterval = 200L;
      } else {
         this.currentSignalPollInterval = VoxLinkMod.getConfig().getSignalPollInterval();
      }

      // 注册 WS 推送消费：推送 data 与轮询响应 data 同构，直接复用 handleSignalPollResponse 路径
      this.registerSignalPushHandler();
      // WS 重连成功后单次补拉
      this.signalingClient.setWsReconnectedListener(this::catchUpSignalOnce);
      // 预热 WS：首批心跳/信号请求直接走 WS，不必等第一次 HTTP 兜底触发建连
      this.signalingClient.preconnectWebSocket();
      this.scheduleSignalPoll();
   }

   private void registerSignalPushHandler() {
      this.signalingClient.setSignalPushHandler(data -> {
         if (data == null) {
            return;
         }
         RoomManager.RoomState state = this.currentRoom.get();
         if (state == null || state == PENDING) {
            return;
         }
         // 切到 RoomManager 轮询用的 scheduler，与 doSignalPoll 处于同一线程安全域
         this.scheduler.execute(() -> {
            try {
               SignalingClient.ApiResponse pushResponse = new SignalingClient.ApiResponse(true, null, null, data);
               this.handleSignalPollResponse(pushResponse);
            } catch (Exception e) {
               VoxLinkMod.LOGGER.warn("Signal push handle error: {}", e.getMessage());
            }
         });
      });
   }

   private void scheduleSignalPoll() {
      this.scheduler.execute(this::doSignalPoll);
      long interval = this.currentSignalPollInterval;
      RoomManager.RoomState state = this.currentRoom.get();
      if (state != null && state != PENDING && !state.roomInfo.isHost() && interval <= 250L) {
         interval += ThreadLocalRandom.current().nextInt(100);
      }

      this.signalPollFuture = this.scheduler.scheduleAtFixedRate(this::doSignalPoll, interval, interval, TimeUnit.MILLISECONDS);
   }

   /** WS 重连后单次补拉。 */
   public void catchUpSignalOnce() {
      RoomManager.RoomState state = this.currentRoom.get();
      if (state == null || state == PENDING) {
         return;
      }
      this.forcePollOnce.set(true);
      this.scheduler.execute(this::doSignalPoll);
   }

   private void doSignalPoll() {
      try {
         RoomManager.RoomState state = this.currentRoom.get();
         if (state == null || state == PENDING) {
            return;
         }

         // WS健康:休眠5拍后第6拍安全网补拉(防推送漏收/半开黑洞)
         if (this.signalingClient.isWsConnected() && !this.forcePollOnce.getAndSet(false)) {
            if (++this.wsSafetyTicks < WS_SAFETY_NET_TICKS) {
               this.recoverSignalPollInterval();
               return;
            }
            this.wsSafetyTicks = 0;
         } else {
            this.wsSafetyTicks = 0;
         }

         if (!this.signalPollInFlight.compareAndSet(false, true)) {
            return;
         }

         RoomManager.RoomState capturedState = state;
         int seq = this.pollCount.incrementAndGet();
         long startTime = System.currentTimeMillis();
         this.signalingClient
            .pollSignals(state.roomInfo.getCode(), state.roomInfo.getToken(), state.roomInfo.isHost(), this.signalPollTimestamp.get())
            .thenAccept(
               response -> {
                  if (this.currentRoom.get() != capturedState) {
                     this.signalPollInFlight.set(false);
                  } else {
                     long elapsed = System.currentTimeMillis() - startTime;
                     if (seq <= 5 || elapsed > 5000L || !response.success) {
                        VoxLinkMod.LOGGER
                           .info(
                              "[RoomManager] Signal poll #{}: {}ms, success={}, hasSignals={}",
                              new Object[]{
                                 seq,
                                 elapsed,
                                 response.success,
                                 response.success && response.data != null && (response.data.has("s") || response.data.has("signals"))
                              }
                           );
                     }

                     try {
                        this.handleSignalPollResponse(response);
                     } catch (Exception e) {
                        VoxLinkMod.LOGGER.warn("Signal poll response handle error: {}", e.getMessage());
                     }
                  }
               }
            )
            .exceptionally(ex -> {
               long elapsed = System.currentTimeMillis() - startTime;
               VoxLinkMod.LOGGER.warn("Signal poll #{} error ({}ms): {}", new Object[]{seq, elapsed, ex.getMessage()});
               return null;
            })
            .whenComplete((r, ex) -> this.signalPollInFlight.set(false));
      } catch (Exception e) {
         this.signalPollInFlight.set(false);
         VoxLinkMod.LOGGER.error("Signal poll sync error", e);
      }
   }

   private void handleSignalPollResponse(SignalingClient.ApiResponse response) {
      if (!response.success || response.data == null || !response.data.has("s") && !response.data.has("signals")) {
         if (response.success && response.data != null && response.data.has("ts")) {
            this.signalPollTimestamp.accumulateAndGet(response.data.get("ts").getAsLong(), Math::max);
            this.recoverSignalPollInterval();
         } else if (!response.success) {
            VoxLinkMod.LOGGER.warn("[RoomManager] Signal poll failed: {} - {}", response.error, response.message);
            if ("RATE_LIMITED".equals(response.error)
               || "CDN_ERROR".equals(response.error)
               || "SERVER_403".equals(response.error)
               || "SERVER_404".equals(response.error)) {
               this.backoffSignalPollInterval();
               return;
            }

            if ("ROOM_EVICTED".equals(response.error)) {
               VoxLinkMod.LOGGER.warn("Kicked by server (signal poll)");
               this.notifyRoomEvicted();
            } else if ("ROOM_NOT_FOUND".equals(response.error)
               || "ROOM_EXPIRED".equals(response.error)
               || "INVALID_TOKEN".equals(response.error)
               || "ROOM_CLOSED".equals(response.error)) {
               VoxLinkMod.LOGGER.warn("Room no longer exists on server: {}", response.error);
               this.handleRoomLost(
                  "ROOM_CLOSED".equals(response.error) ? "HOST_CLOSED" : ("INVALID_TOKEN".equals(response.error) ? "TOKEN_INVALID" : response.error)
               );
            }
         } else if (response.success) {
            this.recoverSignalPollInterval();
         }
      } else {
         String sigKey = response.data.has("s") ? "s" : "signals";
         String tsKey = response.data.has("ts") ? "ts" : "timestamp";
         if (!response.data.get(sigKey).isJsonArray()) {
            return;
         }

         JsonArray signals = response.data.getAsJsonArray(sigKey);
         VoxLinkMod.LOGGER.debug("[RoomManager] Signal poll: received {} signals", signals.size());

         for (JsonElement element : signals) {
            if (element.isJsonObject()) {
               // 单条信号异常不得中断整批: 畸形 caps/more 曾让后续信号全部丢失
               try {
                  JsonObject signal = element.getAsJsonObject();
                  String sigType = asStringOr(signal, "type", "unknown");
                  VoxLinkMod.LOGGER.info("[RoomManager] Signal dispatch: type={}, from={}", sigType, asStringOr(signal, "from", "?"));
                  this.handleSignal(signal);
                  if (signal.has("timestamp") && !signal.get("timestamp").isJsonNull()) {
                     this.signalPollTimestamp.accumulateAndGet(signal.get("timestamp").getAsLong(), Math::max);
                  }
               } catch (Exception e) {
                  VoxLinkMod.LOGGER.warn("[RoomManager] Malformed signal ignored: {}", e.getMessage());
               }
            }
         }

         if (response.data.has(tsKey)) {
            this.signalPollTimestamp.accumulateAndGet(response.data.get(tsKey).getAsLong(), Math::max);
         }

         this.recoverSignalPollInterval();
      }
   }

   /** 取字符串字段; 非 primitive 一律按缺省处理(防 getAsString 抛异常)。 */
   static String asStringOr(JsonObject o, String key, String def) {
      if (o == null || !o.has(key) || o.get(key).isJsonNull() || !o.get(key).isJsonPrimitive()) {
         return def;
      }
      try {
         return o.get(key).getAsString();
      } catch (Exception e) {
         return def;
      }
   }

   private void backoffSignalPollInterval() {
      long newInterval = Math.min(this.currentSignalPollInterval * 2L, 10000L);
      if (newInterval != this.currentSignalPollInterval) {
         VoxLinkMod.LOGGER.warn("Signal poll rate limited/CDN error, backoff to {}ms", newInterval);
         this.rescheduleSignalPoll(newInterval);
      }
   }

   private void recoverSignalPollInterval() {
      RoomManager.RoomState state = this.currentRoom.get();
      boolean isJoiner = state != null && state != PENDING && !state.roomInfo.isHost();
      // 加入方在 WS 健康时放宽到 1000ms，断开恢复 250ms；房主不变
      // WS 健康时信号由推送实时到达，轮询只是安全网：双方统一放宽到 5s；
      // WS 断开时恢复高频兜底（加入方 250ms，房主用配置值），最多一个旧间隔内完成切换
      long normalInterval = this.signalingClient.isWsConnected()
         ? 5000L
         : (isJoiner ? 250L : VoxLinkMod.getConfig().getSignalPollInterval());
      if (this.currentSignalPollInterval != normalInterval) {
         this.currentSignalPollInterval = normalInterval;
         this.rescheduleSignalPoll(normalInterval);
      }
   }

   /** 轮询是否处于限流退避档(≥10s)。 */
   public boolean isSignalPollBackedOff() {
      return this.currentSignalPollInterval >= 10000L;
   }

   private void handleSignal(JsonObject signal) {
      if (signal.has("type") && !signal.get("type").isJsonNull() && signal.has("from") && !signal.get("from").isJsonNull()) {
         String type = signal.get("type").getAsString();
         String from = signal.get("from").getAsString();
         JsonObject data = signal.has("data") && signal.get("data").isJsonObject() ? signal.getAsJsonObject("data") : new JsonObject();
         VoxLinkMod.LOGGER.debug("Received signal: type={}, from={}", type, from);
         // 信令来源门控（1.1.9，与 server-go/signal_auth.go 的服务端矩阵配套的第二道防线）：
         // 服务端把 from 绑成 token 推导出的真实身份 —— 房主发出的信令 from 恒为 "host"、
         // 房客恒为其 clientId、服务端注入恒为 "server"，三者客户端都无法伪造。
         // 修复前同房间任一成员发 host_closing 即可让全房（含房主）拆线；发
         // turn_alloc / relay_setup / peer_port / tcp_punch_info 即可把本端出连目标
         // 改写成它指定的地址，再把承载 MC 流量的隧道桥过去。
         RoomManager.RoomState sigState = this.currentRoom.get();
         if (sigState != null && sigState != PENDING) {
            boolean fromOk = "host".equals(from) || "server".equals(from);
            if (!fromOk && sigState.roomInfo.isHost()) {
               // 房主侧：新房客由 join_request 引入（此时尚未登记），其余必须是自家在册房客
               fromOk = "join_request".equals(type) || sigState.roomInfo.getPeer(from) != null;
            }
            if (!fromOk) {
               VoxLinkMod.LOGGER.warn("[Security] Discarded signal from unexpected source: type={}, from={}", type, from);
               return;
            }
         }

         switch (type) {
            case "join_request":
               this.connectionManager.handleJoinRequest(from, data);
               break;
            case "mods_request":
               icu.wuhui.voxlink.modsync.ModSyncManifestService.onModsRequest(data);
               break;
            case "mods_fetch_request":
               icu.wuhui.voxlink.modsync.ModSyncManifestService.onFetchRequest(data);
               break;
            case "mods_fetch_done":
               icu.wuhui.voxlink.modsync.TurnModsClient.onFetchDone(data);
               break;
            case "holepunch_offer":
               this.connectionManager.handleHolePunchOffer(from, data);
               break;
            case "holepunch_mapped":
               this.connectionManager.markHostTrickleMapped(data);
               this.connectionManager.handleHolepunchMapped(from, data);
               break;
            case "holepunch_answer":
               this.connectionManager.handleHolePunchAnswer(from, data);
               break;
            case "connected":
               this.handleConnected(from, data);
               break;
            case "disconnect":
               this.handleDisconnect(from, data);
               break;
            case "host_closing":
               // 关房只认host/server，房客不可触发
               if (!"host".equals(from) && !"server".equals(from)) {
                  VoxLinkMod.LOGGER.warn("[Security] Discarded host_closing from untrusted source: {}", from);
                  break;
               }
               this.handleHostClosing(from, data);
               break;
            case "room_evicted":
               // 驱逐通知只认host/server
               if (!"host".equals(from) && !"server".equals(from)) {
                  VoxLinkMod.LOGGER.warn("[Security] Discarded room_evicted from untrusted source: {}", from);
                  break;
               }
               this.handleRoomEvicted(from, data);
               break;
            case "punch_info":
               this.connectionManager.handlePunchInfo(from, data);
               break;
            case "peer_port":
               this.connectionManager.handlePeerPort(from, data);
               break;
            case "reverse_holepunch_offer":
               this.connectionManager.handleReverseHolepunchOffer(from, data);
               break;
            case "reverse_punch_info":
               this.connectionManager.handleReversePunchInfo(from, data);
               break;
            case "tcp_simopen_request":
               this.connectionManager.handleTcpSimopenRequest(from, data);
               break;
            case "relay_request":
               this.connectionManager.handleRelayRequest(from, data);
               break;
            case "relay_accept":
               this.connectionManager.handleRelayAccept(from, data);
               break;
            case "relay_declined":
               this.connectionManager.handleRelayDeclined(from, data);
               break;
            case "relay_setup":
               this.connectionManager.handleRelaySetup(from, data);
               break;
            case "relay_notify":
               this.connectionManager.handleRelayNotify(from, data);
               break;
            case "relay_ready":
               this.connectionManager.handleRelayReady(from, data);
               break;
            case "turn_alloc":
               this.connectionManager.handleTurnAlloc(from, data);
               break;
            case "turn_ready":
               this.connectionManager.handleTurnReady(from, data);
               break;
            case "turn_nack":
               this.connectionManager.handleTurnNack(from, data);
               break;

            case "turn_bg_punch":
               this.connectionManager.handleTurnBgPunch(from, data);
               break;
            case "turn_stby":
               this.connectionManager.handleTurnStby(from, data);
               break;
            case "cancel_connection":
               this.connectionManager.handleCancelConnection(from, data);
               break;
            case "incompatible":
               // MC版本不匹配预检结果(S822QF)：提示并终止加入流程；老版本对端走default忽略
               this.connectionManager.handleIncompatibleVersion(from, data);
               break;
            case "ice_restart":
               this.connectionManager.handleIceRestart(from, data);
               break;
            case "room_name_approved":
               RoomManager.RoomState stxx = this.currentRoom.get();
               if (stxx != null && stxx != PENDING) {
                  String approvedName = data.has("name") ? data.get("name").getAsString() : null;
                  this.handleNameModerationUpdate(stxx, "approved", null, approvedName, true);
               }
               break;
            case "room_name_rejected":
               RoomManager.RoomState stx = this.currentRoom.get();
               if (stx != null && stx != PENDING) {
                  String rejectedName = data.has("name") ? data.get("name").getAsString() : null;
                  String rejectedReason = data.has("reason") ? data.get("reason").getAsString() : null;
                  this.handleNameModerationUpdate(stx, "rejected", rejectedReason, rejectedName, false);
               }
               break;
            case "room_name_unavailable":
               RoomManager.RoomState st = this.currentRoom.get();
               if (st != null && st != PENDING) {
                  String unavailableName = data.has("name") ? data.get("name").getAsString() : null;
                  this.handleNameModerationUpdate(st, "unavailable", null, unavailableName, false);
               }
               break;
            case "topology_optimization_done":
               this.topologyClient.handleTopologySignal(type, data);
               break;
            case "topology_change":
               this.topologyClient.handleTopologySignal(type, data);
               break;
            case "tcp_punch_info":
               this.connectionManager.handleTcpPunchInfo(from, data);
               break;
            case "tcp_punch_go":
               this.connectionManager.handleTcpPunchGo(from, data);
               break;
            default:
               VoxLinkMod.LOGGER.debug("Unknown signal type: {}", type);
         }
      } else {
         VoxLinkMod.LOGGER.warn("Skip malformed signal: missing type or from");
      }
   }

   public ConnectionManager getConnectionManager() {
      return this.connectionManager;
   }

   public boolean isConnectionCycleActive() {
      return this.connectionManager.isConnectionCycleActive();
   }

   public boolean isConnectionActive() {
      return this.connectionManager.isConnectionActive();
   }

   private void handleConnected(String from, JsonObject data) {
      VoxLinkMod.LOGGER.info("Peer connected: {}", from);
      RoomManager.RoomState st = this.currentRoom.get();
      if (st != null && st != PENDING && st.roomInfo.isHost()) {
         if (from != null && (this.connectionManager.hasUdpTransport(from) || P2PBridge.hasActiveBridgePairs())) {
            this.connectionManager.stopAllPunchingAfterHostBridge();
            this.connectionManager.flushQueuedJoinRequestsAfterWin();
         } else {
            VoxLinkMod.LOGGER.info("[RoomManager] Peer connected but host transport not ready, keep punching");
         }
         // 幽灵连接防护：joiner桥就绪信令到达后，host才允许进入CONNECTED(双向证据)
         this.connectionManager.onPeerBridgeReady(st, from);
         // 访客/宿主OP基线每个房间只应用一次(以roomCode记), 避免每次有玩家连接都重跑、
         // 覆盖玩家手动 /op /deop
         String roomCode = st.roomInfo.getCode();
         if (roomCode != null && !roomCode.equals(this.guestOpPolicyRoomCode)) {
            this.guestOpPolicyRoomCode = roomCode;
            // H2: 切换到新房间前清空旧房间的"已应用"集合,避免跨房间污染
            this.opPolicyAppliedPlayers.clear();
            this.opPolicyAppliedRoomCode = "";
            this.scheduler.schedule(() -> {
               try {
                  Minecraft mc = Minecraft.getInstance();
                  if (mc == null) {
                     return;
                  }
                  mc.execute(() -> this.applyGuestOpPolicy(st, mc));
               } catch (Exception e) {
                  VoxLinkMod.LOGGER.warn("[RoomManager] handleConnected exception: {}", e.getMessage());
               }
            }, 2L, TimeUnit.SECONDS);
         } else if (roomCode != null && roomCode.equals(this.guestOpPolicyRoomCode)
            && (st.roomInfo.isHostOp() != this.opPolicyAppliedHostOp
               || st.roomInfo.isGuestOp() != this.opPolicyAppliedGuestOp)) {
            // H2: 同一房间内用户改了 hostOp/guestOp 开关,清空已应用集合触发全量重应用
            this.opPolicyAppliedPlayers.clear();
            this.opPolicyAppliedRoomCode = "";
            this.scheduler.schedule(() -> {
               try {
                  Minecraft mc = Minecraft.getInstance();
                  if (mc == null) {
                     return;
                  }
                  mc.execute(() -> this.applyGuestOpPolicy(st, mc));
               } catch (Exception e) {
                  VoxLinkMod.LOGGER.warn("[RoomManager] handleConnected exception: {}", e.getMessage());
               }
            }, 2L, TimeUnit.SECONDS);
         }
      }
   }

   public void applyOpPolicy(MinecraftServer server, boolean hostOp, boolean guestOp) {
      // P0 安全修复：host 判定优先用 LanHostRegistry 启动快照 UUID（离线模式下同名/同
      // 离线UUID 的攻击者不再被误判为房主）；快照为空时回退旧的 name 匹配以保底不回归。
      Set<UUID> bootstrapSnapshot = LanHostRegistry.snapshot();
      String hostName = Minecraft.getInstance().getUser().getName();
      // H2: 与本房间上次已应用策略比对,仅未应用过的玩家需要重新执行 op/deop。
      // 策略变化(用户改了 hostOp/guestOp 开关)时由调用方清空 opPolicyAppliedPlayers
      // 触发全量重应用;此处仅决定是否跳过每个玩家。
      String currentRoomCode = this.currentRoom.get() != null && this.currentRoom.get() != PENDING
         ? this.currentRoom.get().roomInfo.getCode() : "";
      boolean policyUnchanged = currentRoomCode.equals(this.opPolicyAppliedRoomCode)
         && hostOp == this.opPolicyAppliedHostOp
         && guestOp == this.opPolicyAppliedGuestOp;
      server.execute(() -> {
         try {
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
               String name = player.getName().getString();
               boolean isHost;
               if (!bootstrapSnapshot.isEmpty()) {
                  isHost = bootstrapSnapshot.contains(player.getUUID());
               } else {
                  // 回退：快照尚未捕获（极早期）时维持旧行为，保证功能不回归
                  isHost = name.equals(hostName);
               }

               // H2: 策略未变且该玩家已应用过 -> 跳过,保留房主手动 /op /deop 调整
               if (policyUnchanged && this.opPolicyAppliedPlayers.contains(name)) {
                  continue;
               }

               boolean want = isHost ? hostOp : guestOp;
               String cmd = want ? "op " + name : "deop " + name;
               server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), cmd);
               VoxLinkMod.LOGGER.info("[RoomManager] {}{}: {}", new Object[]{isHost ? "Host" : "Visitor", want ? "OP" : "DEOP", name});
               this.opPolicyAppliedPlayers.add(name);
            }
            // 记录本次应用的策略快照,供下次比对
            this.opPolicyAppliedRoomCode = currentRoomCode;
            this.opPolicyAppliedHostOp = hostOp;
            this.opPolicyAppliedGuestOp = guestOp;
         } catch (Exception e) {
            VoxLinkMod.LOGGER.warn("[RoomManager] OP policy apply failed: {}", e.getMessage());
         }
      });
   }

   private void applyGuestOpPolicy(RoomManager.RoomState st, Minecraft mc) {
      try {
         IntegratedServer server = mc.getSingleplayerServer();
         if (server == null) {
            return;
         }

         this.applyOpPolicy(server, st.roomInfo.isHostOp(), st.roomInfo.isGuestOp());
      } catch (Exception e) {
         VoxLinkMod.LOGGER.warn("[RoomManager] guest OP handle failed: {}", e.getMessage());
      }
   }

   private void handleDisconnect(String from, JsonObject data) {
      VoxLinkMod.LOGGER.info("Peer disconnected: {}", from);
      icu.wuhui.voxlink.ui.UiLogBus.push(2, "voxlink.logui.peer_left");
      // 仅当断线者恰是本端 TURN 对端才清理；多房客时其他房客断线不能杀掉存活的 TURN 会话
      if (this.connectionManager.isTurnPeer(from)) {
         this.connectionManager.cleanupTurnQuietly();
      }
      RoomManager.RoomState state = this.currentRoom.get();
      if (state != null && state != PENDING && state.roomInfo.isHost() && from != null) {
         // 对端取消不停手修复：打洞进行中收到disconnect立即中止本轮打洞/持续重试并作废其排队join_request
         this.connectionManager.abortPunchOnPeerDisconnect(from);
         this.connectionManager.clearHostPunchingState();
         ReliableUdpTransport transport = this.connectionManager.removeUdpTransport(from);
         if (transport != null) {
            try {
               transport.close();
            } catch (Exception var7) {
            }
         }
      }

      if (state != null && state != PENDING && !state.roomInfo.isHost() && from != null && ("host".equals(from) || from.startsWith("host_"))) {
         try {
            TerracottaManager.shutdown();
         } catch (Exception ex) {
            VoxLinkMod.LOGGER.debug("handleDisconnect terracotta shutdown: {}", ex.getMessage());
         }

         this.handleRoomLost("HOST_DISCONNECTED");
      }
   }

   private void handleHostClosing(String from, JsonObject data) {
      VoxLinkMod.LOGGER.info("Host is closing room");
      this.handleRoomLost("HOST_CLOSED");
   }

   private void handleRoomEvicted(String from, JsonObject data) {
      VoxLinkMod.LOGGER.warn("Kicked by server");
      this.notifyRoomEvicted();
   }

   private void notifyRoomEvicted() {
      Minecraft mc = Minecraft.getInstance();
      if (mc != null) {
         mc.execute(() -> {
            if (mc.player != null) {
               PlayerChat.send(mc.player, Component.translatable("voxlink.chat.evicted_notice"));
            }
         });
      }
   }

   private void warnPortBlockedCombined(Boolean ipv4Ok, Boolean ipv6Ok, String ipv4, String ipv6) {
      boolean v4Blocked = ipv4Ok != null && !ipv4Ok;
      boolean v6Blocked = ipv6Ok != null && !ipv6Ok;
      if (v4Blocked || v6Blocked) {
         Minecraft mc = Minecraft.getInstance();
         if (mc != null) {
            mc.execute(() -> {
               if (mc.player != null) {
                  MutableComponent prefix = Component.translatable("voxlink.chat.error_prefix").withStyle(ChatFormatting.RED);
                  MutableComponent msg;
                  if (v4Blocked && v6Blocked) {
                     msg = Component.translatable("voxlink.chat.both_unreachable");
                  } else if (v4Blocked) {
                     msg = Component.translatable("voxlink.chat.ipv4_unreachable");
                  } else {
                     msg = Component.translatable("voxlink.chat.ipv6_unreachable");
                  }

                  PlayerChat.send(mc.player, prefix.append(msg));
               }
            });
         }
      }
   }

   private record CreateRoomResult(RoomManager.NatResult natResult, SignalingClient.ApiResponse apiResponse, String hostIp, String hostIpv6) {
   }

   private record NatResult(String nat, int port, int geyserPort) {
   }

   static class RoomState {
      final RoomInfo roomInfo;

      RoomState(RoomInfo roomInfo) {
         this.roomInfo = roomInfo;
      }
   }

   static class TransientException extends RuntimeException {
      /** 服务端 Retry-After 秒数；0=未提供。限流窗口是分钟级，按固定短退避重试只会再撞同一堵墙。 */
      final int retryAfterSec;

      TransientException(String message) {
         this(message, 0);
      }

      TransientException(String message, int retryAfterSec) {
         super(message);
         this.retryAfterSec = retryAfterSec;
      }
   }
}