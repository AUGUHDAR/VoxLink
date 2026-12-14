package icu.wuhui.voxlink.modsync;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 下载源候选与测速池。
 *
 * 候选顺序（对齐 PCL/KAMUCL 实践）：镜像 → 同对象另一 CDN 域名 → 原始地址。
 * 测速池按「响应头耗时 + 预估传输耗时 + 失败罚时」排序，每个源先试两次再择优。
 * 池的作用域是**单次批量下载**（不跨会话持久化），避免旧网络状态污染新环境。
 */
public final class ModDownloadSource {
   /** MCIM 镜像（PCL 默认源）：代理 MR/CF 的 CDN 与 API，免 key。 */
   public static final String MIRROR_PREFIX = "https://mod.mcimirror.top";

   /** 同对象可互换的 CF CDN 域名：edge 与 mediafilez 指向同一不可变文件。 */
   private static final String EDGE_CDN = "edge.forgecdn.net";
   private static final String MEDIAFILEZ_CDN = "mediafilez.forgecdn.net";
   private static final String MEDIA_CDN = "media.forgecdn.net";

   /** 每源初始试测次数（试满后按实测速率排序）。 */
   private static final int TRIALS_PER_SOURCE = 2;
   /** 失败罚时：一次失败按 15 秒成本计入排序，避免反复撞死源。 */
   private static final double FAILURE_PENALTY_MS = 15000.0;
   /** 无样本时的默认响应头耗时估计。 */
   private static final double DEFAULT_HEADER_MS = 2500.0;

   private ModDownloadSource() {
   }

   // ---------- 候选构建 ----------

   /**
    * 为一个下载地址构建候选列表（已去重、镜像优先）。
    *
    * @param url        原始下载地址
    * @param useMirror  是否允许走 MCIM 镜像（镜像本身不可达时由下载器自动跳过）
    */
   public static List<String> candidates(String url, boolean useMirror) {
      LinkedHashSet<String> out = new LinkedHashSet<>();
      if (url == null || url.isBlank()) {
         return new ArrayList<>();
      }

      if (useMirror) {
         String mirrored = mirrorUrl(url);
         if (!mirrored.equals(url)) {
            out.add(mirrored);
         }
      }

      // CF CDN 双域名：同一不可变对象，绕过单边缘节点的重定向缓存问题
      String host = hostOf(url);
      if (EDGE_CDN.equals(host) || MEDIAFILEZ_CDN.equals(host)) {
         String alt = swapCfCdn(url, host.equals(EDGE_CDN) ? MEDIAFILEZ_CDN : EDGE_CDN);
         if (alt != null) {
            out.add(alt);
         }
      }

      out.add(url);

      // media.forgecdn.net 也指向同一对象，作为最后兜底
      if (EDGE_CDN.equals(host) || MEDIAFILEZ_CDN.equals(host)) {
         String media = swapCfCdn(url, MEDIA_CDN);
         if (media != null) {
            out.add(media);
         }
      }

      return new ArrayList<>(out);
   }

   /** CDN/MR 下载地址 → MCIM 镜像地址；不认识的地址原样返回。 */
   public static String mirrorUrl(String url) {
      if (url == null || url.isBlank()) {
         return url;
      }

      if (url.startsWith("https://cdn.modrinth.com/")) {
         return MIRROR_PREFIX + "/" + url.substring("https://cdn.modrinth.com/".length());
      }

      try {
         URI u = URI.create(url);
         String host = u.getHost() == null ? "" : u.getHost().toLowerCase(Locale.ROOT);
         if (EDGE_CDN.equals(host) || MEDIAFILEZ_CDN.equals(host) || MEDIA_CDN.equals(host)) {
            String path = u.getRawPath() == null ? "" : u.getRawPath();
            String query = u.getRawQuery();
            return MIRROR_PREFIX + path + (query == null || query.isEmpty() ? "" : "?" + query);
         }
      } catch (Exception ignored) {
      }

      return url;
   }

   /** 替换 CF CDN 域名，保留路径与查询串；失败返回 null。 */
   private static String swapCfCdn(String url, String newHost) {
      try {
         URI u = URI.create(url);
         String path = u.getRawPath() == null ? "" : u.getRawPath();
         String query = u.getRawQuery();
         return "https://" + newHost + path + (query == null || query.isEmpty() ? "" : "?" + query);
      } catch (Exception e) {
         return null;
      }
   }

