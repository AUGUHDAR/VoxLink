package icu.wuhui.voxlink.modsync;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * 分片并发下载器（对齐 KAMUCL download.ts 的 segmented 策略）。
 *
 * 能力：
 *  - 多源候选 + 测速排序（{@link ModDownloadSource.Pool}）
 *  - 分片 Range 并发（1MB~4MB 步长，最多 8 片）
 *  - 断点续传（{@code {file}.segments/} 目录，跨次调用可续）
 *  - 慢速切换（8s 窗口 <256KB/s 换源；小文件 4s 窗口 <32KB/s）
 *  - 源不支持 Range 时自动回落整段 GET
 *  - 全程可取消（shouldAbort 轮询 + 底层连接 cancel）
 *  - sha512 优先 / sha1 回退校验，原子改名
 *
 * 不引入任何 Java 21 API（最低支持 release_bytecode=17）。
 */
public final class ModSegmentDownloader {
   /** 单文件大小上限。 */
   public static final long MAX_BYTES = 512L * 1024 * 1024;
   /**
    * 双层并发（对齐 PCL/HMCL：多模组并行 + 单模组内分片并行）：
    * 文件级并发由调用方按 CPU 决定（见 ModSyncSelectScreen），
    * 此处再加一道全局连接预算，防 16 文件 × 8 分片 = 128 连接把路由打爆。
    */
   private static final int GLOBAL_CONN_BUDGET = 32;
   private static final java.util.concurrent.Semaphore GLOBAL_CONNS =
      new java.util.concurrent.Semaphore(GLOBAL_CONN_BUDGET, true);
   /** 分片下载的最小文件大小：小于此值整段下载更快。 */
   private static final long SEGMENT_MIN_BYTES = 1024L * 1024;
   /** 分片步长上下界。 */
   private static final long SEG_MIN_STEP = 1024L * 1024;
   private static final long SEG_MAX_STEP = 4L * 1024 * 1024;
   /** 目标分片数（步长按 size/16 计算后夹到上下界）。 */
   private static final int SEG_TARGET_COUNT = 16;
   /** 并发分片上限（对齐 PCL 动态加片思路：单文件也能吃满带宽）。 */
   private static final int SEG_MAX_CONCURRENCY = 16;
   /** 断点缓存版本号：策略变更时递增，旧缓存自动作废。 */
   private static final int CACHE_VERSION = 1;

   /** 等待响应头的最长时间（上限；实际按源的平均连接耗时自适应）。 */
   private static final long HEADER_TIMEOUT_MS = 15000L;
   /** 自适应超时下限与上限（PCL 同款：按该源平均连接耗时 × (1+失败次数)）。 */
   private static final long HEADER_TIMEOUT_MIN_MS = 15000L;
   private static final long HEADER_TIMEOUT_MAX_MS = 30000L;
   /** 单次请求的整体超时。 */
   private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(120);
   /** 无数据判死的静默期。 */
   private static final long IDLE_TIMEOUT_MS = 15000L;
   /** 有备用源时，首包迟迟不来就提前切源。 */
   private static final long ALT_HEADER_MS = 2500L;
   /** 慢速检测窗口与阈值。 */
   private static final long SLOW_WINDOW_MS = 8000L;
   private static final long SLOW_SMALL_WINDOW_MS = 4000L;
   private static final long SLOW_LARGE_MIN_BPS = 256L * 1024;
   private static final long SLOW_SMALL_MIN_BPS = 32L * 1024;
   private static final long SLOW_WARMUP_BYTES = 1024L * 1024;
   private static final long SLOW_WARMUP_MS = 15000L;
   /**
    * 慢速切源的次数上限。超过后不再因「慢」而放弃，改由终局兜底把最慢可用源下完
    * （用户铁律：慢但能下必须下完，绝不因慢直接失败）。
    */
   private static final int MAX_SLOW_SWITCHES = 2;
   /** 取消轮询间隔。 */
   private static final long ABORT_POLL_MS = 150L;

   private ModSegmentDownloader() {
   }

   /** 下载参数。 */
   public static final class Request {
      public final String url;
      public final String fileName;
      public final Path targetDir;
      public String expectedSha512 = "";
      public String expectedSha1 = "";
      public long expectedSize = 0L;
      public boolean useMirror = true;
      /** 额外候选源（如 TURN 中转地址），排在镜像之后、官方之前。 */
      public final List<String> extraSources = new ArrayList<>();
      /**
       * 额外源的「单文件体积上限」：超出时该源直接不参与候选，避免
       * 「慢→切中继→被 413 拒→候选耗尽→彻底失败」。0 表示不限。
       */
      public long extraSourceMaxBytes = 0L;
      public BooleanSupplier shouldAbort = () -> false;
      /** 进度回调：(已下载, 总大小)。total 为 0 表示未知。 */
      public ProgressListener progress;
      /** 本次下载共用的测速池；null 表示新建。 */
      public ModDownloadSource.Pool pool;

      public Request(String url, String fileName, Path targetDir) {
         this.url = url;
         this.fileName = fileName;
         this.targetDir = targetDir;
      }
   }

   /** 进度回调。分片并发时会被多线程调用，实现方需自行保证线程安全。 */
   public interface ProgressListener {
      void onProgress(long done, long total);
   }

   /** 用户取消。 */
   public static final class AbortedException extends IOException {
      public AbortedException(String name) {
         super("aborted: " + name);
      }
   }

