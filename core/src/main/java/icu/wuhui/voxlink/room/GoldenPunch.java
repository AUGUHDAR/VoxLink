package icu.wuhui.voxlink.room;

import java.util.concurrent.TimeUnit;

import icu.wuhui.voxlink.VoxLinkMod;

/**
 * 黄金打洞：中继连上后不停止前台打洞系统，只按时间窗换目标。
 * 与前台共用 PunchCycleDirector / UdpHolePuncher / ConnectionFallback，不另写打洞逻辑。
 * 0~3min 黄金强打（前台原节奏）；3~6min 玩家中继阶段；6min 停。
 */
public final class GoldenPunch {
   /** 进度日志间隔：生产靠它观察黄金期是否真在打、打了多少。 */
   private static final long GOLDEN_PROGRESS_EVERY_MS = 30_000L;

   private GoldenPunch() {
   }

   static void start(ConnectionManager cm, RoomManager.RoomState state) {
      cancel(cm);
      final long t0 = MonotonicClock.nowMs();
      cm.goldenPunchStartMs = t0;
      cm.goldenPunchLastRelayProbeMs = 0L;
      cm.goldenPunchLastLogBucket = -1L;
      cm.connectionCycleActive.set(true);
      PunchCycleDirector.beginGoldenPunch(cm, state);
      cm.goldenPunchTask = cm.scheduler.scheduleAtFixedRate(() -> tick(cm, state, t0), 1L, 1L, TimeUnit.SECONDS);
      VoxLinkMod.LOGGER.info(
         "[GoldenPunch] start: strong {}s, player-relay until {}s",
         GoldenPunchPlan.STRONG_UNTIL_MS / 1000, GoldenPunchPlan.STOP_AT_MS / 1000
      );
   }

   static void cancel(ConnectionManager cm) {
      java.util.concurrent.ScheduledFuture<?> f = cm.goldenPunchTask;
      if (f != null) {
         f.cancel(false);
         cm.goldenPunchTask = null;
      }
      PunchCycleDirector.endGoldenPunch(cm);
   }

   /** 黄金期进度打点（每 30s 一行）：生产上靠它判断"打了多久、几轮、多少包、打到谁"。 */
   private static void logProgress(ConnectionManager cm, long elapsed, int phase) {
      long bucket = elapsed / GOLDEN_PROGRESS_EVERY_MS;
      if (bucket == cm.goldenPunchLastLogBucket) {
         return;
      }
      cm.goldenPunchLastLogBucket = bucket;
      String phaseName = phase == GoldenPunchPlan.PHASE_STRONG ? "strong" : "player-relay";
      VoxLinkMod.LOGGER.info(
         "[GoldenPunch] progress elapsed={}s phase={} punchers={} sent={} retryRound={} won={}",
         elapsed / 1000,
         phaseName,
         cm.activeHolePunchers.size(),
         cm.sessionPunchSent(),
         cm.continuousRetryRound.get(),
         cm.connectionWon.get()
      );
   }

   private static void tick(ConnectionManager cm, RoomManager.RoomState state, long t0) {
      try {
         if (state == null || cm.roomManager.currentRoom.get() != state) {
            cancel(cm);
            return;
         }
         if (cm.turnSwitchedToP2p) {
            cancel(cm);
            return;
         }
         long elapsed = MonotonicClock.elapsedMs(t0);
         int phase = GoldenPunchPlan.phase(elapsed);
         if (phase == GoldenPunchPlan.PHASE_STOP) {
            VoxLinkMod.LOGGER.info("[GoldenPunch] {}s window exhausted, stop", GoldenPunchPlan.STOP_AT_MS / 1000);
            cancel(cm);
            return;
         }
         logProgress(cm, elapsed, phase);
         if (phase == GoldenPunchPlan.PHASE_PLAYER_RELAY
            && cm.turnHotstandbyTransport == null
            && cm.currentRelayPeer.get() == null) {
            long now = MonotonicClock.nowMs();
            if (now - cm.goldenPunchLastRelayProbeMs >= GoldenPunchPlan.PLAYER_RELAY_PROBE_MS) {
               cm.goldenPunchLastRelayProbeMs = now;
               TurnCarrier.attemptBgPlayerRelay(cm, state);
            }
         }
         PunchCycleDirector.applyGoldenIntensity(cm, phase);
      } catch (Exception e) {
         VoxLinkMod.LOGGER.debug("[GoldenPunch] tick error: {}", e.getMessage());
      }
   }

   static boolean isRunning(ConnectionManager cm) {
      return cm.goldenPunchTask != null;
   }
}