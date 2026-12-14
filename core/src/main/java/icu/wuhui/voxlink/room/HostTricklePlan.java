package icu.wuhui.voxlink.room;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 房主分批下发判据（纯函数），生产与测试共用。
 */
public final class HostTricklePlan {
   public static final String CAP = "hostTrickleV1";
   public static final String FIELD_CAPS = "caps";
   public static final String FIELD_MORE = "more";
   public static final long BASE_BATCH_MS = 800L;
   public static final long BASE_POLL_STEP_MS = 25L;
   public static final long TRICKLE_MAX_WAIT_MS = 8000L;

   private HostTricklePlan() {
   }

   /** caps 逗号列表是否含新能力。 */
   public static boolean supports(String caps) {
      if (caps == null || caps.isEmpty()) {
         return false;
      }
      for (String s : caps.split(",")) {
         if (CAP.equals(s.trim())) {
            return true;
         }
      }
      return false;
   }

   /** 首批: 就绪即可发, 最迟 800ms(预留一个轮询步长)。 */
   public static boolean baseReady(int readyCount, long startMs, long nowMs) {
      return readyCount > 0 && (readyCount >= 2 || nowMs - startMs >= BASE_BATCH_MS - BASE_POLL_STEP_MS);
   }

   /** 增量: 只给没发过的端口。 */
   public static List<Integer> delta(List<Integer> all, Set<Integer> sent) {
      Set<Integer> out = new LinkedHashSet<>();
      if (all != null) {
         for (Integer p : all) {
            if (p != null && p > 0 && (sent == null || !sent.contains(p))) {
               out.add(p);
            }
         }
      }
      return new ArrayList<>(out);
   }

   /** 并集: 老端口在前, 新端口追加, 幂等。 */
   public static List<Integer> merge(List<Integer> existing, List<Integer> incoming) {
      LinkedHashSet<Integer> out = new LinkedHashSet<>();
      if (existing != null) {
         for (Integer p : existing) {
            if (p != null && p > 0) {
               out.add(p);
            }
         }
      }
      if (incoming != null) {
         for (Integer p : incoming) {
            if (p != null && p > 0) {
               out.add(p);
            }
         }
      }
      return new ArrayList<>(out);
   }

   /**
    * 打洞优先级序: 本批新端口在前, 其余按并集顺序补齐。
    * 新映射才是当前有效端口; 只按"老端口在前"排会一直打已失效的旧端口。
    */
   public static List<Integer> punchOrder(List<Integer> union, List<Integer> incoming) {
      LinkedHashSet<Integer> out = new LinkedHashSet<>();
      if (incoming != null) {
         for (Integer p : incoming) {
            if (p != null && p > 0) {
               out.add(p);
            }
         }
      }
      if (union != null) {
         for (Integer p : union) {
            if (p != null && p > 0) {
               out.add(p);
            }
         }
      }
      return new ArrayList<>(out);
   }

   /** 真正新增的端口(未建过打洞器)。 */
   public static List<Integer> newPorts(List<Integer> existing, List<Integer> incoming) {
      Set<Integer> out = new LinkedHashSet<>();
      if (incoming != null) {
         for (Integer p : incoming) {
            if (p != null && p > 0 && (existing == null || !existing.contains(p))) {
               out.add(p);
            }
         }
      }
      return new ArrayList<>(out);
   }

   /** 多端口打洞器上限: 新流程放宽到 12。 */
   public static int extraCap(int portCount, boolean sameCgnat, boolean trickle) {
      if (trickle) {
         return Math.min(portCount, 12);
      }
      return Math.min(portCount, sameCgnat ? 12 : 6);
   }

   /** COVERAGE 起算时刻: 收尾批优先, 否则首批+8000。 */
   public static long coverageStartMs(boolean finalBatch, long nowMs, long firstBatchMs) {
      if (finalBatch) {
         return nowMs;
      }
      return firstBatchMs > 0L && nowMs - firstBatchMs >= TRICKLE_MAX_WAIT_MS ? firstBatchMs + TRICKLE_MAX_WAIT_MS : 0L;
   }
}
