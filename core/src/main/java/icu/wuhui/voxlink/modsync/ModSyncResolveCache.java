package icu.wuhui.voxlink.modsync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 解析结果落盘缓存：{@code 条目键 → 已解析的 ModSyncEntry}。
 *
 * 解决的痛点：{@link ModSyncResolver} 原先只有进程内 {@code RESOLVED}，
 * 重启游戏后同一批手动条目又要重跑 3~5 次 HTTP。手工装的小众模组集合
 * 在几周内几乎不变，落盘后二次进入同一房间基本零网络。
 *
 * 约束：
 *  - 只缓存"成功解析"（含 CF 元数据兜底），不缓存未找到——网络失败≠未找到。
 *  - TTL 7 天：MR/CF 上的版本会变，过期后重查。
 *  - 条目上限 2048，按时间新近淘汰。
 */
public final class ModSyncResolveCache {
   private static final String FILE_NAME = "modsync_resolve_cache.json";
   private static final long TTL_MS = 7L * 24 * 60 * 60 * 1000;
   private static final int MAX_ENTRIES = 2048;
   private static final long FLUSH_MIN_INTERVAL_MS = 8000L;

   private static final Map<String, Item> MEM = new ConcurrentHashMap<>();
   private static volatile boolean loaded = false;
   private static volatile long lastFlush = 0L;

   private ModSyncResolveCache() {
   }

   /** 缓存条目：条目 JSON + 写入时间。 */
   private static final class Item {
      JsonObject entry;
      long at;
   }

   /** 查缓存；过期或不存在返回 null。 */
   public static ModSyncEntry get(String key) {
      if (key == null || key.isEmpty()) {
         return null;
      }

      ensureLoaded();
      Item it = MEM.get(key);
      if (it == null) {
         return null;
      }

      if (System.currentTimeMillis() - it.at > TTL_MS) {
         MEM.remove(key);
         return null;
      }

      try {
         return ModSyncEntry.fromJson(it.entry);
      } catch (Exception e) {
         MEM.remove(key);
         return null;
      }
   }

   /** 写入缓存（只应在"确实解析成功"时调用）。 */
   public static void put(String key, ModSyncEntry entry) {
      if (key == null || key.isEmpty() || entry == null || entry.downloadUrl.isEmpty()) {
         return;
      }

      ensureLoaded();
      Item it = new Item();
      it.entry = entry.toJson();
      it.at = System.currentTimeMillis();
      MEM.put(key, it);
      maybeFlush();
   }

   private static Path cacheFile() {
      Path manifest = ModSyncEnv.getCacheFile();
      Path dir = manifest.getParent();
      return dir == null ? manifest.resolveSibling(FILE_NAME) : dir.resolve(FILE_NAME);
   }

   private static void ensureLoaded() {
      if (loaded) {
         return;
      }

      synchronized (ModSyncResolveCache.class) {
         if (loaded) {
            return;
         }

         loaded = true;
         try {
            Path f = cacheFile();
            if (!Files.isRegularFile(f)) {
               return;
            }

            JsonObject root = JsonParser.parseString(Files.readString(f, StandardCharsets.UTF_8)).getAsJsonObject();
            JsonArray arr = root.has("entries") && root.get("entries").isJsonArray()
               ? root.getAsJsonArray("entries") : null;
            if (arr == null) {
               return;
            }

            long now = System.currentTimeMillis();
            for (JsonElement el : arr) {
               if (!el.isJsonObject()) {
                  continue;
               }

               JsonObject o = el.getAsJsonObject();
               String key = o.has("k") ? o.get("k").getAsString() : "";
               long at = o.has("at") ? o.get("at").getAsLong() : 0L;
               if (key.isEmpty() || now - at > TTL_MS) {
                  continue;
               }

               if (!o.has("e") || !o.get("e").isJsonObject()) {
                  continue;
               }

               Item it = new Item();
               it.entry = o.getAsJsonObject("e");
               it.at = at;
               MEM.put(key, it);
            }

            ModSyncLog.info("resolve cache loaded: {} entries", MEM.size());
         } catch (Throwable t) {
            ModSyncLog.warn("resolve cache load failed: {}", t.toString());
         }
      }
   }

   /** 落盘串行化：8 个解析线程会同时触发，两个线程写同一 .tmp 会撞车。 */
   private static final Object FLUSH_LOCK = new Object();

   private static void maybeFlush() {
      synchronized (FLUSH_LOCK) {
         long now = System.currentTimeMillis();
         if (now - lastFlush < FLUSH_MIN_INTERVAL_MS) {
            return;
         }

         lastFlush = now;
      }

      flush();
   }

   /** 立即落盘（原子改名）。 */
   public static void flush() {
      synchronized (FLUSH_LOCK) {
         flushLocked();
      }
   }

   private static void flushLocked() {
      try {
         List<Map.Entry<String, Item>> all = new ArrayList<>(MEM.entrySet());
         if (all.size() > MAX_ENTRIES) {
            all.sort((a, b) -> Long.compare(b.getValue().at, a.getValue().at));
            all = all.subList(0, MAX_ENTRIES);
         }

         JsonObject root = new JsonObject();
         JsonArray arr = new JsonArray();
         for (Map.Entry<String, Item> me : all) {
            JsonObject o = new JsonObject();
            o.addProperty("k", me.getKey());
            o.addProperty("at", me.getValue().at);
            o.add("e", me.getValue().entry);
            arr.add(o);
         }

         root.add("entries", arr);
         Path f = cacheFile();
         if (f.getParent() != null) {
            Files.createDirectories(f.getParent());
         }

         Path tmp = f.resolveSibling(f.getFileName().toString() + ".tmp");
         Files.writeString(tmp, root.toString(), StandardCharsets.UTF_8);
         Files.move(tmp, f, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
      } catch (Throwable t) {
         ModSyncLog.warn("resolve cache write failed: {}", t.toString());
      }
   }

   /** 清空（测试用）。 */
   static void clear() {
      MEM.clear();
      loaded = false;
   }
}