   /** 4xx 等永久失败（不重试、不换源之外的源也无效）。 */
   private static final class PermanentException extends IOException {
      PermanentException(String msg) {
         super(msg);
      }
   }

   /** 响应内容与声明不符。 */
   private static final class InvalidContentException extends IOException {
      InvalidContentException(String msg) {
         super(msg);
      }
   }

   /** 网络停滞/过慢。 */
   private static final class NetworkIdleException extends IOException {
      NetworkIdleException(String msg) {
         super(msg);
      }
   }

   /**
    * 源明确「不支持这个文件」（413 体积超限 / 416 范围不可满足）。
    * 语义是「该源没这个能力」，不是「源坏了」——不记失败罚分，换下一个源即可。
    */
   private static final class SourceIncapableException extends IOException {
      SourceIncapableException(String msg) {
         super(msg);
      }
   }

   private static HttpClient sharedClient;

   private static HttpClient client() {
      HttpClient c = sharedClient;
      if (c == null) {
         synchronized (ModSegmentDownloader.class) {
            c = sharedClient;
            if (c == null) {
               c = HttpClient.newBuilder()
                  .connectTimeout(Duration.ofSeconds(10))
                  // 手动跟随：每跳都重新算凭证与候选，且 Range 语义不被中间层破坏
                  .followRedirects(HttpClient.Redirect.NEVER)
                  .build();
               sharedClient = c;
            }
         }
      }

      return c;
   }

   // ---------- 入口 ----------

   /** 按目标路径的进程内互斥：同一文件被并发下载时串行化，防 .part/.segments 互相踩踏。 */
   private static final java.util.concurrent.ConcurrentHashMap<String, Object> FILE_LOCKS =
      new java.util.concurrent.ConcurrentHashMap<>();

   private static Object lockFor(Path target) {
      String key = target.toAbsolutePath().normalize().toString();
      return FILE_LOCKS.computeIfAbsent(key, k -> new Object());
   }

   /**
    * 下载并校验到 targetDir/fileName。返回实际写入字节数。
    * 已有同名文件且哈希通过时直接返回（幂等）。
    * 同一路径并发调用会被串行化（清单重名时防数据损坏）。
    */
   public static long download(Request req) throws IOException, InterruptedException {
      ensureSafeFileName(req.fileName);
      Files.createDirectories(req.targetDir);

      Path target = req.targetDir.resolve(req.fileName);
      synchronized (lockFor(target)) {
         return downloadLocked(req, target);
      }
   }

