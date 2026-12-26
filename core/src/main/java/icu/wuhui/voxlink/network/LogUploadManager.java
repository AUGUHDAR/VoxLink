package icu.wuhui.voxlink.network;

import com.google.gson.JsonObject;
import icu.wuhui.voxlink.VoxLinkMod;
import icu.wuhui.voxlink.config.LogUploadState;
import icu.wuhui.voxlink.config.VoxLinkConfig;
import java.io.ByteArrayOutputStream;
import java.io.RandomAccessFile;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.zip.GZIPOutputStream;
import icu.wuhui.voxlink.platform.ChatSink;
import icu.wuhui.voxlink.platform.ClientInfo;
import icu.wuhui.voxlink.platform.ClientThread;
import icu.wuhui.voxlink.platform.Text;

public final class LogUploadManager
{
   private static final long UPLOAD_DELAY_MS = 90L * 1000L;
   private static final long STABLE_WINDOW_MS = 120L * 1000L;
   private static final long ACTIVITY_TIMEOUT_MS = 15L * 1000L;
   private static final long HOST_WAIT_TIMEOUT_MS = 5L * 60L * 1000L;
   // 终局失败快传: 失败现场定格后等 5s 收尾(自动退房/断开信令的日志落盘)即上传, 不再硬等 90s
   private static final long FAILURE_UPLOAD_DELAY_MS = 5L * 1000L;
   // 关游戏兜底: 打洞中途直接退游戏且会话满此时长才视为"放弃型失败样本"补传(秒进秒出不算)
   private static final long MIN_AGE_FOR_QUIT_UPLOAD_MS = 30L * 1000L;
   private static final long SHUTDOWN_UPLOAD_TIMEOUT_MS = 6L * 1000L;
   private static final int MAX_LOG_BYTES = 4 * 1024 * 1024;
   private static final int MAX_ATTEMPTS = 3;
   private static final long RETRY_DELAY_MS = 15_000L;
   private static final String ROUTE_STATUS = "/log/status";
   private static final String ROUTE_UPLOAD = "/log/upload";

   private static final ScheduledExecutorService SCHEDULER = Executors.newSingleThreadScheduledExecutor(r -> {
      Thread t = new Thread(r, "VoxLink-LogUpload");
      t.setDaemon(true);
      return t;
   });

   private static final AtomicReference<String> ACTIVE_CODE = new AtomicReference<>(null);
   private static final AtomicBoolean UPLOADED = new AtomicBoolean(false);
   // 上传单飞: 并发双runUpload时只允许一个真正post, 杜绝重复上传/重复toast
   private static final AtomicBoolean UPLOAD_IN_FLIGHT = new AtomicBoolean(false);
   // 终局失败标志: showConnectFailedFinal 真终态时置位, 触发快传/退房补传/关游戏兜底三条加强路径
   private static volatile boolean failureUploadArmed = false;
   private static volatile ScheduledFuture<?> uploadFuture;
   private static volatile ScheduledFuture<?> pollFuture;
   private static volatile Runnable onUploaded;
   private static volatile String activeCode;
   private static volatile boolean activeIsHost;
   private static volatile long punchStartMs;
   private static volatile long connectedAtMs = 0L;
   private static volatile long lastTransportActivityMs = 0L;
   private static volatile long lastActivityReportMs = 0L;
   private static volatile String role;
   private static volatile HttpClient httpClient;

   static {
      // 关游戏兜底: 失败后玩家直接关游戏(90s 定时器随 JVM 蒸发)是最大丢样本源。
      // 钩子里只对"终局失败"或"满 30s 未连上即退游戏"的会话做一次限时同步上传;
      // 成功会话/已连接会话/主动取消(disarm 已清 code)一律不传, 不占用服务器资源
      try {
         Runtime.getRuntime().addShutdownHook(new Thread(LogUploadManager::uploadOnJvmShutdown, "VoxLink-LogUpload-Shutdown"));
      } catch (Throwable ignored) {
      }
   }

   private LogUploadManager() {}

