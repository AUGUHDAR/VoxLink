package icu.wuhui.voxlink.room;

/**
 * 智能触发 v2 判据（纯函数）。
 *
 * 三条路径，优先级从高到低：
 * 1. SAME_IP   同公网 IP 且回环自探测失败（本端 NAT 不返回自己的映射包）→ 立即切；
 *              能回环说明本侧可通，按通用规则继续等
 * 2. DEAD_NAT  双方对称 NAT → 不等计时
 * 3. COVERAGE  四项同时成立：对端确认在打 / 从未收到对端包 / 首轮完整扫描已打完 + 观察期
 *
 * 探测有歧义一律当"打得通"（宁可多等，不误切）。
 */
public final class RelayTriggerV2 {
   public static final String SAME_IP_UNREACHABLE = "SAME_IP_UNREACHABLE";
   public static final String DEAD_NAT_COMBO = "DEAD_NAT_COMBO";
   public static final String COVERAGE = "COVERAGE";

   /** 首轮完整扫描结束后的观察期；所有者尚未确认，先作常量。 */
   public static final long COVERAGE_OBSERVE_MS = 5000L;
   /** 起点下限：任何路径都不得在打洞开始 1.5s 内触发。 */
   public static final long MIN_PUNCH_MS = 1500L;

   private RelayTriggerV2() {
   }

   /** 判据输入；全部来自会话内单调时钟。 */
   public static final class Evidence {
      public final long punchMs;
      /** 同公网 IP 且回环探测确认打不通；歧义时调用方必须传 false。 */
      public final boolean sameIpUnreachable;
      public final boolean deadNatCombo;
      /** 对端已确认在打洞（收到 punch_info / holepunch_mapped 或对端声明）。 */
      public final boolean peerConfirmedPunching;
      /** 本会话是否收到过对端任何 UDP 包。 */
      public final boolean recvEver;
      /** 首轮完整扫描是否已打完。 */
      public final boolean firstSweepDone;
      /** 首轮扫描完成时刻（单调钟）；0=未知。 */
      public final long firstSweepDoneMs;
      public final long nowMs;

      public Evidence(long punchMs, boolean sameIpUnreachable, boolean deadNatCombo,
                      boolean peerConfirmedPunching, boolean recvEver,
                      boolean firstSweepDone, long firstSweepDoneMs, long nowMs) {
         this.punchMs = punchMs;
         this.sameIpUnreachable = sameIpUnreachable;
         this.deadNatCombo = deadNatCombo;
         this.peerConfirmedPunching = peerConfirmedPunching;
         this.recvEver = recvEver;
         this.firstSweepDone = firstSweepDone;
         this.firstSweepDoneMs = firstSweepDoneMs;
         this.nowMs = nowMs;
      }
   }

   /** 返回触发原因；null 表示继续打洞。 */
   public static String decide(Evidence e) {
      if (e == null || e.punchMs < MIN_PUNCH_MS) {
         return null;
      }
      if (e.sameIpUnreachable) {
         return SAME_IP_UNREACHABLE;
      }
      if (e.deadNatCombo) {
         return DEAD_NAT_COMBO;
      }
      if (!e.peerConfirmedPunching || e.recvEver || !e.firstSweepDone) {
         return null;
      }
      if (e.firstSweepDoneMs <= 0L) {
         return null;
      }
      if (e.nowMs - e.firstSweepDoneMs < COVERAGE_OBSERVE_MS) {
         return null;
      }
      return COVERAGE;
   }
}