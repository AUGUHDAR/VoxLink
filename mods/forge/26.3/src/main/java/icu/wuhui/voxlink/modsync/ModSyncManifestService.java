package icu.wuhui.voxlink.modsync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import icu.wuhui.voxlink.VoxLinkMod;
import icu.wuhui.voxlink.room.RoomInfo;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 房主侧：解析本地 mods → Modrinth 批量反查 → 构建两档清单（必装闭包 / 全部可识别）
 * 缓存到本地磁盘（按 mods 状态哈希键，跨房间复用）；不再建房即上报。
 * 房客按需经信号 mods_request 请求时，从本地缓存应答（缓存未命中则现场构建）。
 * 全程异步、失败静默降级（房间照常可用）。
 */
public final class ModSyncManifestService {
   private static final ExecutorService EXECUTOR = Executors.newSingleThreadExecutor(r -> {
      Thread t = new Thread(r, "VoxLink-ModSync-Host");
      t.setDaemon(true);
      return t;
   });
   /** 上传专用单线程：与清单构建解耦，上传再慢也不阻塞房客请求应答。 */
   private static final ExecutorService TURN_UPLOAD = Executors.newSingleThreadExecutor(r -> {
      Thread t = new Thread(r, "VoxLink-ModSync-TurnUpload");
      t.setDaemon(true);
      return t;
   });
   private static final AtomicBoolean RUNNING = new AtomicBoolean(false);
   /** 依赖闭包最大深度（防脏元数据成环/超深；visited 已防环，此为双保险）。 */
   private static final int MAX_DEP_DEPTH = 8;
   /** unknownMods 清单上限（信令单条消息 48KB 上限，1024 个 jar 文件名可能撑爆）。 */
   private static final int UNKNOWN_MODS_CAP = 192;
   /** scope 取值：仅必装闭包 / 房主全部 MR 可识别模组。 */
   public static final String SCOPE_REQUIRED = "required";
   public static final String SCOPE_ALL = "all";

   private ModSyncManifestService() {
   }

   /** 房主创建房间成功后的入口：确保本地缓存已构建（异步），不再上报服务器。 */
   public static void onRoomCreated(RoomInfo room) {
      EXECUTOR.execute(() -> {
         try {
            ensureCache();
         } catch (Throwable t) {
            ModSyncLog.warn("local manifest cache build failed: {}", t.toString());
         }
      });
   }

   /**
    * 房主收到房客的按需请求（信号 mods_request）：从本地缓存取对应档清单
    * （未命中现场构建）→ POST /room/mods/answer 回服务器。
    */
   public static void onModsRequest(JsonObject data) {
      if (!VoxLinkMod.getConfig().isHostModSyncPublish()) {
         ModSyncLog.info("host mod-sync disabled, ignore mods_request");
         return;
      }
      String requestId = data.has("requestId") && data.get("requestId").isJsonPrimitive()
         ? data.get("requestId").getAsString() : "";
      String scope = data.has("scope") && data.get("scope").isJsonPrimitive()
         ? data.get("scope").getAsString() : SCOPE_REQUIRED;
      if (requestId.isEmpty()) {
         return;
      }
      if (!SCOPE_ALL.equals(scope)) {
         scope = SCOPE_REQUIRED;
      }

      RoomInfo room = VoxLinkMod.getRoomManager() != null ? VoxLinkMod.getRoomManager().getCurrentRoom() : null;
      if (room == null || room.getCode() == null || room.getCode().isEmpty() || room.getToken() == null || room.getToken().isEmpty()) {
         ModSyncLog.warn("mods_request {} ignored (not hosting)", requestId);
         return;
      }
      final RoomInfo hostRoom = room;
      final String reqId = requestId;
      final String reqScope = scope;
      EXECUTOR.execute(() -> {
         try {
            JsonObject manifest = ensureCache().getAsJsonObject(reqScope);
            var resp = VoxLinkMod.getSignalingClient()
               .answerRoomMods(hostRoom.getCode(), hostRoom.getToken(), reqId, reqScope, manifest)
               .get(20L, TimeUnit.SECONDS);
            ModSyncLog.info("mods_request {} ({}) answered, success={}", new Object[]{reqId, reqScope, resp.success});
         } catch (Throwable t) {
            ModSyncLog.warn("answer mods_request {} failed: {}", new Object[]{reqId, t.toString()});
         }
      });
   }

