package icu.wuhui.voxlink.room;

/**
 * 黄金打洞计划（纯函数）：连上中继后继续用前台同一套打洞系统。
 * 0~3 分钟：黄金强打（与前台同级：多 socket、端口预测、逐级扫描）。
 * 3~6 分钟：玩家中继阶段（前台打洞照常，同时找玩家中继兜底）。
 * 6 分钟后全停。
 */
public final class GoldenPunchPlan {
   public static final int PHASE_STOP = 0;
   public static final int PHASE_STRONG = 1;
   public static final int PHASE_PLAYER_RELAY = 2;

   /** 黄金强打结束点。 */
   public static final long STRONG_UNTIL_MS = 180_000L;
   /** 总窗口结束点（玩家中继阶段终点）。 */
   public static final long STOP_AT_MS = 360_000L;
   /** 玩家中继阶段的探测节流。 */
   public static final long PLAYER_RELAY_PROBE_MS = 30_000L;

   private GoldenPunchPlan() {
   }

   /** 阶段判定：强打 / 玩家中继 / 停止。 */
   public static int phase(long elapsedMs) {
      if (elapsedMs < 0L) {
         return PHASE_STRONG;
      }
      if (elapsedMs < STRONG_UNTIL_MS) {
         return PHASE_STRONG;
      }
      if (elapsedMs < STOP_AT_MS) {
         return PHASE_PLAYER_RELAY;
      }
      return PHASE_STOP;
   }

   /** 是否已到总窗口终点。 */
   public static boolean stopped(long elapsedMs) {
      return phase(elapsedMs) == PHASE_STOP;
   }

   /** 玩家中继阶段才主动找玩家中继。 */
   public static boolean wantPlayerRelay(long elapsedMs) {
      return phase(elapsedMs) == PHASE_PLAYER_RELAY;
   }

   /** 强打阶段不降频；玩家中继阶段前台打洞保持前台节奏（不弱化）。 */
   public static long intervalMs(long elapsedMs) {
      return phase(elapsedMs) == PHASE_STOP ? 0L : 1L;
   }
}