   private static String hostOf(String url) {
      try {
         String h = URI.create(url).getHost();
         return h == null ? "" : h.toLowerCase(Locale.ROOT);
      } catch (Exception e) {
         return "";
      }
   }

   // ---------- 测速池 ----------

   /** 单源观测样本。 */
   private static final class Sample {
      int trials;
      int samples;
      double headersMs;
      double bytesPerMs;
      int failures;
   }

   /**
    * 一次批量下载共用的源测速池。
    * 线程安全：分片并发下载会同时读写。
    */
   public static final class Pool {
      private final Map<String, Sample> samples = new ConcurrentHashMap<>();

      private Sample sample(String url) {
         return samples.computeIfAbsent(key(url), k -> new Sample());
      }

      /** 同一镜像的不同路径可能落到不同后端，按 origin+前缀分桶。 */
      private static String key(String url) {
         try {
            URI u = URI.create(url);
            String origin = (u.getScheme() == null ? "https" : u.getScheme()) + "://" + (u.getHost() == null ? "" : u.getHost());
            String path = u.getRawPath() == null ? "" : u.getRawPath();
            if (path.startsWith("/assets/")) {
               return origin + "/assets";
            }

            if (path.startsWith("/maven/")) {
               return origin + "/maven";
            }

            if (path.startsWith("/data/")) {
               return origin + "/data";
            }

            return origin;
         } catch (Exception e) {
            return url;
         }
      }

      /**
       * 按预测成本排序候选；未试满的源优先（保证每个源都被真实测过）。
       * 副作用：把排在首位的源试测计数 +1。
       */
      public List<String> order(List<String> urls, long size) {
         if (urls == null || urls.size() < 2) {
            return urls == null ? new ArrayList<>() : new ArrayList<>(urls);
         }

         List<String> sorted = new ArrayList<>(urls);
         // 找一个还没试满、也没失败过的源，把它顶到最前
         String trial = null;
         for (String u : sorted) {
            Sample s = sample(u);
            if (s.trials < TRIALS_PER_SOURCE && s.failures == 0) {
               trial = u;
               break;
            }
         }

         final String trialPick = trial;
         final long sz = size > 0 ? size : 64 * 1024L;
         sorted.sort((a, b) -> {
            boolean at = a.equals(trialPick);
            boolean bt = b.equals(trialPick);
            if (at != bt) {
               return at ? -1 : 1;
            }

            double ca = cost(sample(a), sz);
            double cb = cost(sample(b), sz);
            return Double.compare(ca, cb);
         });

         if (trialPick != null) {
            sample(trialPick).trials++;
         }

         return sorted;
      }

      private static double cost(Sample s, long size) {
         if (s.samples > 0) {
            return s.headersMs + size / Math.max(1.0, s.bytesPerMs) + s.failures * FAILURE_PENALTY_MS;
         }

         return DEFAULT_HEADER_MS + s.failures * FAILURE_PENALTY_MS;
      }

      /** 记录一次成功传输的实测值（指数平滑，首次直接取值）。 */
      public void observe(String url, long headersMs, long bodyMs, long bytes) {
         if (bytes <= 0) {
            return;
         }

         Sample s = sample(url);
         double weight = s.samples == 0 ? 1.0 : 0.25;
         double h = Math.max(1L, headersMs);
         double rate = bytes / (double) Math.max(1L, bodyMs);
         s.headersMs += (h - s.headersMs) * weight;
         s.bytesPerMs += (rate - s.bytesPerMs) * weight;
         s.samples++;
         if (s.failures > 0) {
            s.failures--;
         }
      }

      /** 记录一次失败（最多累计 4 次罚时）。 */
      public void fail(String url) {
         Sample s = sample(url);
         s.failures = Math.min(4, s.failures + 1);
      }

      /** 该源是否已被判定为不可用（连续多次失败）。 */
      public boolean isDead(String url) {
         return sample(url).failures >= 4;
      }

      /**
       * 该源的平均响应头耗时（毫秒）；无样本返回 -1。
       * 供自适应超时使用：越慢的源给越宽的容忍窗口。
       */
      public double averageHeadersMs(String url) {
         Sample s = sample(url);
         return s.samples > 0 ? s.headersMs : -1.0;
      }
   }
}