   /**
    * 房主响应房客的按需索要（信令 mods_fetch_request）。
    *
    * 懒上传：只有房客真的下不动（慢/超时/查不到）时才传，零浪费带宽。
    * 上传成功后回 mods_fetch_done 让房客立即重试；失败也回执，房客据此放弃。
    */
   public static void onFetchRequest(JsonObject data) {
      String sha1 = data.has("sha1") && data.get("sha1").isJsonPrimitive()
         ? data.get("sha1").getAsString().toLowerCase(java.util.Locale.ROOT) : "";
      if (sha1.length() != 40) {
         return;
      }

      RoomInfo room = VoxLinkMod.getRoomManager() != null ? VoxLinkMod.getRoomManager().getCurrentRoom() : null;
      if (room == null || room.getCode() == null || room.getCode().isEmpty()) {
         return;
      }
      final RoomInfo hostRoom = room;
      final String want = sha1;

      // 独立线程：上传可能几十秒，不能饿死清单应答
      TURN_UPLOAD.execute(() -> {
         boolean ok = false;
         try {
            String base = resolveTurnBase();
            if (base != null) {
               ok = TurnModsClient.serveFetchRequest(base, hostRoom.getCode(), want);
            }
         } catch (Throwable t) {
            ModSyncLog.warn("fetch request {} failed: {}", new Object[]{want.substring(0, 8), t.toString()});
         }

         try {
            var sc = VoxLinkMod.getSignalingClient();
            if (sc != null) {
               JsonObject payload = new JsonObject();
               payload.addProperty("sha1", want);
               payload.addProperty("ok", ok);
               sc.sendSignal(hostRoom.getCode(), hostRoom.getToken(), true, "mods_fetch_done", payload, "all");
            }
         } catch (Throwable t) {
            ModSyncLog.warn("fetch done signal failed: {}", t.toString());
         }
      });
   }

   // ---------- 本地缓存 ----------
   /** 内存缓存：mods 状态哈希 → 两档清单。 */
   private static volatile String cachedStateHash = null;
   private static volatile JsonObject cachedManifests = null;

   /** 确保本地缓存可用（状态哈希命中直接复用；否则构建并落盘）。 */
   private static JsonObject ensureCache() throws Exception {
      String stateHash = computeStateHash();
      JsonObject mem = cachedManifests;
      if (mem != null && stateHash.equals(cachedStateHash)) {
         return mem;
      }

      JsonObject disk = readDiskCache(stateHash);
      if (disk != null) {
         cachedStateHash = stateHash;
         cachedManifests = disk;
         ModSyncLog.info("manifest cache hit (state {})", stateHash);
         return disk;
      }

      JsonObject built = buildBothManifests(stateHash);
      // MR 反查零命中守卫：有 jar 但两档 mods 全空 ⇒ 大概率构建时 api.modrinth.com 整体不可达，
      // 绝不落盘/进内存——否则坏清单被 stateHash 永久复用，房客永远"无法自动下载"。
      // 不缓存 ⇒ 下一次 mods_request 现场重试构建，网络恢复即自愈。
      int jarCount = built.has("jarCount") && built.get("jarCount").isJsonPrimitive()
         ? built.get("jarCount").getAsInt() : 0;
      if (jarCount > 0
         && built.getAsJsonObject("required").getAsJsonArray("mods").size() == 0
         && built.getAsJsonObject("all").getAsJsonArray("mods").size() == 0) {
         ModSyncLog.warn("MR zero-hit for {} jars, skip caching (modrinth unreachable?), rebuild on next request", jarCount);
         return built;
      }
      // 部分块失败产出的清单已标 incomplete：同样不落盘，避免残缺清单被 stateHash 永久复用
      if (built.has("incomplete") && built.get("incomplete").getAsBoolean()) {
         ModSyncLog.warn("incomplete manifest (partial Modrinth failure), skip caching, rebuild on next request");
         return built;
      }
      
      cachedStateHash = stateHash;
      cachedManifests = built;
      writeDiskCache(stateHash, built);
      return built;
   }

