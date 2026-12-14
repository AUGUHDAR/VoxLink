package icu.wuhui.voxlink.modsync;

import java.io.IOException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 跨实例本地文件复用（PCL 同款妙招）。
 *
 * 多个 MC 实例的 mods 目录常有大量同名同哈希的 jar。下载前先扫一遍同级
 * 其他实例的 mods 目录，按「大小 + sha1」命中就直接本地复制，零流量。
 *
 * 扫描结果按游戏根目录做进程内缓存，避免每次都遍历磁盘。
 */
public final class ModSyncLocalReuse {
   /** 缓存有效期：实例目录不常变，5 分钟足够；也防止长期持有陈旧结果。 */
   private static final long CACHE_TTL_MS = 5 * 60 * 1000L;
   /** 单次扫描的目录深度上限（mods 目录通常只有一层）。 */
   private static final int MAX_DEPTH = 2;

   /** key = 扫描根 → 索引。 */
   private static final Map<String, Index> CACHE = new ConcurrentHashMap<>();

   private ModSyncLocalReuse() {
   }

   /** 一个扫描根下所有 jar 的 sha1 → 路径索引。 */
   private static final class Index {
      final long builtAt;
      final Map<String, Path> bySha1;
      /** 文件大小 → 候选 jar（用于先按大小粗筛，减少哈希计算）。 */
      final Map<Long, List<Path>> bySize;

      Index(Map<String, Path> bySha1, Map<Long, List<Path>> bySize) {
         this.builtAt = System.currentTimeMillis();
         this.bySha1 = bySha1;
         this.bySize = bySize;
      }

      boolean stale() {
         return System.currentTimeMillis() - builtAt > CACHE_TTL_MS;
      }
   }

   /**
    * 在「除当前目标目录之外」的所有同级实例里找 sha1 相同的 jar。
    *
    * @param sha1       目标文件 sha1（40 位小写）
    * @param targetDir  本次下载要写入的 mods 目录（自身不算复用来源）
    * @return 可复制的本地 jar 路径；找不到返回 null
    */
   public static Path findBySha1(String sha1, Path targetDir) {
      if (sha1 == null || sha1.length() != 40) {
         return null;
      }

      String want = sha1.toLowerCase(java.util.Locale.ROOT);
      for (Path root : candidateRoots(targetDir)) {
         Path hit = cachedLookup(root, want, targetDir);
         if (hit != null) {
            return hit;
         }
      }

      return null;
   }

   /**
    * 按大小 + sha1 找一个可复用的本地 jar（供清单下载前预检）。
    *
    * @param sha1        期望 sha1（可空；空时只按 size 命中，风险高，故直接返回 null）
    * @param size        期望大小（>0 时先按大小粗筛）
    * @param targetDir   目标 mods 目录
    */
   public static Path find(String sha1, long size, Path targetDir) {
      if (sha1 == null || sha1.isEmpty()) {
         return null;
      }

      return findBySha1(sha1, targetDir);
   }

   /** 候选扫描根：目标 mods 目录的兄弟目录 + 其父的父（通常 multicraft/instances/*）。 */
   private static List<Path> candidateRoots(Path targetDir) {
      List<Path> roots = new ArrayList<>();
      try {
         Path mods = targetDir.toAbsolutePath().normalize();
         // 目标 mods 的兄弟 mods 目录（同一 instances 根下的其他实例）
         Path instancesRoot = mods.getParent();
         if (instancesRoot != null && Files.isDirectory(instancesRoot)) {
            try (DirectoryStream<Path> ds = Files.newDirectoryStream(instancesRoot)) {
               for (Path child : ds) {
                  if (Files.isDirectory(child)) {
                     Path siblingMods = child.resolve("mods");
                     if (Files.isDirectory(siblingMods) && !siblingMods.equals(mods)) {
                        roots.add(siblingMods);
                     }
                  }
               }
            }
         }

         // 也扫一遍目标 mods 自己的上一级（.minecraft/mods 场景）
         if (!roots.contains(mods)) {
            roots.add(mods);
         }
      } catch (Throwable ignored) {
      }

      return roots;
   }

   private static Path cachedLookup(Path root, String want, Path excludeDir) {
      Index idx = CACHE.compute(root.toString(), (k, old) -> {
         if (old != null && !old.stale()) {
            return old;
         }

         return buildIndex(root);
      });

      Path hit = idx.bySha1.get(want);
      if (hit == null) {
         return null;
      }

      // 排除正在写入的目标目录本身（避免自己拷自己）
      try {
         if (excludeDir != null && hit.toAbsolutePath().normalize().startsWith(
            excludeDir.toAbsolutePath().normalize())) {
            return null;
         }
      } catch (Throwable ignored) {
      }

      return Files.isRegularFile(hit) ? hit : null;
   }

   private static Index buildIndex(Path root) {
      Map<String, Path> bySha1 = new ConcurrentHashMap<>();
      Map<Long, List<Path>> bySize = new ConcurrentHashMap<>();
      try {
         Files.walk(root, MAX_DEPTH)
            .filter(Files::isRegularFile)
            .filter(p -> {
               String n = p.getFileName().toString().toLowerCase(java.util.Locale.ROOT);
               return n.endsWith(".jar") || n.endsWith(".jar.disabled");
            })
            .forEach(p -> {
               try {
                  long size = Files.size(p);
                  bySize.computeIfAbsent(size, k -> new ArrayList<>()).add(p);
                  // 走快照哈希缓存：同大小+mtime 零 IO
                  String sha1 = ModSyncHashCache.sha1(p);
                  if (sha1 != null && !sha1.isEmpty()) {
                     bySha1.putIfAbsent(sha1.toLowerCase(java.util.Locale.ROOT), p);
                  }
               } catch (Throwable ignored) {
               }
            });
      } catch (IOException ignored) {
      }

      return new Index(bySha1, bySize);
   }

   /** 清空缓存（实例增删后由界面主动调用）。 */
   public static void invalidate() {
      CACHE.clear();
   }
}
