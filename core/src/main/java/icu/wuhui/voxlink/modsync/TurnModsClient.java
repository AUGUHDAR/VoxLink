package icu.wuhui.voxlink.modsync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * TURN 节点的模组直传客户端（内容寻址，复用节点 TCP 端口）。
 *
 * 定位：只处理 MR/CF 查不到的小众模组（房主本地 jar → 节点 → 房客）。
 * 能找到的一律走镜像/官方 CDN，绝不占用节点带宽（用户明确要求）。
 *
 * 协议（节点侧 modsfile.go 实现）：
 *   PUT  /mods/{sha1}  需 X-VoxLink-Room；≤5MB；节点校验内容哈希
 *   GET  /mods/{sha1}  内容寻址，无需鉴权
 *   HEAD /mods/{sha1}  探测是否已缓存
 *
 * 节点地址来自已有的 /relay/list（信令零参与：不新增字段、不改清单、不做决策）。
 */
public final class TurnModsClient {
   /** 单文件上限，与节点侧一致。 */
   public static final long MAX_FILE_BYTES = 5L * 1024 * 1024;
   /** 上传超时（5MB 慢速网络也要够）。 */
   private static final Duration UPLOAD_TIMEOUT = Duration.ofSeconds(60);
   /** 探测/下载超时。HEAD 探测 2.5s 足够（节点同机房），过长会拖慢取消响应。 */
   private static final Duration PROBE_TIMEOUT = Duration.ofMillis(2500);
   private static final Duration DOWNLOAD_TIMEOUT = Duration.ofSeconds(90);
   /** 节点可用性缓存时长：避免每条模组都重新探活。 */
   private static final long NODE_TTL_MS = 120000L;
   /** 单次建房最多上传条数（防一次性灌爆节点）。 */
   private static final int MAX_UPLOADS_PER_SESSION = 20;

   private static volatile HttpClient http;
   private static final Map<String, Long> NODE_DEAD_UNTIL = new ConcurrentHashMap<>();

   private TurnModsClient() {
   }

   private static HttpClient client() {
      HttpClient c = http;
      if (c == null) {
         synchronized (TurnModsClient.class) {
            c = http;
            if (c == null) {
               c = HttpClient.newBuilder()
                  .connectTimeout(Duration.ofSeconds(6))
                  .followRedirects(HttpClient.Redirect.NORMAL)
                  .build();
               http = c;
            }
         }
      }

      return c;
   }

   // ---------- 节点地址 ----------

   /**
    * 从 /relay/list 的节点列表里挑一个可用节点，返回其 HTTP 基地址（如 http://1.2.3.4:37000）。
    * 与打洞共用同一批节点，不做额外配置。
    *
    * @param relayNodes /relay/list 返回的 nodes 数组
    * @return 基地址；无可用节点返回 null
    */
   public static String pickBaseUrl(JsonArray relayNodes) {
      if (relayNodes == null || relayNodes.size() == 0) {
         return null;
      }

      long now = System.currentTimeMillis();
      List<String> candidates = new ArrayList<>();
      for (JsonElement el : relayNodes) {
         if (!el.isJsonObject()) {
            continue;
         }

         JsonObject n = el.getAsJsonObject();
         String host = str(n, "host");
         int port = num(n, "port", 0);
         if (host.isEmpty() || port <= 0) {
            continue;
         }

         String base = "http://" + host + ":" + port;
         Long dead = NODE_DEAD_UNTIL.get(base);
         if (dead != null && dead > now) {
            continue;
         }

         candidates.add(base);
      }

      return candidates.isEmpty() ? null : candidates.get(0);
   }

   /** 标记节点不可用（模组服务未启用或持续失败），TTL 内不再尝试。 */
   public static void markNodeDead(String baseUrl) {
      if (baseUrl != null && !baseUrl.isEmpty()) {
         NODE_DEAD_UNTIL.put(baseUrl, System.currentTimeMillis() + NODE_TTL_MS);
      }
   }

   // ---------- 房主上传 ----------

