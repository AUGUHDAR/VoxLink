package icu.wuhui.voxlink.modsync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * jar 哈希快照缓存：{@code (path, size, mtime)} → sha1。
 *
 * 解决的痛点：整合包动辄 300+ jar、单次全量 sha1 要 3~8 秒，
 * 而每次建房 / 每次清单构建都重算一遍。jar 是"写一次就不动"的文件，
 * 用 size+mtime 做键几乎不会误判；真变了 mtime 必然变，自动重算。
 *
 * 落盘位置与清单缓存同目录，进程重启后仍然有效。
 */
public final class ModSyncHashCache {
   private static final String FILE_NAME = "modsync_hash_cache.json";
   /** 缓存条目上限（防极少数人长期换整合包把文件撑大）。 */
   private static final int MAX_ENTRIES = 4096;
   /** 单次落盘最小间隔（防高频写盘）。 */
   private static final long FLUSH_MIN_INTERVAL_MS = 5000L;

   private static final Map<String, Entry> MEM = new ConcurrentHashMap<>();
   private static volatile boolean loaded = false;
   private static volatile long lastFlush = 0L;

   private ModSyncHashCache() {
   }

   /** 缓存条目。 */
   private static final class Entry {
      long size;
      long mtime;
      String sha1;
   }

   /**
    * 取文件的 sha1，优先命中快照缓存。
    *
    * @return sha1 小写 hex；文件不可读返回 null
    */
   public static String sha1(Path file) {
      if (file == null) {
         return null;
      }

      ensureLoaded();
      String key = keyOf(file);
      try {
         BasicFileAttributes attrs = Files.readAttributes(file, BasicFileAttributes.class);
         if (!attrs.isRegularFile()) {
            return null;
         }

         long size = attrs.size();
         long mtime = attrs.lastModifiedTime().toMillis();
         Entry hit = MEM.get(key);
         if (hit != null && hit.size == size && hit.mtime == mtime && hit.sha1 != null && !hit.sha1.isEmpty()) {
            return hit.sha1;
         }

         String sha1 = ModSyncFileHasher.sha1(file);
         Entry e = new Entry();
         e.size = size;
         e.mtime = mtime;
         e.sha1 = sha1;
         MEM.put(key, e);
         maybeFlush();
         return sha1;
      } catch (Exception e) {
         // 文件正在变化/被占用：不写缓存，交由调用方按缺失处理
         return null;
      }
   }

   /**
    * 批量取 sha1（一次遍历，命中率高时几乎零 IO）。
    *
    * @return 有序 map：path → sha1（读取失败的条目缺席）
    */
   public static Map<Path, String> sha1All(List<Path> files) {
      Map<Path, String> out = new LinkedHashMap<>();
      if (files == null) {
         return out;
      }

      for (Path f : files) {
         String s = sha1(f);
         if (s != null && !s.isEmpty()) {
            out.put(f, s);
         }
      }

      return out;
   }

   /** 缓存键：绝对路径归一化（Windows 大小写不敏感）。 */
   private static String keyOf(Path file) {
      String p = file.toAbsolutePath().normalize().toString();
      return isWindows() ? p.toLowerCase(java.util.Locale.ROOT) : p;
   }

   private static boolean isWindows() {
      String os = System.getProperty("os.name", "");
      return os.toLowerCase(java.util.Locale.ROOT).contains("win");
   }

   /** 缓存文件路径（与清单缓存同目录）。 */
   private static Path cacheFile() {
      Path manifest = ModSyncEnv.getCacheFile();
      Path dir = manifest.getParent();
      return dir == null ? manifest.resolveSibling(FILE_NAME) : dir.resolve(FILE_NAME);
   }

   // ---------- 落盘 ----------

   private static void ensureLoaded() {
      if (loaded) {
         return;
      }

      synchronized (ModSyncHashCache.class) {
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

            for (JsonElement el : arr) {
               if (!el.isJsonObject()) {
                  continue;
               }

               JsonObject o = el.getAsJsonObject();
               String path = o.has("p") ? o.get("p").getAsString() : "";
               if (path.isEmpty()) {
                  continue;
               }

               Entry e = new Entry();
               e.size = o.has("s") ? o.get("s").getAsLong() : -1L;
               e.mtime = o.has("m") ? o.get("m").getAsLong() : -1L;
               e.sha1 = o.has("h") ? o.get("h").getAsString() : "";
               if (e.size >= 0 && e.mtime >= 0 && !e.sha1.isEmpty()) {
                  MEM.put(path, e);
               }
            }

            ModSyncLog.info("hash cache loaded: {} entries", MEM.size());
         } catch (Throwable t) {
            ModSyncLog.warn("hash cache load failed: {}", t.toString());
         }
      }
   }

   /** 落盘串行化：并发哈希会同时触发，两个线程写同一 .tmp 会撞车。 */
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

   /** 立即落盘（原子改名）。条目过多时按 mtime 新近保留。 */
   public static void flush() {
      synchronized (FLUSH_LOCK) {
         flushLocked();
      }
   }

   private static void flushLocked() {
      try {
         JsonObject root = new JsonObject();
         JsonArray arr = new JsonArray();
         List<Map.Entry<String, Entry>> all = new ArrayList<>(MEM.entrySet());
         if (all.size() > MAX_ENTRIES) {
            all.sort((a, b) -> Long.compare(b.getValue().mtime, a.getValue().mtime));
            all = all.subList(0, MAX_ENTRIES);
         }

         for (Map.Entry<String, Entry> me : all) {
            Entry e = me.getValue();
            JsonObject o = new JsonObject();
            o.addProperty("p", me.getKey());
            o.addProperty("s", e.size);
            o.addProperty("m", e.mtime);
            o.addProperty("h", e.sha1);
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
         ModSyncLog.warn("hash cache write failed: {}", t.toString());
      }
   }

   /** 清空（测试与排障用）。 */
   static void clear() {
      MEM.clear();
      loaded = false;
   }
}
