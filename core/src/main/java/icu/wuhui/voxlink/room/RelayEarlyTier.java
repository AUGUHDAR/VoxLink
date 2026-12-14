package icu.wuhui.voxlink.room;

/** 早触发纯函数判定，可独立单测。 */
public final class RelayEarlyTier {
   public static final String IMMEDIATE = "IMMEDIATE";
   public static final String COVERAGE = "COVERAGE";
   public static final long RELAY_EARLY_MIN_PUNCH_MS = 1500L;
   public static final long RELAY_COVERAGE_WAIT_MS = 3000L;
   public static final long RELAY_COVERAGE_FALLBACK_MS = 6000L;
   public static final long RELAY_TRICKLE_MAX_WAIT_MS = HostTricklePlan.TRICKLE_MAX_WAIT_MS;
   public static final int RELAY_COVERAGE_MIN_SENT = 64;

   private RelayEarlyTier() {
   }

   /** 证据与计时快照。 */
   public static final class Evidence {
      public final long nowMs;
      public final long punchMs;
      public final long hostPunchingSinceMs;
      public final long trickleFirstMs;
      public final long punchInfoSentMs;
      public final long punchSent;
      public final int stunReachable;
      public final int stunAttempted;
      public final boolean samePublicIp;
      public final boolean deadNatCombo;
      public final boolean recvEver;

      public Evidence(long nowMs, long punchMs, long hostPunchingSinceMs, long trickleFirstMs, long punchInfoSentMs, long punchSent,
                      int stunReachable, int stunAttempted, boolean samePublicIp,
                      boolean deadNatCombo, boolean recvEver) {
         this.nowMs = nowMs;
         this.punchMs = punchMs;
         this.hostPunchingSinceMs = hostPunchingSinceMs;
         this.trickleFirstMs = trickleFirstMs;
         this.punchInfoSentMs = punchInfoSentMs;
         this.punchSent = punchSent;
         this.stunReachable = stunReachable;
         this.stunAttempted = stunAttempted;
         this.samePublicIp = samePublicIp;
         this.deadNatCombo = deadNatCombo;
         this.recvEver = recvEver;
      }

      public boolean udpBlocked() {
         return stunAttempted > 0 && stunReachable == 0;
      }
   }

   /** 返回 IMMEDIATE / COVERAGE / null；IMMEDIATE 优先。 */
   public static String decide(Evidence e) {
      if (e == null) {
         return null;
      }
      if (e.punchMs >= RELAY_EARLY_MIN_PUNCH_MS && (e.samePublicIp || e.deadNatCombo)) {
         return IMMEDIATE;
      }
      long since = e.hostPunchingSinceMs;
      long wait = RELAY_COVERAGE_WAIT_MS;
      if (since <= 0L && e.punchInfoSentMs > 0L) {
         since = e.punchInfoSentMs;
         wait = RELAY_COVERAGE_FALLBACK_MS;
      }
      if (since <= 0L && e.trickleFirstMs > 0L) {
         // 收尾批优先, 否则首批+8000: 与 HostTricklePlan.coverageStartMs 同一口径
         long start = HostTricklePlan.coverageStartMs(false, e.nowMs, e.trickleFirstMs);
         if (start > 0L) {
            since = start;
            wait = 0L;
         }
      }
      // 会话内下限兜底: 起点字段若被上一会话污染, 也不得在首个 tick 立即触发
      if (e.punchMs < RELAY_EARLY_MIN_PUNCH_MS) {
         return null;
      }
      if (since > 0L
         && e.nowMs - since >= wait
         && !e.recvEver
         && (e.udpBlocked() || e.punchSent >= RELAY_COVERAGE_MIN_SENT)) {
         return COVERAGE;
      }
      return null;
   }
}
