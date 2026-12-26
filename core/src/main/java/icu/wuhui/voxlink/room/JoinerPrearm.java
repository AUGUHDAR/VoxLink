package icu.wuhui.voxlink.room;

import java.util.List;
import java.util.concurrent.CompletableFuture;

import icu.wuhui.voxlink.VoxLinkMod;
import icu.wuhui.voxlink.network.StunProbe;
import icu.wuhui.voxlink.network.UdpHolePuncher;

/**
 * 房客点击加入即预布防：在等 holepunch_offer 的信令往返期间，
 * 先把反打 socket 建好并采到映射，offer 一到就能直接打。
 * 与房主侧 HostPortPrecollect 对称。
 */
public final class JoinerPrearm {
   /** 预布防结果的有效期：超过则视为过期，现场重做。 */
   static final long TTL_MS = 25_000L;

   private JoinerPrearm() {
   }

   static void start(ConnectionManager cm) {
      stop(cm);
      final int gen = cm.joinerPrearmGen.incrementAndGet();
      final long t0 = MonotonicClock.nowMs();
      // 阻塞 STUN 不得占用单线程调度器
      CompletableFuture.runAsync(() -> {
         try {
            UdpHolePuncher p = new UdpHolePuncher();
            cm.applyPunchTemplate(p);
            try {
               p.createSocket();
            } catch (Exception e) {
               return;
            }
            List<String> quad = cm.stunUrlsProbedFirst();
            if (quad == null || quad.size() < 4) {
               p.close();
               return;
            }
            StunProbe.PublicMappedAddress[] res = StunProbe.discoverMappedAddressQuad(
               p.getSocket(), quad.get(0), quad.get(1), quad.get(2), quad.get(3));
            if (res == null || (res[0] == null && res[1] == null && res[2] == null && res[3] == null)) {
               p.close();
               return;
            }
            if (gen != cm.joinerPrearmGen.get()) {
               p.close();
               return;
            }
            cm.joinerPrearmedPuncher = p;
            cm.joinerPrearmedQuad = res;
            cm.joinerPrearmedAtMs = t0;
            VoxLinkMod.LOGGER.info("[JoinerPrearm] socket ready in {}ms, mapped={}",
               MonotonicClock.elapsedMs(t0), res[0] != null ? res[0].port() : -1);
         } catch (Exception e) {
            VoxLinkMod.LOGGER.debug("[JoinerPrearm] failed: {}", e.getMessage());
         }
      });
   }

   static void stop(ConnectionManager cm) {
      cm.joinerPrearmGen.incrementAndGet();
      UdpHolePuncher p = cm.joinerPrearmedPuncher;
      cm.joinerPrearmedPuncher = null;
      cm.joinerPrearmedQuad = null;
      cm.joinerPrearmedAtMs = 0L;
      if (p != null) {
         try { p.close(); } catch (Exception e) { }
      }
   }

   /** 取出结果：socket 与已采映射必须成对取出，否则复用会丢。 */
   static final class Prearmed {
      final UdpHolePuncher puncher;
      final StunProbe.PublicMappedAddress[] quad;

      Prearmed(UdpHolePuncher puncher, StunProbe.PublicMappedAddress[] quad) {
         this.puncher = puncher;
         this.quad = quad;
      }
   }

   /** 取出可用预布防；过期/不完整则丢弃并返回 null。 */
   static Prearmed take(ConnectionManager cm) {
      UdpHolePuncher p = cm.joinerPrearmedPuncher;
      StunProbe.PublicMappedAddress[] q = cm.joinerPrearmedQuad;
      long at = cm.joinerPrearmedAtMs;
      cm.joinerPrearmedPuncher = null;
      cm.joinerPrearmedQuad = null;
      cm.joinerPrearmedAtMs = 0L;
      if (p == null) {
         return null;
      }
      if (at <= 0L || MonotonicClock.elapsedMs(at) > TTL_MS || p.getSocket() == null || p.getSocket().isClosed()) {
         try { p.close(); } catch (Exception e) { }
         return null;
      }
      return new Prearmed(p, q);
   }
}