   /**
    * 把一个本地 jar 上传到节点。已存在（HEAD 命中）时跳过。
    *
    * @param baseUrl 节点基地址
    * @param room    房间码（配额维度）
    * @param jar     本地文件
    * @param sha1    文件 sha1（小写）
    * @return true=已在节点上可用（本次上传或已存在）；false=失败或跳过
    */
   public static boolean upload(String baseUrl, String room, Path jar, String sha1) {
      if (baseUrl == null || baseUrl.isEmpty() || jar == null || sha1 == null || sha1.length() != 40) {
         return false;
      }

      // 房间码格式先校验（本地正则，便宜且避免坏码绕过节点校验）
      if (room == null || !room.matches("(?:[A-Z0-9]{6}|HL[A-Z0-9]{5})")) {
         ModSyncLog.warn("turn upload {} rejected: bad room code {}", sha1.substring(0, 8), room);
         return false;
      }

      try {
         long size = Files.size(jar);
         if (size <= 0 || size > MAX_FILE_BYTES) {
            return false;
         }

         String url = baseUrl + "/mods/" + sha1.toLowerCase(java.util.Locale.ROOT);

         // 已存在就不重复传（跨房间复用同字节文件）
         if (probe(url)) {
            return true;
         }

         byte[] data = Files.readAllBytes(jar);
         if (data.length != size) {
            return false;
         }

         HttpRequest req = HttpRequest.newBuilder(URI.create(url))
            .header("Content-Type", "application/java-archive")
            .header("X-VoxLink-Room", room == null ? "" : room)
            .timeout(UPLOAD_TIMEOUT)
            .PUT(HttpRequest.BodyPublishers.ofByteArray(data))
            .build();
         HttpResponse<String> resp = client().send(req, HttpResponse.BodyHandlers.ofString());
         boolean ok = resp.statusCode() / 100 == 2;
         if (!ok) {
            ModSyncLog.warn("turn upload {} -> HTTP {} ({})", sha1.substring(0, 8), resp.statusCode(), clip(resp.body()));
            if (resp.statusCode() == 404 || resp.statusCode() == 405) {
               // 节点没开模组服务
               markNodeDead(baseUrl);
            }
         }

         return ok;
      } catch (Exception e) {
         ModSyncLog.warn("turn upload {} failed: {}", sha1.substring(0, 8), e.toString());
         return false;
      }
   }

   /**
    * 房主响应房客的按需索要（mods_fetch_request）：按 sha1 在本地 mods 目录找到 jar 并上传。
    *
    * 这是「懒上传」的核心：只有房客真的下不动时房主才传，零浪费带宽。
    *
    * @return true 表示上传成功（房客可重试命中）
    */
   public static boolean serveFetchRequest(String baseUrl, String room, String sha1) {
      if (baseUrl == null || baseUrl.isEmpty() || sha1 == null || sha1.length() != 40) {
         return false;
      }

      Path jar = findLocalJarBySha1(sha1);
      if (jar == null) {
         ModSyncLog.info("fetch request miss: no local jar for {}", sha1.substring(0, 8));
         return false;
      }

      try {
         long size = Files.size(jar);
         if (!worthUploading(size)) {
            ModSyncLog.info("fetch request skip: {} exceeds relay cap ({} bytes)", sha1.substring(0, 8), size);
            return false;
         }
      } catch (IOException e) {
         return false;
      }

      return upload(baseUrl, room, jar, sha1.toLowerCase(java.util.Locale.ROOT));
   }

   // ---------- 房客侧：按需索要 ----------

   /** 等待房主上传回执的信号量：sha1 → 到达信号。 */
   private static final Map<String, java.util.concurrent.CompletableFuture<Boolean>> FETCH_WAITERS =
      new ConcurrentHashMap<>();

   /**
    * 房客发起按需索要：发 mods_fetch_request 信令 → 等房主上传 → 重试探测。
    *
    * 慢速/超时/查不到都可走这条路；房主上传成功后节点立即有该文件。
    *
    * @param baseUrl 中继节点基地址
    * @param sha1    目标文件 sha1
    * @param timeoutMs 等回执的最长时间
    * @return 上传成功且节点可命中时返回下载地址；否则 null
    */
   public static String requestFromHost(String baseUrl, String sha1, long timeoutMs) {
      if (baseUrl == null || baseUrl.isEmpty() || sha1 == null || sha1.length() != 40) {
         return null;
      }

      String key = sha1.toLowerCase(java.util.Locale.ROOT);
      // 已被别人要过并且传完了：直接探测
      String cached = downloadUrlIfCached(baseUrl, key, () -> false);
      if (cached != null) {
         return cached;
      }

      java.util.concurrent.CompletableFuture<Boolean> waiter = new java.util.concurrent.CompletableFuture<>();
      FETCH_WAITERS.put(key, waiter);
      try {
         // 反射调用信令，避免 core 与模组端 VoxLinkMod 强耦合（Harness 也能编译）
         Object sc = icu.wuhui.voxlink.VoxLinkMod.getSignalingClient();
         Object roomMgr = icu.wuhui.voxlink.VoxLinkMod.getRoomManager();
         if (sc == null || roomMgr == null) {
            return null;
         }
         Object room = roomMgr.getClass().getMethod("getCurrentRoom").invoke(roomMgr);
         if (room == null) {
            return null;
         }
         String code = (String) room.getClass().getMethod("getCode").invoke(room);
         String token = (String) room.getClass().getMethod("getToken").invoke(room);
         if (code == null || code.isEmpty() || token == null || token.isEmpty()) {
            return null;
         }

         com.google.gson.JsonObject payload = new com.google.gson.JsonObject();
         payload.addProperty("sha1", key);
         sc.getClass().getMethod("sendSignal", String.class, String.class, boolean.class,
               String.class, com.google.gson.JsonObject.class, String.class)
            .invoke(sc, code, token, false, "mods_fetch_request", payload, "host");

         Boolean ok = waiter.get(timeoutMs, TimeUnit.MILLISECONDS);
         if (ok == null || !ok) {
            return null;
         }

         // 房主传完了：探测一次（新文件刚落地，稍等一拍）
         return downloadUrlIfCached(baseUrl, key, () -> false);
      } catch (Throwable t) {
         ModSyncLog.info("fetch request {} not served: {}", key.substring(0, 8), t.toString());
         return null;
      } finally {
         FETCH_WAITERS.remove(key);
      }
   }