   public static void arm(String code, boolean isHost)
   {
      String normalized = code == null ? "" : code.trim();
      if (normalized.isEmpty()) {
         return;
      }
      String existing = ACTIVE_CODE.get();
      if (existing != null && uploadFuture != null) {
         uploadFuture.cancel(false);
      }
      if (pollFuture != null) {
         pollFuture.cancel(false);
         pollFuture = null;
      }
      ACTIVE_CODE.set(normalized);
      activeCode = normalized;
      activeIsHost = isHost;
      punchStartMs = System.currentTimeMillis();
      role = isHost ? "host" : "joiner";
      UPLOADED.set(false);
      failureUploadArmed = false;
      connectedAtMs = 0L;
      lastTransportActivityMs = 0L;
      VoxLinkMod.LOGGER.info("[LogUpload] armed code={} role={}", activeCode, role);
      // 房主建房后已见证可直接报；房客等 joinRoom 成功后再报，避免提前打 /log/status 被拒
      if (isHost) {
         reportStatus();
      }
      if (uploadFuture != null) {
         uploadFuture.cancel(false);
      }
      // 两端各自计时2分钟; host从建房改到真正开打(punch_info)才起算(见schedulePunchUpload),
      // 否则host建房间比joiner进房早, 上传永远早于joiner; host额外保留"对手已上传立即传"快路径
      if (!activeIsHost) {
         uploadFuture = SCHEDULER.schedule(LogUploadManager::runUpload, UPLOAD_DELAY_MS, TimeUnit.MILLISECONDS);
      }
      if (isHost) {
         pollFuture = SCHEDULER.schedule(LogUploadManager::pollOpponentUploaded, 5L, TimeUnit.SECONDS);
      }
   }

   public static void schedulePunchUpload()
   {
      if (!activeIsHost || UPLOADED.get()) {
         return;
      }
      // 房主自身仍在稳定连接中时，新玩家进房打洞不得重置上传计时器。
      //
      // 旧实现只在「已稳定 120s 后」才拦截，于是房主连上但不足 2 分钟时
      // 来个新玩家就会把计时器重置，把这段本来成功的会话当成失败样本上传。
      // 判据改成"当下是否仍在稳定连接"：只要还连着且已过稳定窗，就与本次打洞无关。
      long now = System.currentTimeMillis();
      if (connectedAtMs > 0L && now - connectedAtMs >= STABLE_WINDOW_MS
         && now - lastTransportActivityMs <= ACTIVITY_TIMEOUT_MS) {
         return;
      }
      if (uploadFuture != null) {
         uploadFuture.cancel(false);
      }
      punchStartMs = now;
      uploadFuture = SCHEDULER.schedule(LogUploadManager::runUpload, UPLOAD_DELAY_MS, TimeUnit.MILLISECONDS);
      // 成功连接时disarm会取消轮询; 新joiner进房重打时恢复"对手已传→1秒跟上"快路径
      if (pollFuture != null) {
         pollFuture.cancel(false);
      }
      pollFuture = SCHEDULER.schedule(LogUploadManager::pollOpponentUploaded, 5L, TimeUnit.SECONDS);
      VoxLinkMod.LOGGER.info("[LogUpload] host punch started, upload timer re-armed from now");
   }

   // 连接成功事件: 不再直接取消上传——连上后短时间内掉线仍属失败, 需要日志诊断
   public static void onConnected()
   {
      connectedAtMs = System.currentTimeMillis();
      lastTransportActivityMs = connectedAtMs;
   }

   // 数据面收到对端包即视为活跃(内部节流1s, receiveLoop每包调用开销可忽略)
   public static void onTransportActivity()
   {
      long now = System.currentTimeMillis();
      if (now - lastActivityReportMs >= 1000L) {
         lastActivityReportMs = now;
         lastTransportActivityMs = now;
      }
   }

   // 断链事件：按结局分级上传（2026-12-01 用户裁决）。
   //
   // 策略：坏的必传、好的少量采样。
   //   - 稳定窗内断链（<120s）        → 失败样本，立即上传
   //   - 稳定窗后因链路异常断（判死）  → 失败样本，立即上传
   //   - 稳定窗后正常退出（玩家自己走）→ 成功样本，按 1/5 采样上传
   //
   // 为什么成功也传一部分：成功样本是"怎么会好用"的唯一证据，
  // 全丢就只能看到失败，无法对比。采样率必须低，否则会淹没失败样本。
   private static final int STABLE_SUCCESS_SAMPLE_EVERY = 5;
   private static final java.util.concurrent.atomic.AtomicInteger STABLE_SUCCESS_COUNTER =
      new java.util.concurrent.atomic.AtomicInteger(0);

