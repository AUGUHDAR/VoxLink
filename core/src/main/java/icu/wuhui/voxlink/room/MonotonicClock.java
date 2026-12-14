package icu.wuhui.voxlink.room;

/**
 * 单调时钟：所有"经过时长/超时/窗口"判据必须用它，避免 NTP 跳变把 wait 变成负数或瞬间满足。
 * 仅用于同一 JVM 内的时长比较；跨进程/持久化的绝对时刻仍用墙钟。
 */
public final class MonotonicClock {
   private MonotonicClock() {
   }

   /** 单调毫秒（进程内可比，不可与墙钟混算）。 */
   public static long nowMs() {
      return System.nanoTime() / 1_000_000L;
   }

   /** 经过时长；负值(时钟异常)归零，避免"已过很久"的假象。 */
   public static long elapsedMs(long sinceMs) {
      long d = nowMs() - sinceMs;
      return d > 0L ? d : 0L;
   }

   /** sinceMs<=0 视为"尚未开始"。 */
   public static boolean started(long sinceMs) {
      return sinceMs > 0L;
   }
}