   /** 房主回执到达（由信令分发调用）。 */
   public static void onFetchDone(com.google.gson.JsonObject data) {
      try {
         String sha1 = data.has("sha1") && data.get("sha1").isJsonPrimitive()
            ? data.get("sha1").getAsString().toLowerCase(java.util.Locale.ROOT) : "";
         boolean ok = data.has("ok") && data.get("ok").isJsonPrimitive() && data.get("ok").getAsBoolean();
         var waiter = FETCH_WAITERS.get(sha1);
         if (waiter != null) {
            waiter.complete(ok);
         }
      } catch (Throwable ignored) {
      }
   }

   /** 在本地 mods 目录里按 sha1 找 jar（含 .disabled）。 */
   private static Path findLocalJarBySha1(String sha1) {
      String want = sha1.toLowerCase(java.util.Locale.ROOT);
      try {
         Path modsDir = ModSyncEnv.getModsDir();
         if (modsDir == null || !Files.isDirectory(modsDir)) {
            return null;
         }

         try (var stream = Files.newDirectoryStream(modsDir)) {
            for (Path p : stream) {
               String name = p.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
               if (!name.endsWith(".jar") && !name.endsWith(".jar.disabled")) {
                  continue;
               }

               String got = sha1Of(p);
               if (got != null && got.equalsIgnoreCase(want)) {
                  return p;
               }
            }
         }
      } catch (Throwable ignored) {
      }

      return null;
   }

   /**
    * 批量上传房主的"MR/CF 查不到"的小众模组。
    * 只上传 ≤5MB 的 jar；单次会话限 {@link #MAX_UPLOADS_PER_SESSION} 条。
    * 全程异步语义由调用方保证（本方法阻塞）。
    *
    * @return 成功可用条数
    */
   public static int uploadUnknownMods(String baseUrl, String room, List<Path> jars, Map<Path, String> sha1ByJar) {
      if (baseUrl == null || jars == null || jars.isEmpty()) {
         return 0;
      }

      int ok = 0;
      int attempted = 0;
      for (Path jar : jars) {
         if (attempted >= MAX_UPLOADS_PER_SESSION) {
            ModSyncLog.info("turn upload capped at {} entries", MAX_UPLOADS_PER_SESSION);
            break;
         }

         String sha1 = sha1ByJar == null ? null : sha1ByJar.get(jar);
         if (sha1 == null || sha1.isEmpty()) {
            sha1 = sha1Of(jar);
         }

         if (sha1 == null || sha1.isEmpty()) {
            continue;
         }

         try {
            if (Files.size(jar) > MAX_FILE_BYTES) {
               continue;
            }
         } catch (IOException e) {
            continue;
         }

         attempted++;
         if (upload(baseUrl, room, jar, sha1)) {
            ok++;
         }
      }

      if (attempted > 0) {
         ModSyncLog.info("turn upload done: {}/{} available on node", ok, attempted);
      }

      return ok;
   }

   // ---------- 房客下载 ----------

   /**
    * 为一条模组条目构建 TURN 中转候选地址（作为下载器的 extraSources）。
    * 只在该文件已存在于节点时返回（HEAD 命中），避免房客白等一次 404。
    *
    * @return 下载地址；不可用返回 null
    */
   public static String downloadUrlIfCached(String baseUrl, String sha1) {
      return downloadUrlIfCached(baseUrl, sha1, null);
   }