   public static void onDisconnected()
   {
      if (connectedAtMs > 0L && !UPLOADED.get()) {
         long stayed = System.currentTimeMillis() - connectedAtMs;
         boolean unstable = stayed < STABLE_WINDOW_MS;
         // 稳定后退房：判成功样本，只在采样命中时上传
         if (!unstable && !failureUploadArmed) {
            int n = STABLE_SUCCESS_COUNTER.incrementAndGet();
            if (n % STABLE_SUCCESS_SAMPLE_EVERY != 0) {
               connectedAtMs = 0L;
               return;
            }
            VoxLinkMod.LOGGER.info("[LogUpload] stable session ended, sampling success log ({} / {})",
               n, STABLE_SUCCESS_SAMPLE_EVERY);
         } else {
            VoxLinkMod.LOGGER.info("[LogUpload] link dropped inside stable window, upload now");
         }
         if (uploadFuture != null) {
            uploadFuture.cancel(false);
         }
         uploadFuture = SCHEDULER.schedule(LogUploadManager::runUpload, 1L, TimeUnit.SECONDS);
      }
      connectedAtMs = 0L;
   }

   // 链路判死(单向死/静默超时): 与 onDisconnected 同权, 无条件快传
   public static void onLinkDead()
   {
      if (activeCode == null || UPLOADED.get()) {
         return;
      }
      if (uploadFuture != null) {
         uploadFuture.cancel(false);
      }
      uploadFuture = SCHEDULER.schedule(LogUploadManager::runUpload, 1L, TimeUnit.SECONDS);
      VoxLinkMod.LOGGER.info("[LogUpload] link dead captured, upload now");
   }

   // 终局失败事件(showConnectFailedFinal 真终态): 失败样本 5s 后快传, 不再硬等 90s。
   // 2026-10-05 移除稳定窗口拦截: 连接屏阶段失败无条件传(半开案修复)
   public static void onTerminalFailure()
   {
      if (activeCode == null || UPLOADED.get() || failureUploadArmed) {
         return;
      }
      failureUploadArmed = true;
      if (uploadFuture != null) {
         uploadFuture.cancel(false);
      }
      uploadFuture = SCHEDULER.schedule(LogUploadManager::runUpload, FAILURE_UPLOAD_DELAY_MS, TimeUnit.MILLISECONDS);
      VoxLinkMod.LOGGER.info("[LogUpload] terminal failure captured, upload in {}ms", FAILURE_UPLOAD_DELAY_MS);
   }

   private static void pollOpponentUploaded()
   {
      if (pollFuture == null) {
         return;
      }
      String code = activeCode;
      if (code == null || UPLOADED.get()) {
         return;
      }
      // 本端已连接且稳定时, 不因对端(可能是无关玩家的失败样本)上传而跟着上传
      if (connectedAtMs > 0L && System.currentTimeMillis() - connectedAtMs >= STABLE_WINDOW_MS) {
         if (pollFuture != null) {
            pollFuture.cancel(false);
            pollFuture = null;
         }
         return;
      }
      if (System.currentTimeMillis() - punchStartMs > HOST_WAIT_TIMEOUT_MS) {
         VoxLinkMod.LOGGER.info("[LogUpload] host wait timeout, upload anyway");
         rescheduleUploadNow();
         return;
      }
      JsonObject body = new JsonObject();
      body.addProperty("code", code);
      body.addProperty("role", role);
      body.addProperty("enabled", LogUploadState.isLogUploadEnabled());
      body.addProperty("query", true);
      postOnce(ROUTE_STATUS, body).thenAccept(response -> {
         if (pollFuture == null) {
            return;
         }
         boolean opponentUploaded = false;
         if (response != null && response.success && response.data != null && response.data.has("opponent")) {
            JsonObject opp = response.data.getAsJsonObject("opponent");
            opponentUploaded = opp.has("uploaded") && opp.get("uploaded").getAsBoolean();
         }
         if (opponentUploaded) {
            VoxLinkMod.LOGGER.info("[LogUpload] opponent uploaded, host upload now");
            rescheduleUploadNow();
         } else {
            pollFuture = SCHEDULER.schedule(LogUploadManager::pollOpponentUploaded, 5L, TimeUnit.SECONDS);
         }
      });
   }