   /** mods 状态哈希：全部 jar 的 sha1 排序后再 sha1。内容变则缓存键变。
    *  走 {@link ModSyncHashCache}：size+mtime 命中时零 IO，二次建房几乎瞬时。 */
   private static String computeStateHash() throws Exception {
      List<Path> jars = ModSyncFileHasher.listModJars();
      List<String> sha1s = new ArrayList<>();
      for (Path jar : jars) {
         String s = ModSyncHashCache.sha1(jar);
         if (s != null && !s.isEmpty()) {
            sha1s.add(s);
         }
      }
      java.util.Collections.sort(sha1s);
      return ModSyncFileHasher.sha1OfBytes(String.join("\n", sha1s).getBytes(java.nio.charset.StandardCharsets.UTF_8));
   }

   private static Path cacheFile() {
      return ModSyncEnv.getCacheFile();
   }

   private static JsonObject readDiskCache(String stateHash) {
      try {
         Path f = cacheFile();
         if (!Files.isRegularFile(f)) {
            return null;
         }
         JsonObject root = com.google.gson.JsonParser
            .parseString(Files.readString(f, java.nio.charset.StandardCharsets.UTF_8)).getAsJsonObject();
         if (!stateHash.equals(root.has("stateHash") && root.get("stateHash").isJsonPrimitive()
            ? root.get("stateHash").getAsString() : "")) {
            return null;
         }
         if (root.has("required") && root.get("required").isJsonObject()
            && root.has("all") && root.get("all").isJsonObject()) {
            // 历史坏缓存防御：两档 mods 全空=当年 MR 不可达时落盘的残废清单（jarCount 守卫
            // 上线前写入）。丢弃重建：网络已恢复则直接出好清单，仍不可达则构建侧守卫不落盘。
            if (root.getAsJsonObject("required").getAsJsonArray("mods").size() == 0
               && root.getAsJsonObject("all").getAsJsonArray("mods").size() == 0) {
               ModSyncLog.warn("disk cache has empty mods (legacy zero-hit?), discard and rebuild");
               return null;
            }
            
            return root;
         }
         return null;
      } catch (Throwable t) {
         return null;
      }
   }

