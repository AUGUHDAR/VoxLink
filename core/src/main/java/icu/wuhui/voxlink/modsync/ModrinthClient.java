package icu.wuhui.voxlink.modsync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Modrinth API v2 最小客户端（公开只读接口 + CDN 下载）。
 * 用到的接口：POST /version_files（sha1 批量反查版本）、GET /projects?ids=（批量项目元数据）、
 * GET /project/{id}/version（按 MC 版本+加载器过滤）、CDN 文件下载（sha512 校验）。
 */
public final class ModrinthClient {
   private static final String API = "https://api.modrinth.com/v2";
   /** MCIM 镜像（PCL 同款）：国内直连 MR 慢且不稳，镜像短超时优先、官方兜底。 */
   private static final String MIRROR_API = "https://mod.mcimirror.top/modrinth/v2";
   private static final String MIRROR_PREFIX = "https://mod.mcimirror.top";
   /** 镜像超时收紧到 4s：实测 8s 会把整批检索拖到 30s 以上。 */
   private static final Duration MIRROR_TIMEOUT = Duration.ofSeconds(4);
   private static final String USER_AGENT = "VoxLink/" + voxlinkVersion() + " (modsync)";
   private static final int CHUNK = 64;
   private static final Duration TIMEOUT = Duration.ofSeconds(20);
   /** 分块并发度：镜像/官方各自独立连接，4 路足以跑满带宽且不触发限流。 */
   private static final int CHUNK_CONCURRENCY = 4;
   private static volatile HttpClient http;

   private ModrinthClient() {
   }

   private static String voxlinkVersion() {
      try {
         return icu.wuhui.voxlink.VoxLinkMod.MOD_VERSION;
      } catch (Exception e) {
         return "?";
      }
   }

   private static HttpClient client() {
      HttpClient c = http;
      if (c == null) {
         synchronized (ModrinthClient.class) {
            c = http;
            if (c == null) {
               // FOLLOW 重定向：CDN 部分文件会 307 跳转，不跟随会被当成下载失败
               c = HttpClient.newBuilder()
                  .connectTimeout(Duration.ofSeconds(10))
                  .followRedirects(HttpClient.Redirect.NORMAL)
                  .build();
               http = c;
            }
         }
      }

      return c;
   }

   /** sha1 → version JSON；MR 不认识的哈希在返回 map 中缺席。分块并发。 */
   public static Map<String, JsonObject> versionsFromSha1(List<String> sha1List) throws IOException, InterruptedException {
      return versionsFromSha1Detailed(sha1List).versions;
   }