   // 覆盖调度前必须先取消旧任务, 避免双runUpload并发
   private static void rescheduleUploadNow()
   {
      if (uploadFuture != null) {
         uploadFuture.cancel(false);
      }
      uploadFuture = SCHEDULER.schedule(LogUploadManager::runUpload, 1L, TimeUnit.MILLISECONDS);
   }

   public static void disarm()
   {
      // 终局失败后玩家退出加入界面: 失败样本已经完整, 立即补传而不是随 disarm 丢弃
      // (主动取消未失败时 failureUploadArmed=false, 行为不变: 纯取消不上传)
      boolean flushFailure = failureUploadArmed && !UPLOADED.get() && ACTIVE_CODE.get() != null;
      if (uploadFuture != null) {
         uploadFuture.cancel(false);
         uploadFuture = null;
      }
      if (pollFuture != null) {
         pollFuture.cancel(false);
         pollFuture = null;
      }
      ACTIVE_CODE.set(null);
      if (flushFailure && LogUploadState.isLogUploadEnabled()) {
         ACTIVE_CODE.set(activeCode);
         uploadFuture = SCHEDULER.schedule(LogUploadManager::runUpload, 200L, TimeUnit.MILLISECONDS);
         VoxLinkMod.LOGGER.info("[LogUpload] left room after terminal failure, flush log now");
      }
   }

   public static void setOnUploaded(Runnable callback)
   {
      onUploaded = callback;
   }

   public static boolean isUploadFinished()
   {
      return UPLOADED.get();
   }

   private static void notifyUploadedInChat()
   {
      // 纯 UI 通道: 无头/未注入时 chatSink 降级 no-op, 不抛异常不阻断上传链路
      ClientThread.runOnClientThread(() -> ChatSink.chat(Text.translatable("voxlink.log_upload.uploaded")));
   }

   public static void reportStatus()
   {
      boolean enabled = LogUploadState.isLogUploadEnabled();
      JsonObject body = new JsonObject();
      body.addProperty("code", activeCode);
      body.addProperty("role", role);
      body.addProperty("enabled", enabled);
      postOnce(ROUTE_STATUS, body).thenAccept(response -> {
         if (!response.success) {
            VoxLinkMod.LOGGER.warn("[LogUpload] status report failed: {}", response.error);
         }
      });
   }

   private static void runUpload()
   {
      String code = activeCode;
      if (code == null || !ACTIVE_CODE.get().equals(code)) {
         return;
      }
      if (!LogUploadState.isLogUploadEnabled()) {
         VoxLinkMod.LOGGER.info("[LogUpload] skipped, upload disabled by player");
         return;
      }
      if (UPLOADED.get()) {
         return;
      }
      if (connectedAtMs > 0L) {
         long now = System.currentTimeMillis();
         if (now - lastTransportActivityMs > ACTIVITY_TIMEOUT_MS) {
            // 数据面已静默: 连上但链路死了, 属失败, 立即上传
            VoxLinkMod.LOGGER.info("[LogUpload] transport silent after connect, upload now");
         } else if (now - connectedAtMs < STABLE_WINDOW_MS) {
            // 连接仍在稳定窗口内: 顺延复查, 稳定超窗口=成功不上传
            // 先取消旧 future, 再排新 future, 避免双 runUpload 并发
            if (uploadFuture != null) {
               uploadFuture.cancel(false);
            }
            uploadFuture = SCHEDULER.schedule(LogUploadManager::runUpload, 15L, TimeUnit.SECONDS);
            return;
         } else {
            VoxLinkMod.LOGGER.info("[LogUpload] connection stable, skip upload");
            return;
         }
      }
      uploadWithRetry(code, MAX_ATTEMPTS);
   }