   private static long downloadLocked(Request req, Path target) throws IOException, InterruptedException {
      // 已存在且校验通过：零传输
      if (Files.isRegularFile(target) && verifyFile(target, req) == null) {
         long size = Files.size(target);
         if (req.progress != null) {
            req.progress.onProgress(size, size);
         }

         return size;
      }

      // 跨实例本地复用（PCL 妙招）：同级其他实例已有同 sha1 的 jar → 直接复制，零流量
      if (notBlank(req.expectedSha1)) {
         Path local = ModSyncLocalReuse.findBySha1(req.expectedSha1, req.targetDir);
         if (local != null) {
            try {
               Files.copy(local, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
               long size = Files.size(target);
               if (req.progress != null) {
                  req.progress.onProgress(size, size);
               }

               ModSyncLog.info("local reuse for {} from another instance", req.fileName);
               return size;
            } catch (IOException e) {
               ModSyncLog.warn("local reuse failed for {}, fall back to download", req.fileName);
            }
         }
      }

      ModDownloadSource.Pool pool = req.pool != null ? req.pool : new ModDownloadSource.Pool();
      List<String> candidates = buildCandidates(req, pool);
      if (candidates.isEmpty()) {
         throw new IOException("MODRINTH: no download source for " + req.fileName);
      }

      StringBuilder errors = new StringBuilder();
      // 慢速切源计数：超过上限后不再因慢而放弃，改走终局兜底
      int slowSwitches = 0;
      // 记录所有「源没能力」（413/416）的来源，终局兜底时要知道哪些不能再试
      java.util.Set<String> incapable = new java.util.LinkedHashSet<>();
      for (int i = 0; i < candidates.size(); i++) {
         checkAbort(req);
         String source = candidates.get(i);
         boolean hasAlternative = i + 1 < candidates.size();
         List<String> fallbacks = hasAlternative ? candidates.subList(i + 1, candidates.size()) : new ArrayList<>();
         try {
            return attempt(req, source, fallbacks, pool, slowSwitches);
         } catch (AbortedException ae) {
            throw ae;
         } catch (SourceIncapableException sie) {
            // 源体积/范围不支持：不是源坏了，不罚分，换下一个
            incapable.add(source);
            if (errors.length() > 0) {
               errors.append(" | ");
            }

            errors.append(sie.getMessage());
         } catch (PermanentException pe) {
            pool.fail(source);
            if (errors.length() > 0) {
               errors.append(" | ");
            }

            errors.append(pe.getMessage());
            // 永久失败只影响该源；还有候选就继续
         } catch (NetworkIdleException nie) {
            checkAbort(req);
            slowSwitches++;
            if (errors.length() > 0) {
               errors.append(" | ");
            }

            errors.append(nie.getMessage());
            // 慢速只在还有别的源、且未超切源次数时才换源
            if (!hasAlternative || slowSwitches > MAX_SLOW_SWITCHES) {
               break;
            }
         } catch (IOException e) {
            checkAbort(req);
            pool.fail(source);
            if (errors.length() > 0) {
               errors.append(" | ");
            }

            errors.append(e.getMessage());
         }
      }

      // 终局兜底（用户铁律：慢但能下必须下完，绝不因慢/超限直接失败）：
      // 回退到未被判定「没能力」的源，用「不限速、不因慢切源」的单源模式死磕一遍。
      long rescued = lastResort(req, candidates, incapable, pool);
      if (rescued >= 0L) {
         return rescued;
      }

      throw new IOException("MODRINTH: " + (errors.length() > 0 ? errors.toString() : "all sources failed"));
   }

   /**
    * 终局兜底：按候选顺序逐个重试，只跳过明确「没能力」（413/416）与永久失败过的源。
    * 此模式下慢速不再触发切源，一直下到完成或真的断流。
    *
    * @return 成功时返回字节数；全部失败返回 -1
    */
   private static long lastResort(Request req, List<String> candidates,
                                  java.util.Set<String> incapable, ModDownloadSource.Pool pool)
      throws IOException, InterruptedException {
      for (String source : candidates) {
         if (incapable.contains(source) || pool.isDead(source)) {
            continue;
         }

         checkAbort(req);
         try {
            ModSyncLog.info("last-resort download {} from {}", req.fileName, source);
            return attempt(req, source, new ArrayList<>(), pool, Integer.MAX_VALUE);
         } catch (AbortedException ae) {
            throw ae;
         } catch (SourceIncapableException | PermanentException e) {
            // 该源确实给不了这个文件，继续试下一个
         } catch (IOException e) {
            // 真断流，继续试下一个
         }
      }

      return -1L;
   }

   /** 构建候选：额外源（TURN）→ 镜像 → CDN 变体 → 原始地址。 */
   private static List<String> buildCandidates(Request req, ModDownloadSource.Pool pool) {
      List<String> all = new ArrayList<>();
      // 额外源优先级最高，但超过该源体积上限时直接排除：
      // 「慢→切中继→413→候选耗尽」会把本来能下的模组彻底搞失败。
      boolean extraAllowed = req.extraSourceMaxBytes <= 0
         || req.expectedSize <= 0
         || req.expectedSize <= req.extraSourceMaxBytes;
      if (extraAllowed) {
         for (String extra : req.extraSources) {
            if (extra != null && !extra.isBlank()) {
               all.add(extra);
            }
         }
      } else {
         ModSyncLog.info("skip relay source for {} ({} > {} bytes)",
            req.fileName, req.expectedSize, req.extraSourceMaxBytes);
      }

      all.addAll(ModDownloadSource.candidates(req.url, req.useMirror));

      // 去重保序
      List<String> unique = new ArrayList<>();
      for (String u : all) {
         if (!unique.contains(u)) {
            unique.add(u);
         }
      }

      long size = req.expectedSize > 0 ? req.expectedSize : 64 * 1024L;
      return pool.order(unique, size);
   }

   /** 单源尝试：大文件走分片，小文件走整段。 */
   private static long attempt(Request req, String source, List<String> fallbacks,
                               ModDownloadSource.Pool pool) throws IOException, InterruptedException {
      return attempt(req, source, fallbacks, pool, 0);
   }

   /**
    * @param slowSwitchBudget 还剩多少次「因慢切源」可用的额度；>= MAX_SLOW_SWITCHES
    *                         表示进入终局兜底模式（不再因慢切源，慢也下完）。
    */
   private static long attempt(Request req, String source, List<String> fallbacks,
                               ModDownloadSource.Pool pool, int slowSwitchBudget)
      throws IOException, InterruptedException {
      long size = req.expectedSize;
      boolean canSegment = size >= SEGMENT_MIN_BYTES
         && hasAnyHash(req)
         && !pool.isDead(source);

      // 兜底模式：慢速检测整体关闭，只保留断流超时
      boolean allowSlowSwitch = slowSwitchBudget <= MAX_SLOW_SWITCHES;

      if (canSegment) {
         try {
            return segmented(req, source, fallbacks, pool, allowSlowSwitch);
         } catch (InvalidContentException ice) {
            // Range 被 CDN 拒绝或分片内容异常：清掉分片缓存，回退整段 GET
            ModSyncLog.warn("segmented failed ({}), falling back to plain GET", ice.getMessage());
            clearSegments(req);
         }
      }

      return plain(req, source, fallbacks, pool, allowSlowSwitch);
   }

   private static boolean hasAnyHash(Request req) {
      return notBlank(req.expectedSha512) || notBlank(req.expectedSha1);
   }

   private static boolean notBlank(String s) {
      return s != null && !s.isBlank();
   }

   /**
    * 镜像响应带 x-bmclapi-hash（sha1）时，若本机已有同 sha1 的 jar，直接复制省掉整段传输。
    *
    * @return true 表示已就位，调用方不再读 body
    */
   private static boolean tryReuseByHeader(HttpResponse<?> resp, Request req, String source,
                                           ModDownloadSource.Pool pool, long headersMs) {
      try {
         Optional<String> h = resp.headers().firstValue("x-bmclapi-hash");
         if (!h.isPresent()) {
            return false;
         }

         String sha1 = h.get().trim().toLowerCase(java.util.Locale.ROOT);
         if (sha1.length() != 40 || !sha1.matches("[0-9a-f]{40}")) {
            return false;
         }

         // 请求方给了 sha1 且与镜像声明不一致：不可信，正常下载走校验
         if (notBlank(req.expectedSha1) && !sha1.equalsIgnoreCase(req.expectedSha1)) {
            return false;
         }

         Path local = ModSyncLocalReuse.findBySha1(sha1, req.targetDir);
         if (local == null) {
            return false;
         }

         Path target = req.targetDir.resolve(req.fileName);
         Files.copy(local, target, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
         pool.observe(source, headersMs, 1L, Files.size(target));
         ModSyncLog.info("zero-download reuse for {} (bmclapi hash hit)", req.fileName);
         return true;
      } catch (Throwable t) {
         return false;
      }
   }

   // ---------- 整段下载 ----------

   private static long plain(Request req, String source, List<String> fallbacks,
                             ModDownloadSource.Pool pool) throws IOException, InterruptedException {
      return plain(req, source, fallbacks, pool, true);
   }

   private static long plain(Request req, String source, List<String> fallbacks,
                             ModDownloadSource.Pool pool, boolean allowSlowSwitch)
      throws IOException, InterruptedException {
      // 整段下载同样占用全局连接预算：多文件并行时不会超发连接
      GLOBAL_CONNS.acquire();
      try {
         return plainLocked(req, source, fallbacks, pool, allowSlowSwitch);
      } finally {
         GLOBAL_CONNS.release();
      }
   }

   private static long plainLocked(Request req, String source, List<String> fallbacks,
                                   ModDownloadSource.Pool pool, boolean allowSlowSwitch)
      throws IOException, InterruptedException {
      Path part = req.targetDir.resolve(req.fileName + ".part");
      long headerStart = System.currentTimeMillis();
      HttpResponse<InputStream> resp = sendWithRedirects(source, null, req, fallbacks, headerStart);
      long headersMs = System.currentTimeMillis() - headerStart;

      if (resp.body() == null) {
         throw new NetworkIdleException("empty body for " + req.fileName);
      }

      // 镜像头零下载（HMCL 同款）：MCIM 会带 x-bmclapi-hash=sha1，
      // 若本地已有该 sha1 校验过的文件，直接复制，整个 body 都不用下。
      if (tryReuseByHeader(resp, req, source, pool, headersMs)) {
         cancelQuietly(resp);
         long size = Files.size(req.targetDir.resolve(req.fileName));
         if (req.progress != null) {
            req.progress.onProgress(size, size);
         }

         return size;
      }

      long declared = contentLength(resp);
      if (declared > MAX_BYTES) {
         cancelQuietly(resp);
         throw new PermanentException("declared size " + declared + " exceeds limit for " + req.fileName);
      }

      MessageDigest sha512 = digest("SHA-512");
      MessageDigest sha1 = digest("SHA-1");
      long total = 0L;
      long bodyStart = System.currentTimeMillis();
      AtomicBoolean stop = new AtomicBoolean(false);
      Thread watcher = startAbortWatcher(req, resp, stop);

      try (InputStream in = resp.body(); OutputStream out = Files.newOutputStream(part)) {
         byte[] buf = new byte[64 * 1024];
         long windowStart = System.currentTimeMillis();
         long windowBytes = 0L;
         int n;
         while ((n = in.read(buf)) > 0) {
            checkAbort(req);
            total += n;
            if (total > MAX_BYTES) {
               throw new InvalidContentException("file too large: " + req.fileName);
            }

            sha512.update(buf, 0, n);
            sha1.update(buf, 0, n);
            out.write(buf, 0, n);
            windowBytes += n;
            if (req.progress != null) {
               req.progress.onProgress(total, declared > 0 ? declared : 0L);
            }

            long now = System.currentTimeMillis();
            if (allowSlowSwitch && now - windowStart >= SLOW_WINDOW_MS) {
               checkSlow(windowBytes, now - windowStart, declared > 0 ? declared - total : -1,
                  fallbacks != null && !fallbacks.isEmpty(), declared);
               windowStart = now;
               windowBytes = 0L;
            }
         }
      } finally {
         stop.set(true);
         watcher.interrupt();
         cancelQuietly(resp);
      }

      if (req.shouldAbort.getAsBoolean()) {
         quietDelete(part);
         throw new AbortedException(req.fileName);
      }

      if (declared > 0 && total != declared) {
         quietDelete(part);
         throw new InvalidContentException("size mismatch: got " + total + " want " + declared);
      }

      pool.observe(source, headersMs, System.currentTimeMillis() - bodyStart, total);
      verifyAndCommit(part, req.targetDir.resolve(req.fileName), req, sha512, sha1);
      return total;
   }

   // ---------- 分片下载 ----------

   private static long segmented(Request req, String source, List<String> fallbacks,
                                 ModDownloadSource.Pool pool) throws IOException, InterruptedException {
      return segmented(req, source, fallbacks, pool, true);
   }

   private static long segmented(Request req, String source, List<String> fallbacks,
                                 ModDownloadSource.Pool pool, boolean allowSlowSwitch)
      throws IOException, InterruptedException {
      long size = req.expectedSize;
      Path cache = req.targetDir.resolve(req.fileName + ".segments");
      long step = computeStep(size);
      int count = (int) ((size + step - 1) / step);

      prepareCache(cache, req, size, step);
      long[] received = new long[count];
      for (int i = 0; i < count; i++) {
         received[i] = existingSegmentBytes(cache, i, Math.min(step, size - i * step));
      }

      AtomicLong done = new AtomicLong(sum(received));
      AtomicInteger nextIndex = new AtomicInteger(0);
      AtomicBoolean failed = new AtomicBoolean(false);
      List<Throwable> failures = java.util.Collections.synchronizedList(new ArrayList<>());

      // 源池：主源 + 备用源，分片各自独立换源
      List<String> sources = new ArrayList<>();
      sources.add(source);
      for (String f : fallbacks) {
         if (!sources.contains(f)) {
            sources.add(f);
         }
      }

      int concurrency = Math.min(SEG_MAX_CONCURRENCY, count);
      List<Thread> workers = new ArrayList<>();
      for (int w = 0; w < concurrency; w++) {
         Thread t = new Thread(() -> {
            try {
               while (!failed.get()) {
                  int idx = nextIndex.getAndIncrement();
                  if (idx >= count) {
                     return;
                  }

                  long start = idx * step;
                  long len = Math.min(step, size - start);
                  if (received[idx] >= len) {
                     continue;
                  }

                  // 全局连接预算：多文件并行时靠它把总连接数压在 GLOBAL_CONN_BUDGET
                  GLOBAL_CONNS.acquire();
                  try {
                     fetchSegment(req, cache, idx, start, len, sources, pool,
                        got -> {
                           long delta = got - received[idx];
                           received[idx] = got;
                           long now = done.addAndGet(delta);
                           if (req.progress != null) {
                              req.progress.onProgress(now, size);
                           }
                        });
                  } finally {
                     GLOBAL_CONNS.release();
                  }
               }
            } catch (AbortedException ae) {
               failures.add(ae);
               failed.set(true);
            } catch (Throwable t2) {
               failures.add(t2);
               failed.set(true);
            }
         }, "VoxLink-ModSync-Seg-" + w);
         t.setDaemon(true);
         workers.add(t);
         t.start();
      }

      for (Thread t : workers) {
         t.join();
      }

      if (failed.get()) {
         Throwable first = failures.isEmpty() ? null : failures.get(0);
         if (first instanceof AbortedException) {
            throw (AbortedException) first;
         }

         if (first instanceof IOException) {
            throw (IOException) first;
         }

         throw new IOException(first == null ? "segment failed" : first.toString());
      }

      checkAbort(req);

      // 合并分片 → .part
      Path part = req.targetDir.resolve(req.fileName + ".part");
      try (OutputStream out = Files.newOutputStream(part)) {
         for (int i = 0; i < count; i++) {
            Path seg = cache.resolve(i + ".part");
            Files.copy(seg, out);
         }
      }

      MessageDigest sha512 = digest("SHA-512");
      MessageDigest sha1 = digest("SHA-1");
      hashInto(part, sha512, sha1);
      verifyAndCommit(part, req.targetDir.resolve(req.fileName), req, sha512, sha1);
      deleteTree(cache);
      return size;
   }

   private static long computeStep(long size) {
      long raw = Math.max(SEG_MIN_STEP, Math.min(SEG_MAX_STEP, (size + SEG_TARGET_COUNT - 1) / SEG_TARGET_COUNT));
      // 步长不得让分片数超过 2（极小文件）或为 0
      return Math.max(1L, Math.min(raw, Math.max(1L, size)));
   }

   /** 建/校验断点缓存目录与身份文件；身份不符则清空重建。 */
   private static void prepareCache(Path cache, Request req, long size, long step) throws IOException {
      Path identity = cache.resolve("identity.json");
      boolean compatible = false;
      if (Files.isRegularFile(identity)) {
         try {
            String raw = Files.readString(identity);
            compatible = raw.contains("\"version\":" + CACHE_VERSION)
               && raw.contains("\"size\":" + size)
               && (!notBlank(req.expectedSha512) || raw.contains("\"sha512\":\"" + req.expectedSha512.toLowerCase() + "\""))
               && (!notBlank(req.expectedSha1) || raw.contains("\"sha1\":\"" + req.expectedSha1.toLowerCase() + "\""))
               && raw.contains("\"step\":" + step);
         } catch (Exception ignored) {
            compatible = false;
         }
      }

      if (!compatible) {
         deleteTree(cache);
         Files.createDirectories(cache);
         StringBuilder sb = new StringBuilder("{");
         sb.append("\"version\":").append(CACHE_VERSION);
         sb.append(",\"size\":").append(size);
         sb.append(",\"step\":").append(step);
         if (notBlank(req.expectedSha512)) {
            sb.append(",\"sha512\":\"").append(req.expectedSha512.toLowerCase()).append('"');
         }

         if (notBlank(req.expectedSha1)) {
            sb.append(",\"sha1\":\"").append(req.expectedSha1.toLowerCase()).append('"');
         }

         sb.append('}');
         Files.writeString(identity, sb.toString());
      }
   }

   /** 已有分片字节数（超出预期长度的分片丢弃）。 */
   private static long existingSegmentBytes(Path cache, int index, long expectedLen) {
      Path seg = cache.resolve(index + ".part");
      try {
         if (!Files.isRegularFile(seg)) {
            return 0L;
         }

         long len = Files.size(seg);
         if (len > expectedLen) {
            Files.deleteIfExists(seg);
            return 0L;
         }

         return len;
      } catch (IOException e) {
         return 0L;
      }
   }

   /** 取一个分片（可续传、可换源）。 */
   private static void fetchSegment(Request req, Path cache, int index, long start, long len,
                                    List<String> sources, ModDownloadSource.Pool pool,
                                    SegmentProgress onProgress) throws IOException, InterruptedException {
      Path seg = cache.resolve(index + ".part");
      long offset = Files.isRegularFile(seg) ? Files.size(seg) : 0L;
      if (offset >= len) {
         return;
      }

      IOException last = null;
      int maxTries = sources.size() * 2 + 1;
      for (int attempt = 0; attempt < maxTries; attempt++) {
         checkAbort(req);
         // 每次尝试都重读已写入字节数：上一次尝试可能写了一半才失败，
         // 沿用旧 offset 会让 Range 起点落后于文件长度 → 数据重复/溢出。
         offset = Files.isRegularFile(seg) ? Files.size(seg) : 0L;
         if (offset > len) {
            // 超出预期长度说明上次写坏了，丢弃重来
            Files.deleteIfExists(seg);
            offset = 0L;
         }

         if (offset >= len) {
            return;
         }

         String source = pool.order(sources, len).get(0);
         try {
            long got = fetchRange(req, source, seg, start + offset, start + len - 1, len, offset, onProgress, index);
            pool.observe(source, 0L, 1L, got);
            return;
         } catch (AbortedException ae) {
            throw ae;
         } catch (PermanentException pe) {
            pool.fail(source);
            last = pe;
            // 该源永久失败：从候选里摘掉
            sources = new ArrayList<>(sources);
            sources.remove(source);
            if (sources.isEmpty()) {
               throw last;
            }
         } catch (IOException e) {
            pool.fail(source);
            last = e;
         }
      }

      throw last != null ? last : new IOException("segment " + index + " failed");
   }

   /** 单次 Range 请求。 */
   private static long fetchRange(Request req, String source, Path seg, long from, long to,
                                  long expectedLen, long offset, SegmentProgress onProgress,
                                  int index) throws IOException, InterruptedException {
      long headerStart = System.currentTimeMillis();
      HttpResponse<InputStream> resp = sendWithRedirects(source,
         "bytes=" + from + "-" + to, req, new ArrayList<>(), headerStart);
      long headersMs = System.currentTimeMillis() - headerStart;

      if (resp.statusCode() != 206) {
         cancelQuietly(resp);
         if (resp.statusCode() == 200) {
            // 源不支持 Range：交由上层回退整段 GET
            throw new InvalidContentException("server does not support Range for " + req.fileName);
         }

         throw classifyStatus(resp.statusCode(), req.fileName);
      }

      long bodyStart = System.currentTimeMillis();
      long written = offset;
      AtomicBoolean stop = new AtomicBoolean(false);
      Thread watcher = startAbortWatcher(req, resp, stop);
      try (InputStream in = resp.body(); OutputStream out = Files.newOutputStream(seg,
         java.nio.file.StandardOpenOption.CREATE, java.nio.file.StandardOpenOption.APPEND)) {
         byte[] buf = new byte[32 * 1024];
         int n;
         while ((n = in.read(buf)) > 0) {
            checkAbort(req);
            out.write(buf, 0, n);
            written += n;
            if (written > expectedLen) {
               throw new InvalidContentException("segment overflow " + index);
            }

            onProgress.accept(written);
         }
      } finally {
         stop.set(true);
         watcher.interrupt();
         cancelQuietly(resp);
      }

      if (written < expectedLen) {
         throw new NetworkIdleException("segment " + index + " short read (" + written + "/" + expectedLen + ")");
      }

      if (req.progress != null) {
         // 速率观测由 fetchSegment 统一记账
      }

      return written - offset;
   }

   /** 分片进度回调。 */
   private interface SegmentProgress {
      void accept(long totalInSegment);
   }

   // ---------- 请求与重定向 ----------

   /**
    * 发请求并手动跟随重定向（最多 10 跳）。
    * 每跳都重新校验协议：https 不得降级到 http。
    */
   private static HttpResponse<InputStream> sendWithRedirects(String url, String range, Request req,
                                                              List<String> fallbacks, long headerStart)
      throws IOException, InterruptedException {
      ModDownloadSource.Pool localPool = req.pool != null ? req.pool : new ModDownloadSource.Pool();
      String current = url;
      for (int hop = 0; hop < 10; hop++) {
         checkAbort(req);
         HttpRequest.Builder b = HttpRequest.newBuilder(URI.create(current))
            .header("User-Agent", userAgent())
            .header("Accept-Encoding", "identity")
            .timeout(REQUEST_TIMEOUT)
            .GET();
         if (range != null) {
            b.header("Range", range);
         }

         HttpResponse<InputStream> resp;
         CompletableFuture<HttpResponse<InputStream>> fut =
            client().sendAsync(b.build(), HttpResponse.BodyHandlers.ofInputStream());
         long deadline = System.currentTimeMillis() + adaptiveHeaderTimeout(current, localPool);
         boolean hasAlt = fallbacks != null && !fallbacks.isEmpty();
         while (true) {
            checkAbort(req);
            try {
               long wait = hasAlt ? Math.min(ALT_HEADER_MS, 250L) : 250L;
               resp = fut.get(wait, TimeUnit.MILLISECONDS);
               break;
            } catch (TimeoutException te) {
               if (hasAlt && System.currentTimeMillis() - headerStart >= ALT_HEADER_MS) {
                  fut.cancel(true);
                  throw new NetworkIdleException("header timeout, switching source: " + current);
               }

               if (System.currentTimeMillis() > deadline) {
                  fut.cancel(true);
                  throw new NetworkIdleException("HTTP header timeout for " + current);
               }
            } catch (ExecutionException ee) {
               Throwable cause = ee.getCause() == null ? ee : ee.getCause();
               if (cause instanceof IOException) {
                  throw (IOException) cause;
               }

               throw new IOException(cause.toString());
            }
         }

         int code = resp.statusCode();
         if (code == 301 || code == 302 || code == 303 || code == 307 || code == 308) {
            Optional<String> loc = resp.headers().firstValue("Location");
            cancelQuietly(resp);
            if (!loc.isPresent() || loc.get().isBlank()) {
               throw new IOException("redirect without location: " + current);
            }

            URI next = URI.create(current).resolve(loc.get().trim());
            String nextScheme = next.getScheme() == null ? "" : next.getScheme().toLowerCase(java.util.Locale.ROOT);
            if (!"https".equals(nextScheme) && !"http".equals(nextScheme)) {
               throw new PermanentException("unsafe redirect scheme: " + nextScheme);
            }

            if (current.startsWith("https://") && !"https".equals(nextScheme)) {
               throw new PermanentException("https downgraded to http: " + next);
            }

            current = next.toString();
            continue;
         }

         if (code == 429) {
            cancelQuietly(resp);
            throw new IOException("HTTP 429 for " + req.fileName);
         }

         if (code / 100 == 4) {
            cancelQuietly(resp);
            throw classifyStatus(code, req.fileName);
         }

         if (code / 100 != 2) {
            cancelQuietly(resp);
            throw new IOException("HTTP " + code + " for " + req.fileName);
         }

         return resp;
      }

      throw new IOException("too many redirects: " + req.fileName);
   }

   /**
    * 自适应响应头超时（PCL 同款思路）：源越快给的时间越短，源越慢/越不稳给得越宽松。
    * 无样本时用默认 15s，夹在 [15s, 30s]。
    */
   private static long adaptiveHeaderTimeout(String url, ModDownloadSource.Pool pool) {
      try {
         double headersMs = pool.averageHeadersMs(url);
         if (headersMs <= 0) {
            return HEADER_TIMEOUT_MIN_MS;
         }

         // 预留 3 倍余量，且不低于下限
         long t = (long) (headersMs * 3.0);
         return Math.max(HEADER_TIMEOUT_MIN_MS, Math.min(HEADER_TIMEOUT_MAX_MS, t));
      } catch (Throwable t) {
         return HEADER_TIMEOUT_MIN_MS;
      }
   }

   private static IOException classifyStatus(int code, String fileName) {      if (code == 404 || code == 410) {
         return new PermanentException("HTTP " + code + " for " + fileName);
      }

      // 413/416：源不支持这个文件（多半是体积超限），不是源本身不可用
      if (code == 413 || code == 416) {
         return new SourceIncapableException("HTTP " + code + " for " + fileName);
      }

      return new IOException("HTTP " + code + " for " + fileName);
   }

   /** 取消监视线程：read() 阻塞时也能在 150ms 内掐断。 */
   private static Thread startAbortWatcher(Request req, HttpResponse<InputStream> resp, AtomicBoolean stop) {
      Thread t = new Thread(() -> {
         while (!stop.get()) {
            if (req.shouldAbort.getAsBoolean()) {
               cancelQuietly(resp);
               return;
            }

            try {
               Thread.sleep(ABORT_POLL_MS);
            } catch (InterruptedException ie) {
               return;
            }
         }
      }, "VoxLink-ModSync-CancelWatch");
      t.setDaemon(true);
      t.start();
      return t;
   }

   private static void cancelQuietly(HttpResponse<InputStream> resp) {
      try {
         if (resp != null && resp.body() != null) {
            resp.body().close();
         }
      } catch (Exception ignored) {
      }
   }

   // ---------- 校验与提交 ----------

   private static void verifyAndCommit(Path part, Path target, Request req,
                                       MessageDigest sha512, MessageDigest sha1) throws IOException {
      String actualSha512 = hex(sha512);
      String actualSha1 = hex(sha1);
      if (notBlank(req.expectedSha512)) {
         if (!actualSha512.equalsIgnoreCase(req.expectedSha512)) {
            quietDelete(part);
            throw new InvalidContentException("sha512 mismatch: " + req.fileName);
         }
      } else if (notBlank(req.expectedSha1)) {
         if (!actualSha1.equalsIgnoreCase(req.expectedSha1)) {
            quietDelete(part);
            throw new InvalidContentException("sha1 mismatch: " + req.fileName);
         }
      } else {
         ModSyncLog.warn("no expected hash for {}; skipping verification", req.fileName);
      }

      if (req.expectedSize > 0) {
         long len = Files.size(part);
         if (len != req.expectedSize) {
            quietDelete(part);
            throw new InvalidContentException("size mismatch: got " + len + " want " + req.expectedSize);
         }
      }

      moveWithRetry(part, target);
   }

   /** 校验已有文件；返回 null 表示通过，否则返回原因。 */
   private static String verifyFile(Path file, Request req) {
      try {
         if (req.expectedSize > 0 && Files.size(file) != req.expectedSize) {
            return "size";
         }

         if (!hasAnyHash(req)) {
            return null;
         }

         MessageDigest sha512 = digest("SHA-512");
         MessageDigest sha1 = digest("SHA-1");
         hashInto(file, sha512, sha1);
         if (notBlank(req.expectedSha512)) {
            return hex(sha512).equalsIgnoreCase(req.expectedSha512) ? null : "sha512";
         }

         return hex(sha1).equalsIgnoreCase(req.expectedSha1) ? null : "sha1";
      } catch (Exception e) {
         return "io";
      }
   }

   private static void moveWithRetry(Path part, Path target) throws IOException {
      IOException last = null;
      for (int i = 0; i < 3; i++) {
         try {
            try {
               Files.move(part, target, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException amns) {
               Files.move(part, target, StandardCopyOption.REPLACE_EXISTING);
            }

            return;
         } catch (IOException e) {
            last = e;
            try {
               Thread.sleep(150L << i);
            } catch (InterruptedException ie) {
               Thread.currentThread().interrupt();
               break;
            }
         }
      }

      quietDelete(part);
      throw last != null ? last : new IOException("move failed");
   }

   // ---------- 工具 ----------

   private static void checkSlow(long windowBytes, long windowMs, long remaining, boolean hasAlt, long declared) throws NetworkIdleException {
      if (windowMs <= 0) {
         return;
      }

      double bps = windowBytes * 1000.0 / windowMs;
      boolean large = declared >= SEGMENT_MIN_BYTES;
      if (hasAlt && large && bps < SLOW_LARGE_MIN_BPS) {
         throw new NetworkIdleException("download too slow (" + (long) bps + " B/s), switching source");
      }

      if (hasAlt && !large && bps < SLOW_SMALL_MIN_BPS && remaining != 0) {
         long etaMs = remaining > 0 ? (long) (remaining / Math.max(1.0, bps) * 1000) : Long.MAX_VALUE;
         if (etaMs > SLOW_SMALL_WINDOW_MS) {
            throw new NetworkIdleException("download too slow (" + (long) bps + " B/s), switching source");
         }
      }

      if (windowBytes < 16 * 1024 && windowMs >= SLOW_WARMUP_MS && windowBytes < SLOW_WARMUP_BYTES) {
         throw new NetworkIdleException("download stalled, switching source");
      }
   }

   private static void checkAbort(Request req) throws AbortedException {
      if (req.shouldAbort.getAsBoolean()) {
         throw new AbortedException(req.fileName);
      }
   }

   private static long contentLength(HttpResponse<?> resp) {
      Optional<String> v = resp.headers().firstValue("Content-Length");
      if (!v.isPresent()) {
         return -1L;
      }

      try {
         return Long.parseLong(v.get().trim());
      } catch (NumberFormatException e) {
         return -1L;
      }
   }

   private static MessageDigest digest(String algo) throws IOException {
      try {
         return MessageDigest.getInstance(algo);
      } catch (Exception e) {
         throw new IOException("digest unavailable: " + algo, e);
      }
   }

   private static void hashInto(Path file, MessageDigest sha512, MessageDigest sha1) throws IOException {
      try (InputStream in = Files.newInputStream(file)) {
         byte[] buf = new byte[64 * 1024];
         int n;
         while ((n = in.read(buf)) > 0) {
            sha512.update(buf, 0, n);
            sha1.update(buf, 0, n);
         }
      }
   }

   private static String hex(MessageDigest digest) {
      StringBuilder sb = new StringBuilder(digest.getDigestLength() * 2);
      for (byte b : digest.digest()) {
         sb.append(Character.forDigit(b >> 4 & 15, 16)).append(Character.forDigit(b & 15, 16));
      }

      return sb.toString();
   }

   private static long sum(long[] arr) {
      long s = 0L;
      for (long v : arr) {
         s += v;
      }

      return s;
   }

   private static void clearSegments(Request req) {
      deleteTree(req.targetDir.resolve(req.fileName + ".segments"));
   }

   private static void deleteTree(Path root) {
      if (root == null || !Files.isDirectory(root)) {
         return;
      }

      try (java.util.stream.Stream<Path> walk = Files.walk(root)) {
         walk.sorted(java.util.Comparator.reverseOrder()).forEach(p -> {
            try {
               Files.deleteIfExists(p);
            } catch (IOException ignored) {
            }
         });
      } catch (IOException ignored) {
      }
   }

   private static void quietDelete(Path p) {
      try {
         Files.deleteIfExists(p);
      } catch (IOException ignored) {
      }
   }

   private static String userAgent() {
      String ver;
      try {
         ver = icu.wuhui.voxlink.VoxLinkMod.MOD_VERSION;
      } catch (Exception e) {
         ver = "?";
      }

      return "VoxLink/" + ver + " (modsync)";
   }

   /** 防御性文件名消毒。 */
   private static void ensureSafeFileName(String fileName) throws IOException {
      if (fileName == null || fileName.isBlank()) {
         throw new IOException("unsafe fileName: empty");
      }

      if (fileName.contains("..") || fileName.contains("/") || fileName.contains("\\") || fileName.contains(":")) {
         throw new IOException("unsafe fileName: " + fileName);
      }

      for (int i = 0; i < fileName.length(); i++) {
         char c = fileName.charAt(i);
         if (c < 0x20 || c == 0x7F) {
            throw new IOException("unsafe fileName (control char)");
         }
      }
   }
}