   /**
    * 带取消的版本：shouldAbort 提前返回时立即放弃探测。
    * 探测是每条模组的串行前置步骤，不响应取消会让"点取消后继续卡 N×2.5s"。
    */
   public static String downloadUrlIfCached(String baseUrl, String sha1, java.util.function.BooleanSupplier shouldAbort) {
      if (baseUrl == null || baseUrl.isEmpty() || sha1 == null || sha1.length() != 40) {
         return null;
      }

      if (shouldAbort != null && shouldAbort.getAsBoolean()) {
         return null;
      }

      String url = baseUrl + "/mods/" + sha1.toLowerCase(java.util.Locale.ROOT);
      return probe(url, shouldAbort) ? url : null;
   }

   /** HEAD 探测：节点上是否已有该文件。 */
   public static boolean probe(String url) {
      return probe(url, null);
   }

   /** HEAD 探测（可取消）：取消时立即返回 false，不让调用方继续等超时。 */
   public static boolean probe(String url, java.util.function.BooleanSupplier shouldAbort) {
      java.util.concurrent.CompletableFuture<HttpResponse<Void>> fut = null;
      try {
         HttpRequest req = HttpRequest.newBuilder(URI.create(url))
            .method("HEAD", HttpRequest.BodyPublishers.noBody())
            .timeout(PROBE_TIMEOUT)
            .build();
         fut = client().sendAsync(req, HttpResponse.BodyHandlers.discarding());

         // 轮询等待：既受 PROBE_TIMEOUT 约束，也能在用户取消时立刻退出
         long deadline = System.currentTimeMillis() + PROBE_TIMEOUT.toMillis();
         while (true) {
            if (shouldAbort != null && shouldAbort.getAsBoolean()) {
               fut.cancel(true);
               return false;
            }

            try {
               HttpResponse<Void> resp = fut.get(120L, java.util.concurrent.TimeUnit.MILLISECONDS);
               return resp.statusCode() / 100 == 2;
            } catch (java.util.concurrent.TimeoutException te) {
               if (System.currentTimeMillis() > deadline) {
                  fut.cancel(true);
                  return false;
               }
            }
         }
      } catch (InterruptedException ie) {
         Thread.currentThread().interrupt();
         if (fut != null) {
            fut.cancel(true);
         }

         return false;
      } catch (Exception e) {
         if (fut != null) {
            fut.cancel(true);
         }

         return false;
      }
   }

   /**
    * 直接从节点下载（供下载器把 TURN 当作普通源使用时的备用入口）。
    * 正常路径由 {@link ModSegmentDownloader} 统一处理，此方法仅用于诊断与测试。
    */
   public static byte[] fetchBytes(String url) throws IOException, InterruptedException {
      HttpRequest req = HttpRequest.newBuilder(URI.create(url))
         .timeout(DOWNLOAD_TIMEOUT)
         .GET()
         .build();
      HttpResponse<byte[]> resp = client().send(req, HttpResponse.BodyHandlers.ofByteArray());
      if (resp.statusCode() / 100 != 2) {
         throw new IOException("turn download HTTP " + resp.statusCode());
      }

      return resp.body();
   }

   // ---------- 工具 ----------

   /** 判断文件是否值得走 TURN（≤5MB，且不是已识别的 MR/CF 文件）。 */
   public static boolean worthUploading(long size) {
      return size > 0 && size <= MAX_FILE_BYTES;
   }

   private static String sha1Of(Path jar) {
      try {
         MessageDigest md = MessageDigest.getInstance("SHA-1");
         try (var in = Files.newInputStream(jar)) {
            byte[] buf = new byte[64 * 1024];
            int n;
            while ((n = in.read(buf)) > 0) {
               md.update(buf, 0, n);
            }
         }

         StringBuilder sb = new StringBuilder(40);
         for (byte b : md.digest()) {
            sb.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
         }

         return sb.toString();
      } catch (Exception e) {
         return "";
      }
   }

   private static String str(JsonObject o, String key) {
      return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
   }

   private static int num(JsonObject o, String key, int def) {
      try {
         return o != null && o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsInt() : def;
      } catch (Exception e) {
         return def;
      }
   }

   private static String clip(String s) {
      if (s == null) {
         return "";
      }

      return s.length() <= 80 ? s : s.substring(0, 80);
   }

   /** 候选去重（保持顺序），供调用方合并多个节点的地址。 */
   static List<String> dedup(List<String> in) {
      LinkedHashSet<String> set = new LinkedHashSet<>();
      for (String s : in) {
         if (s != null && !s.isBlank()) {
            set.add(s);
         }
      }

      return new ArrayList<>(set);
   }
}