   private static void uploadWithRetry(String code, int attemptsLeft)
   {
      String cur = ACTIVE_CODE.get();
      if (cur == null || !cur.equals(code)) {
         // 已 disarm（取消加入/离开房间）：在途重试不得再上传，否则玩家取消后日志仍会冒出来
         return;
      }
      if (!UPLOAD_IN_FLIGHT.compareAndSet(false, true)) {
         // 修复: 之前直接 return 放弃, 可能永久失败; 改为 15s 后重试, 防重入
         VoxLinkMod.LOGGER.info("[LogUpload] upload already in flight, retry in 15s");
         if (uploadFuture != null) {
            uploadFuture.cancel(false);
         }
         uploadFuture = SCHEDULER.schedule(() -> uploadWithRetry(code, attemptsLeft), RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
         return;
      }
      byte[] payload = buildPayload();
      if (payload == null) {
         UPLOAD_IN_FLIGHT.set(false);
         return;
      }
      CompletableFuture<SignalingClient.ApiResponse> upload = postBytes(ROUTE_UPLOAD, payload, code)
         .orTimeout(90L, TimeUnit.SECONDS);
      upload.whenComplete((response, ex) -> {
         UPLOAD_IN_FLIGHT.set(false);
         if (ex != null) {
            Throwable root = ex.getCause() != null ? ex.getCause() : ex;
            String why = root instanceof java.util.concurrent.TimeoutException ? "timeout" : String.valueOf(root);
            if (attemptsLeft > 1) {
               VoxLinkMod.LOGGER.warn("[LogUpload] upload error ({}), retrying {} left", why, attemptsLeft - 1);
               SCHEDULER.schedule(() -> uploadWithRetry(code, attemptsLeft - 1), RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
            } else {
               VoxLinkMod.LOGGER.warn("[LogUpload] upload gave up, error={}", why);
            }
            return;
         }
         if (response != null && response.success) {
            VoxLinkMod.LOGGER.info("[LogUpload] uploaded code={} role={} size={}", code, role, payload.length);
            UPLOADED.set(true);
            Runnable cb = onUploaded;
            if (cb != null) {
               cb.run();
            }
            notifyUploadedInChat();
         } else if (attemptsLeft > 1) {
            VoxLinkMod.LOGGER.warn("[LogUpload] upload failed ({}), retrying {} left", response.error, attemptsLeft - 1);
            SCHEDULER.schedule(() -> uploadWithRetry(code, attemptsLeft - 1), RETRY_DELAY_MS, TimeUnit.MILLISECONDS);
         } else {
            VoxLinkMod.LOGGER.warn("[LogUpload] upload gave up, error={}", response.error);
         }
      });
   }

   // JVM 退出兜底上传: 限时同步, 任何异常都必须吞掉(不能阻断关游戏)
   private static void uploadOnJvmShutdown()
   {
      try {
         String code = ACTIVE_CODE.get();
         if (code == null || code.isEmpty() || UPLOADED.get() || UPLOAD_IN_FLIGHT.get()) {
            return;
         }
         if (!LogUploadState.isLogUploadEnabled()) {
            return;
         }
         // 已连接的会话(无论是否过稳定窗口)视为正常使用, 关游戏不传
         if (connectedAtMs > 0L) {
            return;
         }
         long now = System.currentTimeMillis();
         boolean failed = failureUploadArmed;
         boolean abandoned = now - punchStartMs >= MIN_AGE_FOR_QUIT_UPLOAD_MS;
         if (!failed && !abandoned) {
            return;
         }
         byte[] payload = buildPayload();
         if (payload == null) {
            return;
         }
         UPLOAD_IN_FLIGHT.set(true);
         uploadSyncBeforeExit(code, payload, failed ? "failed" : "unfinished");
      } catch (Throwable ignored) {
      }
   }

   private static void uploadSyncBeforeExit(String code, byte[] payload, String cause)
   {
      try {
         String url = buildUrl(ROUTE_UPLOAD);
         // ClientInfo 未注入时返回 "", 保证无头(关游戏兜底钩子)路径绝不抛异常
         String playerName = ClientInfo.userName();
         long durationMs = Math.max(0L, System.currentTimeMillis() - punchStartMs);
         HttpRequest request = HttpRequest.newBuilder()
            .uri(URI.create(url))
            .header("Content-Type", "application/octet-stream")
            .header("Accept", "application/json")
            .header("User-Agent", "Mozilla/5.0 (Java) VoxLink/" + VoxLinkMod.MOD_VERSION)
            .header("X-VoxLink-Version", VoxLinkMod.MOD_VERSION)
            .header("X-Log-Sha256", sha256(payload))
            .header("X-Log-Role", role == null ? "" : role)
            .header("X-Log-Code", code)
            .header("X-Log-Name", playerName)
            .header("X-Log-Version", VoxLinkMod.MOD_VERSION)
            .header("X-Log-Client-Type", "mod")
            .header("X-Log-Duration-Ms", String.valueOf(durationMs))
            .timeout(Duration.ofMillis(SHUTDOWN_UPLOAD_TIMEOUT_MS))
            .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
            .build();
         HttpClient shutdownClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(Math.min(SHUTDOWN_UPLOAD_TIMEOUT_MS, 4000L)))
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
         HttpResponse<String> response = shutdownClient.send(request, HttpResponse.BodyHandlers.ofString());
         if (response.statusCode() == 200) {
            UPLOADED.set(true);
            VoxLinkMod.LOGGER.info("[LogUpload] shutdown upload ok ({} session, {} bytes)", cause, payload.length);
         } else {
            VoxLinkMod.LOGGER.warn("[LogUpload] shutdown upload rejected: HTTP {}", response.statusCode());
         }
      } catch (Exception e) {
         VoxLinkMod.LOGGER.warn("[LogUpload] shutdown upload failed: {}", e.getMessage());
      }
   }

   private static byte[] buildPayload()
   {
      try {
         byte[] raw = readLogTail();
         if (raw == null || raw.length == 0) {
            VoxLinkMod.LOGGER.info("[LogUpload] no log content, skip");
            return null;
         }
         ByteArrayOutputStream bos = new ByteArrayOutputStream();
         try (GZIPOutputStream gz = new GZIPOutputStream(bos)) {
            gz.write(raw);
         }
         return bos.toByteArray();
      } catch (Exception e) {
         VoxLinkMod.LOGGER.warn("[LogUpload] gzip failed: {}", e.getMessage());
         return null;
      }
   }

   private static byte[] readLogTail()
   {
      try {
         java.io.File logFile = new java.io.File(ClientInfo.gameDir(), "logs/latest.log");
         if (!logFile.isFile()) {
            VoxLinkMod.LOGGER.info("[LogUpload] latest.log missing, skip");
            return null;
         }
         long length = logFile.length();
         if (length <= 0) {
            return new byte[0];
         }
         long offset = Math.max(0, length - MAX_LOG_BYTES);
         byte[] data;
         try (RandomAccessFile raf = new RandomAccessFile(logFile, "r")) {
            raf.seek(offset);
            data = new byte[(int) (length - offset)];
            raf.readFully(data);
         }
         return normalizeToUtf8(data);
      } catch (Exception e) {
         VoxLinkMod.LOGGER.warn("[LogUpload] read latest.log failed: {}", e.getMessage());
         return null;
      }
   }

   /// 把日志字节规整成 UTF-8 再上传。
   ///
   /// MC 默认 log4j 用「平台默认编码」写 latest.log：Windows 中文系统就是 GBK。
   /// 服务端按原字节存取、页面按 UTF-8 显示，于是线上中文全是 `????`——
   /// 这直接导致日志里最有价值的中文状态行（如「已连接」「桥断开」）无法检索。
   /// 已经是合法 UTF-8 的字节原样返回，避免二次转换破坏非中文内容。
   private static byte[] normalizeToUtf8(byte[] raw)
   {
      if (raw == null || raw.length == 0) {
         return raw;
      }
      // 先判是否已是合法 UTF-8（严格解码，失败即认为不是 UTF-8）
      try {
         StandardCharsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(raw));
         return raw;
      } catch (java.nio.charset.CharacterCodingException notUtf8) {
         // 不是 UTF-8：按平台默认编码（Windows=GBK）解码，再统一转 UTF-8。
         // 截断点可能切在多字节字符中间，用 REPLACE 容错，不能因此整份丢弃。
         String text = new String(raw, java.nio.charset.Charset.defaultCharset());
         VoxLinkMod.LOGGER.info("[LogUpload] log is not UTF-8, transcoded from {} for upload",
            java.nio.charset.Charset.defaultCharset().name());
         return text.getBytes(StandardCharsets.UTF_8);
      }
   }

