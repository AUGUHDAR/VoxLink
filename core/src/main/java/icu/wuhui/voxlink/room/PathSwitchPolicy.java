package icu.wuhui.voxlink.room;

/** 平滑切换判据纯函数，生产与测试共用。 */
public final class PathSwitchPolicy {
   public static final int PROMOTE_STREAK = 6;
   public static final int FAST_STREAK = 3;
   public static final int MAX_ROLLBACK = 2;
   public static final long ALIVE_WINDOW_MS = 2000L;
   public static final long STANDBY_MS = 20_000L;
   public static final long STANDBY_DEAD_MS = 3_000L;
   public static final long STANDBY_GRACE_MS = 10_000L;
   public static final long SEND_WINDOW_MS = 5_000L;

   public static final int ACT_NONE = 0;
   public static final int ACT_ROLLBACK = 1;
   public static final int ACT_RELEASE = 2;

   private PathSwitchPolicy() {
   }

   /** 近2秒内有证据才算活。 */
   public static boolean alive(long evidenceMs, long now) {
      return evidenceMs > 0L && now - evidenceMs < ALIVE_WINDOW_MS;
   }

   public static int nextStreak(int prev, long evidenceMs, long now) {
      return alive(evidenceMs, now) ? prev + 1 : 0;
   }

   /** 数据快通道: 对端已在此路发数据。 */
   public static int nextDataStreak(int prev, long dataRxMs, long now) {
      return alive(dataRxMs, now) ? prev + 1 : 0;
   }

   /** 回退后是否还允许再升级。 */
   public static boolean canRetrySwitch(int rollbacks) {
      return rollbacks < MAX_ROLLBACK;
   }

   /** 热备动作: 1回退 2释放 0观察。 */
   public static int standbyAction(long promoteMs, long now, long primaryLastRxMs, long primaryLastDataRxMs,
                                   long primaryLastProbeRxMs, long lastSendMs, long oldDataRxMs) {
      long silent = primaryLastRxMs == 0L ? now - promoteMs : now - primaryLastRxMs;
      boolean sending = lastSendMs > 0L && now - lastSendMs < SEND_WINDOW_MS;
      boolean probeOnly = primaryLastProbeRxMs > 0L && now - primaryLastProbeRxMs < STANDBY_DEAD_MS;
      if (silent >= STANDBY_DEAD_MS && sending && !probeOnly) {
         return ACT_ROLLBACK;
      }
      if (now - promoteMs > STANDBY_GRACE_MS && oldDataRxMs > promoteMs + STANDBY_GRACE_MS) {
         return ACT_ROLLBACK;
      }
      if (now - promoteMs >= STANDBY_MS) {
         // 健活口径含 keepalive/探活应答: 只有"近期任何帧都没收到"才算不健康,
         // 否则纯空闲链路(仅保活帧)会被误判回退, TURN 永远释放不掉
         boolean healthy = alive(primaryLastRxMs, now) || alive(primaryLastDataRxMs, now);
         return healthy ? ACT_RELEASE : ACT_ROLLBACK;
      }
      return ACT_NONE;
   }
}
