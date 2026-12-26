package icu.wuhui.voxlink.modsync;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/** 本地 jar 依赖图：决定必装闭包（零网络；API 只作无环境 jar 的 client_side 回退）。 */
public final class ModJarGraph {
   /** 混装时变成必装的互联桥：Forge/NeoForge 宿主 ← Fabric 模组（信雅互联）。 */
   private static final Set<String> FORGE_BRIDGE_IDS = new HashSet<>(java.util.Arrays.asList("connector"));
   /** Fabric 宿主 ← Forge 模组（Kilt）。 */
   private static final Set<String> FABRIC_BRIDGE_IDS = new HashSet<>(java.util.Arrays.asList("kilt"));

   private ModJarGraph() {
   }

   public static Set<String> requiredClosure(Map<String, ModJarMeta.Meta> metasBySha1,
                                             Map<String, String> clientSideBySha1) {
      return requiredClosure(metasBySha1, clientSideBySha1, "", null);
   }

   /**
    * sha1 → 元数据；clientSideBySha1 为 MR client_side（可空）；hostLoader 为宿主加载器；
    * projectSlugBySha1 为 MR slug（可空，桥 mod 识别的兜底）。
    * 根判定：jar 内元数据优先（environment 只有 server 不进根，client/* 全进）；
    * jar 没写环境（Forge/NeoForge TOML、无元数据）时才回退网络 client_side
    * （required/未知→必装，optional/unsupported→不进）；都没有则入根（宁滥勿缺）；
    * 混装检测：宿主目录里存在另一加载器格式的 jar 时，信雅互联 / Kilt 强制入根；
    * 再沿 depends 在本地 modId/provides 索引上走 BFS 传递闭包。
    */
   public static Set<String> requiredClosure(Map<String, ModJarMeta.Meta> metasBySha1,
                                             Map<String, String> clientSideBySha1,
                                             String hostLoader,
                                             Map<String, String> projectSlugBySha1) {
      Map<String, List<String>> byModId = new HashMap<>();
      for (Map.Entry<String, ModJarMeta.Meta> e : metasBySha1.entrySet()) {
         ModJarMeta.Meta m = e.getValue();
         if (m == null) {
            continue;
         }

         index(byModId, m.modId, e.getKey());
         for (String p : m.provides) {
            index(byModId, p, e.getKey());
         }
      }

      Set<String> bridgeIds = mixedLoaderBridgeIds(metasBySha1, hostLoader);
      Set<String> selected = new LinkedHashSet<>();
      Deque<String> queue = new ArrayDeque<>();
      for (Map.Entry<String, ModJarMeta.Meta> e : metasBySha1.entrySet()) {
         if (isRoot(e.getKey(), e.getValue(), clientSideBySha1)
            || isBridge(e.getKey(), e.getValue(), bridgeIds, projectSlugBySha1)) {
            if (selected.add(e.getKey())) {
               queue.add(e.getKey());
            }
         }
      }

      while (!queue.isEmpty()) {
         ModJarMeta.Meta m = metasBySha1.get(queue.poll());
         if (m == null) {
            continue;
         }

         for (String dep : m.depends) {
            List<String> hits = byModId.get(dep);
            if (hits == null) {
               continue;
            }

            for (String sha1 : hits) {
               if (selected.add(sha1)) {
                  queue.add(sha1);
               }
            }
         }
      }

      return selected;
   }

   static boolean isRoot(String sha1, ModJarMeta.Meta meta, Map<String, String> clientSideBySha1) {
      if (meta != null && meta.environment != null && !meta.environment.isEmpty()) {
         return meta.requiredOnGuest();
      }

      String cs = clientSideBySha1 == null ? null : clientSideBySha1.get(sha1);
      if (cs != null && !cs.isEmpty()) {
         return !"optional".equalsIgnoreCase(cs) && !"unsupported".equalsIgnoreCase(cs);
      }

      return true;
   }

   /** 宿主有另一加载器格式的 jar 时，返回需要强制入根的桥 mod id 集合。 */
   static Set<String> mixedLoaderBridgeIds(Map<String, ModJarMeta.Meta> metasBySha1, String hostLoader) {
      String loader = hostLoader == null ? "" : hostLoader.trim().toLowerCase(Locale.ROOT);
      boolean forgeHost = "forge".equals(loader) || "neoforge".equals(loader);
      boolean fabricHost = "fabric".equals(loader) || "quilt".equals(loader);
      if (!forgeHost && !fabricHost) {
         return Set.of();
      }

      boolean hasFabricJar = false;
      boolean hasForgeJar = false;
      for (ModJarMeta.Meta m : metasBySha1.values()) {
         if (m == null) {
            continue;
         }

         String kind = m.kind == null ? "" : m.kind.toLowerCase(Locale.ROOT);
         if (kind.equals("fabric") || kind.equals("quilt")) {
            hasFabricJar = true;
         } else if (kind.equals("forge") || kind.equals("neoforge")) {
            hasForgeJar = true;
         }
      }

      if (forgeHost && hasFabricJar) {
         return FORGE_BRIDGE_IDS;
      }

      if (fabricHost && hasForgeJar) {
         return FABRIC_BRIDGE_IDS;
      }

      return Set.of();
   }

   static boolean isBridge(String sha1, ModJarMeta.Meta meta, Set<String> bridgeIds,
                           Map<String, String> projectSlugBySha1) {
      if (bridgeIds == null || bridgeIds.isEmpty()) {
         return false;
      }

      if (meta != null) {
         if (meta.modId != null && bridgeIds.contains(meta.modId.trim().toLowerCase(Locale.ROOT))) {
            return true;
         }

         for (String p : meta.provides) {
            if (p != null && bridgeIds.contains(p.trim().toLowerCase(Locale.ROOT))) {
               return true;
            }
         }
      }

      String slug = projectSlugBySha1 == null ? null : projectSlugBySha1.get(sha1);
      return slug != null && bridgeIds.contains(slug.trim().toLowerCase(Locale.ROOT));
   }

   private static void index(Map<String, List<String>> byModId, String rawId, String sha1) {
      String id = rawId == null ? "" : rawId.trim().toLowerCase(Locale.ROOT);
      if (id.isEmpty()) {
         return;
      }

      List<String> list = byModId.get(id);
      if (list == null) {
         list = new ArrayList<>();
         byModId.put(id, list);
      }

      list.add(sha1);
   }
}