   private static CompletableFuture<SignalingClient.ApiResponse> postOnce(String path, JsonObject body)
   {
      return postJson(path, body).thenApply(LogUploadManager::parseResponse);
   }

   private static CompletableFuture<HttpResponse<String>> postJson(String path, JsonObject body)
   {
      String url = buildUrl(path);
      HttpRequest request = HttpRequest.newBuilder()
         .uri(URI.create(url))
         .header("Content-Type", "application/json")
         .header("Accept", "application/json")
         .header("User-Agent", "Mozilla/5.0 (Java) VoxLink/" + VoxLinkMod.MOD_VERSION)
         .header("X-VoxLink-Version", VoxLinkMod.MOD_VERSION)
         .timeout(Duration.ofMillis(client().connectTimeout().orElse(Duration.ofSeconds(10)).toMillis()))
         .POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
         .build();
      return client().sendAsync(request, HttpResponse.BodyHandlers.ofString());
   }

   private static CompletableFuture<SignalingClient.ApiResponse> postBytes(String path, byte[] payload, String code)
   {
      String url = buildUrl(path);
      String sha = sha256(payload);
      long durationMs = Math.max(0, System.currentTimeMillis() - punchStartMs);
      String playerName = ClientInfo.userName();
      HttpRequest request = HttpRequest.newBuilder()
         .uri(URI.create(url))
         .header("Content-Type", "application/octet-stream")
         .header("Accept", "application/json")
         .header("User-Agent", "Mozilla/5.0 (Java) VoxLink/" + VoxLinkMod.MOD_VERSION)
         .header("X-VoxLink-Version", VoxLinkMod.MOD_VERSION)
         .header("X-Log-Sha256", sha)
         .header("X-Log-Role", role)
         .header("X-Log-Code", code)
         .header("X-Log-Name", playerName == null ? "" : playerName)
         .header("X-Log-Version", VoxLinkMod.MOD_VERSION)
         .header("X-Log-Client-Type", "mod")
         .header("X-Log-Duration-Ms", String.valueOf(durationMs))
         .timeout(Duration.ofMillis(client().connectTimeout().orElse(Duration.ofSeconds(10)).toMillis()))
         .POST(HttpRequest.BodyPublishers.ofByteArray(payload))
         .build();
      return client().sendAsync(request, HttpResponse.BodyHandlers.ofString()).thenApply(LogUploadManager::parseResponse);
   }