   /** 带失败块数：>0 表示结果不完整，调用方据此拒绝落缓存（否则部分失败清单被永久复用）。 */
   public static VersionLookup versionsFromSha1Detailed(List<String> sha1List) throws IOException, InterruptedException {
      Map<String, JsonObject> out = new ConcurrentHashMap<>();
      java.util.concurrent.atomic.AtomicInteger failedChunks = new java.util.concurrent.atomic.AtomicInteger();
      if (sha1List == null || sha1List.isEmpty()) {
         return new VersionLookup(out, 0);
      }

      // 先切块，再 4 路并发；单块失败只损失该块（落入 unknownMods），不作废整张清单
      List<List<String>> chunks = new ArrayList<>();
      for (int from = 0; from < sha1List.size(); from += CHUNK) {
         chunks.add(new ArrayList<>(sha1List.subList(from, Math.min(sha1List.size(), from + CHUNK))));
      }

      List<java.util.concurrent.CompletableFuture<Void>> futures = new ArrayList<>();
      for (List<String> chunk : chunks) {
         futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
            JsonObject body = new JsonObject();
            JsonArray arr = new JsonArray();
            chunk.forEach(arr::add);
            body.add("hashes", arr);
            body.addProperty("algorithm", "sha1");
            try {
               JsonObject resp = postJson(apiUrls("/version_files"), body.toString());
               if (resp == null) {
                  failedChunks.incrementAndGet();
                  return;
               }

               for (Map.Entry<String, JsonElement> e : resp.entrySet()) {
                  if (e.getValue().isJsonObject()) {
                     out.put(e.getKey(), e.getValue().getAsJsonObject());
                  }
               }
            } catch (InterruptedException ie) {
               Thread.currentThread().interrupt();
               failedChunks.incrementAndGet();
            } catch (Exception e) {
               failedChunks.incrementAndGet();
               ModSyncLog.warn("version_files chunk failed ({} hashes): {}", chunk.size(), e.getMessage());
            }
         }, resolvePool()));
      }

      waitAll(futures);
      return new VersionLookup(out, failedChunks.get());
   }

   /** 版本反查结果 + 失败块数（失败块里的 jar 会误落 unknownMods）。 */
   public static final class VersionLookup {
      public final Map<String, JsonObject> versions;
      public final int failedChunks;

      VersionLookup(Map<String, JsonObject> versions, int failedChunks) {
         this.versions = versions;
         this.failedChunks = failedChunks;
      }

      public boolean complete() {
         return this.failedChunks == 0;
      }
   }

   /** projectId → project JSON。分块并发。 */
   public static Map<String, JsonObject> projectsByIds(Set<String> ids) throws IOException, InterruptedException {
      Map<String, JsonObject> out = new ConcurrentHashMap<>();
      if (ids == null || ids.isEmpty()) {
         return out;
      }

      List<String> list = new ArrayList<>(ids);
      List<List<String>> chunks = new ArrayList<>();
      for (int from = 0; from < list.size(); from += CHUNK) {
         chunks.add(new ArrayList<>(list.subList(from, Math.min(list.size(), from + CHUNK))));
      }

      List<java.util.concurrent.CompletableFuture<Void>> futures = new ArrayList<>();
      for (List<String> chunk : chunks) {
         futures.add(java.util.concurrent.CompletableFuture.runAsync(() -> {
            StringBuilder sb = new StringBuilder("[");
            for (int i = 0; i < chunk.size(); i++) {
               if (i > 0) {
                  sb.append(',');
               }

               sb.append('"').append(chunk.get(i)).append('"');
            }

            sb.append(']');
            try {
               java.util.List<String> urls = apiUrls("/projects?ids=" + URLEncoder.encode(sb.toString(), StandardCharsets.UTF_8));
               JsonArray arr = getJsonArray(urls);
               if (arr == null) {
                  return;
               }

               for (JsonElement el : arr) {
                  if (el.isJsonObject() && el.getAsJsonObject().has("id")) {
                     out.put(el.getAsJsonObject().get("id").getAsString(), el.getAsJsonObject());
                  }
               }
            } catch (InterruptedException ie) {
               Thread.currentThread().interrupt();
            } catch (Exception e) {
               ModSyncLog.warn("projects chunk failed ({} ids): {}", chunk.size(), e.getMessage());
            }
         }, resolvePool()));
      }

      waitAll(futures);
      return out;
   }

   /** 分块并发池（固定 4 线程，daemon）。 */
   private static java.util.concurrent.ExecutorService resolvePool() {
      return CHUNK_POOL;
   }

   private static final java.util.concurrent.ExecutorService CHUNK_POOL =
      java.util.concurrent.Executors.newFixedThreadPool(CHUNK_CONCURRENCY, r -> {
         Thread t = new Thread(r, "VoxLink-MR-Chunk");
         t.setDaemon(true);
         return t;
      });

   /** 等所有分块完成；中断即整体上抛（保持可取消语义）。 */
   private static void waitAll(List<java.util.concurrent.CompletableFuture<Void>> futures) throws InterruptedException {
      try {
         java.util.concurrent.CompletableFuture.allOf(
            futures.toArray(new java.util.concurrent.CompletableFuture[0])).get();
      } catch (java.util.concurrent.ExecutionException ee) {
         // 单块异常已在任务内吞掉并记日志；这里只处理中断
      } catch (InterruptedException ie) {
         for (java.util.concurrent.CompletableFuture<Void> f : futures) {
            f.cancel(true);
         }

         throw ie;
      }
   }

   /** 指定项目在本端 MC 版本+加载器下的最新版本；无兼容版本返回 null。 */
   public static JsonObject latestVersionFor(String projectId, String gameVersion, String loader) throws IOException, InterruptedException {
      String gv = URLEncoder.encode("[\"" + escape(gameVersion) + "\"]", StandardCharsets.UTF_8);
      String ld = URLEncoder.encode("[\"" + escape(loader) + "\"]", StandardCharsets.UTF_8);
      JsonArray arr = getJsonArray(apiUrls("/project/" + escape(projectId) + "/version?game_versions=" + gv + "&loaders=" + ld));
      return arr != null && arr.size() > 0 && arr.get(0).isJsonObject() ? arr.get(0).getAsJsonObject() : null;
   }

   /** GET /v2/search：名称+加载器搜项目；gameVersion 非空时加版本 facet（空=放宽搜索）。 */
   public static JsonArray search(String query, String loader, String gameVersion) throws IOException, InterruptedException {
      String facets = "[[\"project_type:mod\"],[\"categories:" + escape(loader) + "\"]";
      if (gameVersion != null && !gameVersion.isBlank()) {
         facets += ",[\"versions:" + escape(gameVersion) + "\"]";
      }

      facets += "]";
      java.util.List<String> urls = apiUrls("/search?query=" + URLEncoder.encode(query, StandardCharsets.UTF_8)
         + "&facets=" + URLEncoder.encode(facets, StandardCharsets.UTF_8) + "&limit=5");
      JsonObject o = getJsonObject(urls, false);
      return o != null && o.has("hits") && o.get("hits").isJsonArray() ? o.getAsJsonArray("hits") : new JsonArray();
   }

   /** GET /v2/project/{id|slug}；项目不存在(404)返回 null。 */
   public static JsonObject project(String idOrSlug) throws IOException, InterruptedException {
      return getJsonObject(apiUrls("/project/" + URLEncoder.encode(idOrSlug, StandardCharsets.UTF_8)), true);
   }

   /** API 请求链：镜像短超时在前，官方兜底在后。 */
   private static java.util.List<String> apiUrls(String pathAndQuery) {
      return java.util.Arrays.asList(MIRROR_API + pathAndQuery, API + pathAndQuery);
   }

   /**
    * 下载到 mods 目录：先写 .part，校验哈希后原子改名。
    * 弱网策略：最多 {@link #MAX_ATTEMPTS} 次尝试，全部 Modrinth 直连。
    * 尝试之间退避 1s / 3s。任一阶段命中 shouldAbort 立即上抛 AbortedException（取消逻辑不被破坏）。
    * 全部失败时收集每次错误简述，最终抛出的 IOException message 前缀 "MODRINTH:"。
    *
    * @param expectedSha512 Modrinth 文件的 sha512；非空时必须匹配
    * @param expectedSha1   回退校验：sha512 缺失但 sha1 存在时使用
    * @return 实际写入并通过校验的字节数
    * @throws AbortedException 当 shouldAbort 返回 true 被主动取消
    */
   public static long downloadVerified(String url, String expectedSha512, String expectedSha1, String fileName, Path modsDir,
                                       java.util.function.BooleanSupplier shouldAbort) throws IOException, InterruptedException {
      return downloadVerified(url, expectedSha512, expectedSha1, fileName, modsDir, shouldAbort, null, 0L);
   }

   /**
    * 下载到 mods 目录（完整签名，委托 {@link ModSegmentDownloader}）。
    * 新下载器具备多源候选、分片并发、断点续传、慢速切换与源池测速。
    *
    * @param extraSources 额外候选源（如 TURN 中转地址），优先于镜像与官方
    * @param expectedSize 期望大小；>0 时用于分片决策与最终校验
    */
   public static long downloadVerified(String url, String expectedSha512, String expectedSha1, String fileName, Path modsDir,
                                       java.util.function.BooleanSupplier shouldAbort,
                                       java.util.List<String> extraSources, long expectedSize) throws IOException, InterruptedException {
      return downloadVerified(url, expectedSha512, expectedSha1, fileName, modsDir, shouldAbort,
         extraSources, expectedSize, null);
   }

   /**
    * 完整签名重载：额外带上跨文件共享的测速池。
    *
    * @param pool 同一批下载共用的源测速池；null 表示该文件单独建池
    */
   public static long downloadVerified(String url, String expectedSha512, String expectedSha1, String fileName, Path modsDir,
                                       java.util.function.BooleanSupplier shouldAbort,
                                       java.util.List<String> extraSources, long expectedSize,
                                       ModDownloadSource.Pool pool) throws IOException, InterruptedException {
      ModSegmentDownloader.Request req = new ModSegmentDownloader.Request(url, fileName, modsDir);
      req.expectedSha512 = expectedSha512 == null ? "" : expectedSha512;
      req.expectedSha1 = expectedSha1 == null ? "" : expectedSha1;
      req.expectedSize = expectedSize;
      req.shouldAbort = shouldAbort == null ? () -> false : shouldAbort;
      req.pool = pool;
      // 中继的单文件上限：超出时下载器直接把它排除在候选外，
      // 避免「慢 → 切中继 → 413 → 候选耗尽 → 彻底失败」。
      req.extraSourceMaxBytes = TurnModsClient.MAX_FILE_BYTES;
      if (extraSources != null) {
         for (String s : extraSources) {
            if (s != null && !s.isBlank()) {
               req.extraSources.add(s);
            }
         }
      }

      try {
         return ModSegmentDownloader.download(req);
      } catch (ModSegmentDownloader.AbortedException ae) {
         // 统一异常类型：调用方一律 catch AbortedException，取消不能被当成下载失败
         throw new AbortedException(fileName);
      }
   }

   /** 旧 5 参重载：无 sha1 期望，保留二进制兼容。 */
   public static long downloadVerified(String url, String expectedSha512, String fileName, Path modsDir,
                                       java.util.function.BooleanSupplier shouldAbort) throws IOException, InterruptedException {
      return downloadVerified(url, expectedSha512, null, fileName, modsDir, shouldAbort);
   }

   /** 用户主动取消专用异常：调用方按"静默回到选择界面"处理，不当失败刷红。 */
   public static final class AbortedException extends IOException {
      public AbortedException(String name) {
         super("aborted: " + name);
      }
   }

   /** 4xx（非 429）等"不要重试"的永久失败；外层重试循环识别后直接上抛。 */
   private static final class PermanentHttpException extends IOException {
      PermanentHttpException(String msg) {
         super(msg);
      }
   }

   /** 项目是否为"纯服务端"模组（房客无需安装）。 */
   public static boolean isServerOnly(JsonObject project) {
      if (project == null) {
         return false;
      }

      if (project.has("client_side") && !project.get("client_side").isJsonNull()) {
         // required/optional 都可能被房主世界用到；仅明确不支持客户端的才跳过
         return "unsupported".equalsIgnoreCase(project.get("client_side").getAsString());
      }

      if (project.has("environment") && project.get("environment").isJsonArray()) {
         for (JsonElement el : project.getAsJsonObject().getAsJsonArray("environment")) {
            String v = el.isJsonPrimitive() ? el.getAsString() : "";
            if ("server_only".equalsIgnoreCase(v)) {
               return true;
            }
         }
      }

      return false;
   }

   private static JsonObject postJson(java.util.List<String> urls, String json) throws IOException, InterruptedException {
      HttpResponse<String> resp = sendAny(urls, "Modrinth POST", b -> b
         .header("Content-Type", "application/json")
         .POST(HttpRequest.BodyPublishers.ofString(json, StandardCharsets.UTF_8)));
      if (resp.statusCode() / 100 != 2) {
         throw new IOException("Modrinth POST failed: HTTP " + resp.statusCode());
      }

      JsonElement el = JsonParser.parseString(resp.body());
      return el.isJsonObject() ? el.getAsJsonObject() : null;
   }

   private static JsonArray getJsonArray(java.util.List<String> urls) throws IOException, InterruptedException {
      HttpResponse<String> resp = sendAny(urls, "Modrinth GET", HttpRequest.Builder::GET);
      if (resp.statusCode() / 100 != 2) {
         throw new IOException("Modrinth GET failed: HTTP " + resp.statusCode());
      }

      JsonElement el = JsonParser.parseString(resp.body());
      return el.isJsonArray() ? el.getAsJsonArray() : null;
   }

   private static JsonObject getJsonObject(java.util.List<String> urls, boolean nullOn404) throws IOException, InterruptedException {
      HttpResponse<String> resp;
      try {
         resp = sendAny(urls, "Modrinth GET", HttpRequest.Builder::GET);
      } catch (IOException e) {
         // 404 走 nullOn404 约定（永久失败 message 固定为 "Modrinth GET HTTP <code>"）
         if (nullOn404 && e.getMessage() != null && e.getMessage().endsWith("404")) {
            return null;
         }

         throw e;
      }

      if (resp.statusCode() / 100 != 2) {
         throw new IOException("Modrinth GET failed: HTTP " + resp.statusCode());
      }

      JsonElement el = JsonParser.parseString(resp.body());
      return el.isJsonObject() ? el.getAsJsonObject() : null;
   }

   /**
    * 多源请求链：镜像短超时在前，官方兜底在后（PCL 同款策略）。
    * 429 按小退避换源；4xx/5xx/网络失败换下一源，仅最后一源的 4xx 判永久失败。
    */
   private static HttpResponse<String> sendAny(java.util.List<String> urls, String label,
                                               java.util.function.UnaryOperator<HttpRequest.Builder> method) throws IOException, InterruptedException {
      IOException last = null;
      for (int i = 0; i < urls.size(); i++) {
         boolean isLast = i == urls.size() - 1;
         boolean mirror = urls.get(i).startsWith(MIRROR_PREFIX);
         try {
            HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(urls.get(i)))
               .header("User-Agent", USER_AGENT)
               .timeout(mirror ? MIRROR_TIMEOUT : TIMEOUT);
            HttpResponse<String> resp = client().send(method.apply(b).build(), HttpResponse.BodyHandlers.ofString());
            int code = resp.statusCode();
            if (code == 429) {
               if (!isLast) {
                  Thread.sleep(Math.min(3L, parseRetryAfter(resp)) * 1000L);
                  continue;
               }

               throw new IOException(label + " HTTP 429 (exhausted)");
            }

            if (code / 100 == 4) {
               // 镜像层 4xx 不作数，交给官方端点判定
               if (!isLast) {
                  continue;
               }

               throw new PermanentHttpException(label + " HTTP " + code);
            }

            if (code / 100 == 5) {
               if (!isLast) {
                  continue;
               }

               throw new IOException(label + " HTTP " + code);
            }

            return resp;
         } catch (PermanentHttpException pe) {
            throw pe;
         } catch (IOException ioe) {
            last = ioe;
            if (isLast) {
               throw ioe;
            }
         }
      }

      throw last != null ? last : new IOException(label + ": no endpoint answered");
   }

   private static long parseRetryAfter(HttpResponse<?> resp) {
      return resp.headers().firstValue("Retry-After")
         .map(String::trim)
         .map(s -> {
            try {
               return Long.parseLong(s);
            } catch (NumberFormatException nfe) {
               return 3L;
            }
         })
         .orElse(3L);
   }

   /** 从 version JSON 取 primary 文件对象；无 primary 时取第一个。 */
   public static JsonObject primaryFile(JsonObject version) {
      if (version == null || !version.has("files") || !version.get("files").isJsonArray()) {
         return null;
      }

      JsonArray files = version.getAsJsonArray("files");
      JsonObject first = null;
      for (JsonElement el : files) {
         if (!el.isJsonObject()) {
            continue;
         }

         JsonObject f = el.getAsJsonObject();
         if (f.has("primary") && f.get("primary").isJsonPrimitive() && f.get("primary").getAsBoolean()) {
            return f;
         }

         if (first == null) {
            first = f;
         }
      }

      return first;
   }

   public static Set<String> distinctProjectIds(List<JsonObject> versions) {
      LinkedHashSet<String> ids = new LinkedHashSet<>();
      for (JsonObject v : versions) {
         if (v.has("project_id") && !v.get("project_id").isJsonNull()) {
            ids.add(v.get("project_id").getAsString());
         }
      }

      return ids;
   }

   private static String escape(String s) {
      return s == null ? "" : s.replace("\\", "\\\\").replace("\"", "\\\"");
   }
}
