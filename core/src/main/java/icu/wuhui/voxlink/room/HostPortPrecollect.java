package icu.wuhui.voxlink.room;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;

import icu.wuhui.voxlink.VoxLinkMod;
import icu.wuhui.voxlink.network.StunProbe;
import icu.wuhui.voxlink.network.UdpHolePuncher;

/**
 * 房主开房即预收集映射端口并保活。
 * 房客到达后可直接复用这些 socket（映射已被保活，首包不必等 STUN）。
 */
public final class HostPortPrecollect {
   /** socket 数：与前台多 socket 起始规模一致。 */
   static final int PRECOLLECT_SOCKETS = 3;
   /** 保活间隔：远小于常见 NAT 映射老化（30~120s）。 */
   static final long KEEPALIVE_MS = 10_000L;

   private HostPortPrecollect() {
   }

   static void start(ConnectionManager cm, RoomManager.RoomState state) {
      stop(cm);
      List<String> stunUrls = cm.stunUrlsProbedFirst();
      if (stunUrls == null || stunUrls.isEmpty()) {
         return;
      }
      cm.precollectState = state;
      for (int i = 0; i < PRECOLLECT_SOCKETS; i++) {
         UdpHolePuncher p = new UdpHolePuncher();
         cm.applyPunchTemplate(p);
         try {
            p.createSocket(state.roomInfo.getHostPort() > 0 && i == 0 ? state.roomInfo.getHostPort() : 0);
         } catch (Exception e) {
            try {
               p.createSocket();
            } catch (Exception e2) {
               continue;
            }
         }
         cm.precollectPunchers.put("pre_" + i, p);
      }
      if (cm.precollectPunchers.isEmpty()) {
         return;
      }
      cm.precollectTask = cm.scheduler.scheduleAtFixedRate(() -> tick(cm), 0L, KEEPALIVE_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
      VoxLinkMod.LOGGER.info("[HostPrecollect] started with {} sockets", cm.precollectPunchers.size());
   }

   static void stop(ConnectionManager cm) {
      java.util.concurrent.ScheduledFuture<?> f = cm.precollectTask;
      if (f != null) {
         f.cancel(false);
         cm.precollectTask = null;
      }
      for (Map.Entry<String, UdpHolePuncher> e : new ArrayList<>(cm.precollectPunchers.entrySet())) {
         UdpHolePuncher p = cm.precollectPunchers.remove(e.getKey());
         if (p != null) {
            try { p.close(); } catch (Exception ex) { }
         }
      }
      cm.precollectState = null;
      cm.precollectedMappedPorts.clear();
   }

   private static void tick(ConnectionManager cm) {
      try {
         RoomManager.RoomState state = cm.precollectState;
         if (state == null || cm.roomManager.currentRoom.get() != state) {
            stop(cm);
            return;
         }
         if (cm.connectionWon.get() && !cm.isTurnActive()) {
            // 已直连: 预收集已完成使命
            stop(cm);
            return;
         }
         if (!cm.precollectSampleBusy.compareAndSet(false, true)) {
            return;
         }
         // 阻塞 STUN 不得占用单线程调度器
         CompletableFuture.runAsync(() -> {
            try {
               sampleOnce(cm, state);
            } catch (Exception e) {
               VoxLinkMod.LOGGER.debug("[HostPrecollect] tick error: {}", e.getMessage());
            } finally {
               cm.precollectSampleBusy.set(false);
            }
         });
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("[HostPrecollect] tick error: {}", e.getMessage());
      }
   }

   private static void sampleOnce(ConnectionManager cm, RoomManager.RoomState state) {
      List<String> stunUrls = cm.stunUrlsProbedFirst();
      if (stunUrls == null || stunUrls.size() < 2) {
         return;
      }
      Map<String, Integer> fresh = new HashMap<>();
      for (Map.Entry<String, UdpHolePuncher> e : new ArrayList<>(cm.precollectPunchers.entrySet())) {
         if (cm.precollectState != state) {
            return;
         }
         UdpHolePuncher p = e.getValue();
         if (p == null || p.getSocket() == null || p.getSocket().isClosed()) {
            continue;
         }
         StunProbe.PublicMappedAddress[] dual = StunProbe.discoverMappedAddressDual(
            p.getSocket(), stunUrls.get(0), stunUrls.get(1));
         StunProbe.PublicMappedAddress chosen = UdpPunchEngine.pickFamilyConsistent(dual, null);
         if (chosen != null) {
            fresh.put(e.getKey(), chosen.port());
         }
      }
      if (cm.precollectState != state || cm.roomManager.currentRoom.get() != state) {
         return;
      }
      for (Map.Entry<String, Integer> e : fresh.entrySet()) {
         if (cm.precollectPunchers.containsKey(e.getKey()) && e.getValue() != null && e.getValue() > 0) {
            cm.precollectedMappedPorts.put(e.getKey(), e.getValue());
         }
      }
      if (!cm.precollectedMappedPorts.isEmpty() && state.roomInfo.getMyMappedPort() <= 0) {
         state.roomInfo.setMyMappedPort(cm.precollectedMappedPorts.values().iterator().next());
      }
   }

   /** 房主打洞组可直接复用的 socket（已采到映射、已保活）。 */
   static UdpHolePuncher takePrecollectedSocket(ConnectionManager cm) {
      for (String k : new ArrayList<>(cm.precollectPunchers.keySet())) {
         UdpHolePuncher p = cm.precollectPunchers.get(k);
         if (p != null && p.getSocket() != null && !p.getSocket().isClosed()) {
            // 必须从保活池摘除: 否则保活任务会在同一 socket 上抢收 STUN 回包
            cm.precollectPunchers.remove(k);
            cm.precollectedMappedPorts.remove(k);
            VoxLinkMod.LOGGER.info("[HostPrecollect] socket handed to punch group (localPort={})", p.getSocket().getLocalPort());
            return p;
         }
      }
      return null;
   }

   /** 取预收集 socket 并登记为主打洞 socket。 */
   static UdpHolePuncher leaseHostPuncher(ConnectionManager cm) {
      UdpHolePuncher p = takePrecollectedSocket(cm);
      if (p != null) {
         cm.activeHolePunchers.put("host", p);
      }
      return p;
   }

   /** 房客到达时把预收集的端口并入前台目标集。 */
   static void mergeIntoLastMappedPorts(ConnectionManager cm) {
      if (cm.precollectedMappedPorts.isEmpty()) {
         return;
      }
      List<Integer> ports = cm.lastHostMappedPorts;
      if (ports == null) {
         ports = new ArrayList<>();
         cm.lastHostMappedPorts = ports;
      }
      for (Integer p : cm.precollectedMappedPorts.values()) {
         if (p != null && p > 0 && !ports.contains(p)) {
            ports.add(p);
         }
      }
   }
}