   private static void writeDiskCache(String stateHash, JsonObject manifests) {
      try {
         manifests.addProperty("stateHash", stateHash);
         manifests.addProperty("builtAt", System.currentTimeMillis() / 1000L);
         Path f = cacheFile();
         if (f.getParent() != null) {
            Files.createDirectories(f.getParent());
         }
         Path tmp = f.resolveSibling(f.getFileName().toString() + ".tmp");
         Files.writeString(tmp, manifests.toString(), java.nio.charset.StandardCharsets.UTF_8);
         Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (Throwable t) {
         ModSyncLog.warn("manifest cache write failed: {}", t.toString());
      }
   }

   // ---------- 构建 ----------

   /**
    * 一次扫描构建两档清单：
    *   required = 以"客户端必装"为根、沿 required 依赖走闭包（1.1.2 起的语义，已修
    *              元数据查询漏掉自有 mod project_id 导致根集恒空的缺陷）；
    *   all      = 房主全部 MR 可识别模组（server-only 除外），不区分 client_side。
    */
   private static JsonObject buildBothManifests(String stateHash) throws Exception {
      long start = System.currentTimeMillis();
      JsonObject required = emptyManifest();
      JsonObject all = emptyManifest();
      JsonObject out = new JsonObject();
      out.add("required", required);
      out.add("all", all);

      List<Path> jars = ModSyncFileHasher.listModJars();
      if (jars.isEmpty()) {
         ModSyncLog.info("no local mods, manifests built in {}ms", System.currentTimeMillis() - start);
         return out;
      }

      // 1) 本地 jar 的 sha1 → MR 版本对象（识别哪些本地文件在 Modrinth 上）
      //    哈希走 size+mtime 快照缓存，二次构建几乎零 IO。
      Map<String, String> sha1ToJarName = new LinkedHashMap<>();
      Map<String, Path> sha1ToJarPath = new LinkedHashMap<>();
      List<String> sha1List = new ArrayList<>();
      for (Path jar : jars) {
         String sha1 = ModSyncHashCache.sha1(jar);
         if (sha1 != null && !sha1.isEmpty()) {
            sha1ToJarName.put(sha1, jar.getFileName().toString());
            sha1ToJarPath.put(sha1, jar);
            sha1List.add(sha1);
         } else {
            ModSyncLog.warn("hash failed {}", jar.getFileName());
         }
      }
      if (sha1List.isEmpty()) {
         return out;
      }

      Map<String, JsonObject> versionsBySha1;
      boolean lookupComplete;
      {
         ModrinthClient.VersionLookup lookup = ModrinthClient.versionsFromSha1Detailed(sha1List);
         versionsBySha1 = lookup.versions;
         lookupComplete = lookup.complete();
         if (!lookupComplete) {
            // 部分块失败：这些 jar 会误落 unknownMods，清单不可缓存（否则整局复用残缺清单）
            ModSyncLog.warn("version lookup incomplete ({} failed chunks), manifest will not be cached", lookup.failedChunks);
         }
      }

      // 2) 未知模组：MR 上查不到的一律进名单。带 sha1/size，房客才能拼出节点直传地址
      //    GET /mods/{sha1}（旧版只传文件名，直传链路一直是断的）。
      //    同时读 jar 内元数据带上 modId/name：房客检索时先用真名搜，比按文件名瞎猜快得多
      //    （PCL/HMCL 同款做法）。
      JsonArray unknownMods = new JsonArray();
      for (Map.Entry<String, String> e : sha1ToJarName.entrySet()) {
         if (versionsBySha1.containsKey(e.getKey())) {
            continue;
         }

         JsonObject u = new JsonObject();
         u.addProperty("fileName", e.getValue());
         u.addProperty("sha1", e.getKey());
         long size = 0L;
         Path jar = sha1ToJarPath.get(e.getKey());
         if (jar != null) {
            try {
               size = Files.size(jar);
            } catch (Exception ignored) {
            }
         }

         u.addProperty("size", size);
         ModJarMeta.Meta meta = jar != null ? ModJarMeta.read(jar) : new ModJarMeta.Meta();
         String title = !meta.name.isEmpty() ? meta.name : ModSyncEntry.guessTitleFromFileName(e.getValue());
         u.addProperty("title", title);
         if (!meta.modId.isEmpty()) {
            u.addProperty("modId", meta.modId);
         }

         unknownMods.add(u);
      }

      // project_id → 版本对象（同项目多文件取首个）
      Map<String, JsonObject> versionByProject = new LinkedHashMap<>();
      Set<String> depRefs = new LinkedHashSet<>();
      for (JsonObject v : versionsBySha1.values()) {
         String pid = str(v, "project_id");
         if (pid.isEmpty()) {
            continue;
         }

         versionByProject.putIfAbsent(pid, v);
         collectRequiredDepIds(v, depRefs);
      }

      // 3) 项目元数据一次批量查全：自有 mod + 被引用的前置。
      //    修复记录：1.1.2 二轮曾只查 depRefs，自有 mod 元数据缺失 → 根集 fail-open
      //    全排除 → 必装清单恒为 0（生产日志 "0 required entries" 实锤）。
      Set<String> projectIds = new LinkedHashSet<>(versionByProject.keySet());
      projectIds.addAll(depRefs);
      Map<String, JsonObject> projects = ModrinthClient.projectsByIds(projectIds);

      // 4) required 根集（依赖感知）：client_required 但"同时是其他房主 mod 的 required
      //    依赖"的库类不作根——它们是否必装由 BFS 按需决定。
      Set<String> depIdsOfHostMods = new HashSet<>();
      for (JsonObject v : versionsBySha1.values()) {
         depIdsOfHostMods.addAll(requiredDepIds(v));
      }

      Deque<String> queue = new ArrayDeque<>();
      for (Map.Entry<String, JsonObject> e : versionByProject.entrySet()) {
         if (!depIdsOfHostMods.contains(e.getKey()) && isClientRequiredRoot(projects.get(e.getKey()), e.getKey())) {
            queue.add(e.getKey());
         }
      }

      // 5) BFS 必需前置闭包（visited 按 project_id 去重；前置必然也在房主 mods 内）
      Map<String, Boolean> visited = new HashMap<>();
      List<JsonObject> selectedVersions = new ArrayList<>();
      int depth = 0;
      while (!queue.isEmpty() && depth <= MAX_DEP_DEPTH * versionByProject.size()) {
         String pid = queue.poll();
         depth++;
         if (pid == null || visited.putIfAbsent(pid, Boolean.TRUE) != null) {
            continue;
         }

         JsonObject meta = projects.get(pid);
         if (ModrinthClient.isServerOnly(meta)) {
            continue;
         }

         JsonObject version = versionByProject.get(pid);
         if (version != null) {
            selectedVersions.add(version);
            for (String dep : requiredDepIds(version)) {
               if (!visited.containsKey(dep)) {
                  queue.add(dep);
               }
            }
         }
      }

      // 6) 组装：required=闭包结果；all=全部可识别（server-only 除外）
      int requiredCount = 0;
      for (JsonObject version : selectedVersions) {
         String pid = str(version, "project_id");
         ModSyncEntry entry = ModSyncEntry.fromVersion(version, projects.get(pid));
         if (entry.downloadUrl.isEmpty()) {
            continue;
         }

         required.getAsJsonArray("mods").add(entry.toJson());
         requiredCount++;
      }

      int allCount = 0;
      for (Map.Entry<String, JsonObject> e : versionByProject.entrySet()) {
         JsonObject meta = projects.get(e.getKey());
         if (ModrinthClient.isServerOnly(meta)) {
            continue;
         }

         ModSyncEntry entry = ModSyncEntry.fromVersion(e.getValue(), meta);
         if (entry.downloadUrl.isEmpty()) {
            continue;
         }

         all.getAsJsonArray("mods").add(entry.toJson());
         allCount++;
      }

      // 保护清单大小：unknownMods 只用于提示，截断到 64 条
      JsonArray trimmedUnknown = unknownMods;
      if (unknownMods.size() > UNKNOWN_MODS_CAP) {
         trimmedUnknown = new JsonArray();
         for (int i = 0; i < UNKNOWN_MODS_CAP; i++) {
            trimmedUnknown.add(unknownMods.get(i));
         }
      }
      required.add("unknownMods", trimmedUnknown);
      all.add("unknownMods", trimmedUnknown);
      out.addProperty("jarCount", jars.size());

      ModSyncLog.info(
         "manifests ready: {} jars, required={} all={} unknown={} state={} {}ms",
         new Object[]{jars.size(), requiredCount, allCount, unknownMods.size(), stateHash.substring(0, 8), System.currentTimeMillis() - start}
      );

      // 4) 小众模组上 TURN：只上传 MR/CF 都查不到、且 ≤5MB 的 jar。
      //    能找到的一律走镜像/官方 CDN，绝不占用节点带宽（用户明确要求）。
      //    必须异步：EXECUTOR 是单线程，上传 20 个 5MB 最坏要十几分钟，
      //    同步跑会把房客的 mods_request 全部饿死。
      final Map<String, Path> uploadMap = sha1ToJarPath;
      final Map<String, JsonObject> uploadVersions = versionsBySha1;
      TURN_UPLOAD.execute(() -> uploadUnknownToTurn(uploadMap, uploadVersions));
      // 不完整标记：ensureCache 据此拒绝落盘，下次请求现场重建
      if (!lookupComplete) {
         out.addProperty("incomplete", true);
      }
      return out;
   }

   /**
    * 把 MR 查不到的本地 jar 上传到 TURN 节点，供房客直接取。
    * 失败全程静默（节点没开模组服务/网络不通都不影响建房）。
    * 节点地址取自 /relay/list，与打洞共用同一批节点；信令零参与。
    */
   private static void uploadUnknownToTurn(Map<String, Path> sha1ToJarPath, Map<String, JsonObject> versionsBySha1) {
      try {
         List<Path> unknownJars = new ArrayList<>();
         Map<Path, String> sha1ByJar = new java.util.HashMap<>();
         for (Map.Entry<String, Path> e : sha1ToJarPath.entrySet()) {
            if (versionsBySha1.containsKey(e.getKey())) {
               continue;
            }

            Path jar = e.getValue();
            try {
               long size = Files.size(jar);
               if (!TurnModsClient.worthUploading(size)) {
                  continue;
               }
            } catch (Exception ignored) {
               continue;
            }

            unknownJars.add(jar);
            sha1ByJar.put(jar, e.getKey());
         }

         if (unknownJars.isEmpty()) {
            return;
         }

         RoomInfo room = VoxLinkMod.getRoomManager() != null ? VoxLinkMod.getRoomManager().getCurrentRoom() : null;
         String code = room != null && room.getCode() != null ? room.getCode() : "";
         if (code.isEmpty()) {
            return;
         }

         String base = resolveTurnBase();
         if (base == null) {
            ModSyncLog.info("turn mods unavailable, skip {} unknown jars", unknownJars.size());
            return;
         }

         int ok = TurnModsClient.uploadUnknownMods(base, code, unknownJars, sha1ByJar);
         if (ok > 0) {
            ModSyncLog.info("turn mods ready: {}/{} unknown jars on node", ok, unknownJars.size());
         }
      } catch (Throwable t) {
         ModSyncLog.warn("turn mods upload skipped: {}", t.toString());
      }
   }

   /** 从 /relay/list 取一个可用节点基地址（带 2 分钟死节点缓存）。 */
   private static String resolveTurnBase() {
      try {
         var sc = VoxLinkMod.getSignalingClient();
         if (sc == null) {
            return null;
         }

         var resp = sc.getRelayList().get(6L, TimeUnit.SECONDS);
         if (resp == null || !resp.success || resp.data == null) {
            return null;
         }

         if (!resp.data.has("nodes") || !resp.data.get("nodes").isJsonArray()) {
            return null;
         }

         return TurnModsClient.pickBaseUrl(resp.data.getAsJsonArray("nodes"));
      } catch (Throwable t) {
         return null;
      }
   }

   private static void collectRequiredDepIds(JsonObject version, Set<String> out) {
      for (String dep : requiredDepIds(version)) {
         out.add(dep);
      }
   }

   /** version.dependencies 中 dependency_type=="required" 的 project_id 列表。 */
   private static List<String> requiredDepIds(JsonObject version) {
      List<String> out = new ArrayList<>();
      if (version == null || !version.has("dependencies") || !version.get("dependencies").isJsonArray()) {
         return out;
      }

      for (JsonElement el : version.getAsJsonArray("dependencies")) {
         if (!el.isJsonObject()) {
            continue;
         }

         JsonObject d = el.getAsJsonObject();
         String type = str(d, "dependency_type");
         String pid = str(d, "project_id");
         if ("required".equalsIgnoreCase(type) && !pid.isEmpty()) {
            out.add(pid);
         }
      }

      return out;
   }

   /**
    * 根集判定：optional/unsupported → 否；元数据缺失按"fail-open"判否——
    * 元数据查询失败的 mod 不作必装根（查询现已包含自有 ids，缺失属 MR 异常）。
    */
   private static boolean isClientRequiredRoot(JsonObject project, String projectId) {
      if (project == null) {
         ModSyncLog.warn("isClientRequiredRoot: project meta missing for {} (fail-open, not a root)", projectId);
         return false;
      }

      String cs = str(project, "client_side");
      return !"optional".equalsIgnoreCase(cs) && !"unsupported".equalsIgnoreCase(cs);
   }

   private static String str(JsonObject o, String key) {
      return o != null && o.has(key) && !o.get(key).isJsonNull() ? o.get(key).getAsString() : "";
   }

   private static JsonObject emptyManifest() {
      JsonObject m = new JsonObject();
      m.addProperty("protocolVersion", "modSync.v1");
      m.addProperty("loader", ModSyncEnv.LOADER);
      m.addProperty("mcVersion", ModSyncEnv.GAME_VERSION);
      m.add("mods", new JsonArray());
      return m;
   }
}
