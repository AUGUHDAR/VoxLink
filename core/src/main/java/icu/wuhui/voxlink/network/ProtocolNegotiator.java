package icu.wuhui.voxlink.network;

import icu.wuhui.voxlink.room.RoomInfo;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.Set;

public final class ProtocolNegotiator {
   public static final int PROTOCOL_VERSION_LEGACY = 0;
   public static final int PROTOCOL_VERSION_7 = 7;
   public static final String CAP_RELAY = "relay";
   public static final String CAP_ICE_RESTART = "ice_restart";
   public static final String CAP_CONTINUOUS_RETRY = "continuous_retry";
   /**
    * P0/P1 安全修复新增能力：UDP 打洞控制报文与可靠 UDP 数据面帧附带
    * HMAC-SHA256 截断 MAC（密钥由房间令牌派生）。仅在双方都广播该能力时启用；
    * 任一端为旧版本时线上字节格式与历史版本完全一致。
    */
   public static final String CAP_PUNCH_AUTH_V1 = "punchAuthV1";
   /** P2P overlay 链路握手/中继报文来源认证能力（同样双方协商启用）。 */
   public static final String CAP_OVERLAY_AUTH_V1 = "overlayAuthV1";
   /** ModSync v1：房主支持在创建房间后发布"必装 Mod 清单"，房客打洞前拉取。 */
   public static final String CAP_MOD_SYNC_V1 = "modSyncV1";
   /**
    * 标准 TURN v1（RFC 5766）：双方均声明时 TURN 中继走节点 :3478 标准协议
    * （各自 Allocate + 信令交换 relay 地址 + ChannelBind/ChannelData）；
    * 任一端旧版自动回落自定义协议 v1（:37000 BIND/DATA），线上字节格式互不影响。
    */
   public static final String CAP_STD_TURN_V1 = "stdTurnV1";
   /**
    * 玩家中继 v2 数据面（relayMuxV1）：候选者↔host 传输启用 mux 子通道承载被中继会话，
    * 根治 1.0.x 起两条 MC 会话串流进同一条字节流的架构病。
    * 仅当候选者与 host 双方都声明该能力时，候选者侧传输才在建立时进入 mux 模式；
    * 任一端旧版时线上字节格式与历史版本完全一致，且不通过该候选者做玩家中继。
    */
   public static final String CAP_RELAY_MUX_V1 = "relayMuxV1";
   /**
    * 常驻桥（residentBridgeV1）：房主侧一条载具跨多条 MC 会话常驻——会话结束只关本地 MC 连接，
    * 以 mux chan0 的 1 字节 EOF 当"本次会话结束"边界，载具留给下一条连接（列表 ping 结束不再把腿用掉）。
    * 双方声明时 TURN 承载也开 mux（turn_alloc 里带 residentBridge=true 声明）；房客据此在会话结束后
    * 不再重建承载。任一端旧版不声明 → TURN 不开 mux、房主桥一会话一腿，线上字节与历史版本一致。
    */
   public static final String CAP_RESIDENT_BRIDGE_V1 = "residentBridgeV1";
   /** 房主分批下发 holepunch_mapped。 */
   public static final String CAP_HOST_TRICKLE_V1 = "hostTrickleV1";
   public static final Set<String> CURRENT_CAPABILITIES = Collections.unmodifiableSet(new HashSet<>(Arrays.asList("relay", "ice_restart", "continuous_retry", CAP_PUNCH_AUTH_V1, CAP_OVERLAY_AUTH_V1, CAP_MOD_SYNC_V1, CAP_STD_TURN_V1, CAP_RELAY_MUX_V1, CAP_RESIDENT_BRIDGE_V1, CAP_HOST_TRICKLE_V1)));

   private ProtocolNegotiator() {
   }

   public static boolean isLegacyPeer(RoomInfo.PeerInfo peer) {
      return peer == null ? true : peer.protocolVersion == 0 || peer.capabilities == null || peer.capabilities.isEmpty();
   }

   public static boolean supportsRelay(RoomInfo.PeerInfo peer) {
      return peer == null ? false : peer.capabilities != null && peer.capabilities.contains("relay");
   }

   public static boolean supportsIceRestart(RoomInfo.PeerInfo peer) {
      return peer == null ? false : peer.capabilities != null && peer.capabilities.contains("ice_restart");
   }

   public static boolean supportsContinuousRetry(RoomInfo.PeerInfo peer) {
      return peer == null ? false : peer.capabilities != null && peer.capabilities.contains("continuous_retry");
   }

   /** 对端是否声明 punchAuthV1（决定本端是否可进入打洞/数据面 MAC 认证模式的一半条件）。 */
   public static boolean supportsPunchAuth(RoomInfo.PeerInfo peer) {
      return peer != null && peer.capabilities != null && peer.capabilities.contains(CAP_PUNCH_AUTH_V1);
   }

   /** 房主侧能力是否声明 punchAuthV1（加入方视角）。 */
   public static boolean hostSupportsPunchAuth(RoomInfo room) {
      return room != null && !room.isHostLegacy() && room.getHostCapabilities().contains(CAP_PUNCH_AUTH_V1);
   }

   /** 房主侧能力是否声明 stdTurnV1（加入方视角，决定 TURN 走标准协议还是自定义协议）。 */
   public static boolean hostSupportsStdTurn(RoomInfo room) {
      return room != null && !room.isHostLegacy() && room.getHostCapabilities().contains(CAP_STD_TURN_V1);
   }

   /** 对端是否声明 overlayAuthV1。 */
   public static boolean supportsOverlayAuth(RoomInfo.PeerInfo peer) {
      return peer != null && peer.capabilities != null && peer.capabilities.contains(CAP_OVERLAY_AUTH_V1);
   }

   /** 对端是否声明 relayMuxV1（玩家中继 v2 数据面，候选者筛选条件）。 */
   public static boolean supportsRelayMux(RoomInfo.PeerInfo peer) {
      return peer != null && peer.capabilities != null && peer.capabilities.contains(CAP_RELAY_MUX_V1);
   }

   /** 房主侧能力是否声明 relayMuxV1（加入方视角：本端 joiner 传输是否可进 mux 模式）。 */
   public static boolean hostSupportsRelayMux(RoomInfo room) {
      return room != null && !room.isHostLegacy() && room.getHostCapabilities().contains(CAP_RELAY_MUX_V1);
   }

   /** 房主侧能力是否声明 residentBridgeV1（加入方视角：常驻桥 + TURN 承载可进 mux）。 */
   public static boolean hostSupportsResidentBridge(RoomInfo room) {
      return room != null && !room.isHostLegacy() && room.getHostCapabilities().contains(CAP_RESIDENT_BRIDGE_V1);
   }

   /** 本端自身能力表是否含指定能力（新构建恒真，保留入口以便未来按配置降级）。 */
   public static boolean selfSupports(String capability) {
      return capability != null && CURRENT_CAPABILITIES.contains(capability);
   }

   public static String describe(RoomInfo.PeerInfo peer) {
      if (peer == null) {
         return "null";
      } else {
         return isLegacyPeer(peer) ? "legacy(v0)" : "v" + peer.protocolVersion + "+" + peer.capabilities;
      }
   }
}