   private static SignalingClient.ApiResponse parseResponse(HttpResponse<String> response)
   {
      int status = response.statusCode();
      if (status == 200) {
         return SignalingClient.ApiResponse.fromHttpResponse(status, response.body());
      }
      if (status == 429) {
         return new SignalingClient.ApiResponse(false, "RATE_LIMITED", "RATE_LIMITED", null, -1, 15);
      }
      SignalingClient.ApiResponse parsed = SignalingClient.ApiResponse.tryParseError(response.body());
      return parsed != null ? parsed : new SignalingClient.ApiResponse(false, "SERVER_" + status, "SERVER_" + status, null);
   }

   private static String buildUrl(String path)
   {
      VoxLinkConfig config = VoxLinkMod.getConfig();
      String url = config.getServerUrl();
      if (url == null || url.isBlank()) {
         return path;
      }
      String base = url.contains("route=") ? url : url.replaceAll("/+$", "") + "/?route=";
      return base + path;
   }

   private static HttpClient client()
   {
      HttpClient c = httpClient;
      if (c == null) {
         VoxLinkConfig config = VoxLinkMod.getConfig();
         c = HttpClient.newBuilder()
            .connectTimeout(Duration.ofMillis(config.getConnectionTimeout()))
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();
         httpClient = c;
      }
      return c;
   }

   private static String sha256(byte[] data)
   {
      try {
         MessageDigest md = MessageDigest.getInstance("SHA-256");
         byte[] digest = md.digest(data);
         StringBuilder sb = new StringBuilder(64);
         for (byte b : digest) {
            sb.append(Character.forDigit((b >> 4) & 0xF, 16)).append(Character.forDigit(b & 0xF, 16));
         }
         return sb.toString();
      } catch (Exception e) {
         return "";
      }
   }
}
