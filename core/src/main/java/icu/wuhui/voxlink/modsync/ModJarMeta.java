package icu.wuhui.voxlink.modsync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 本地 jar 元数据识别（对齐 PCL/HMCL 做法）。
 *
 * 只读 jar 内的元数据文件，不联网：
 *   fabric.mod.json / quilt.mod.json  → id / name / version
 *   META-INF/neoforge.mods.toml / META-INF/mods.toml → modId（TOML 子集解析）
 *   mcmod.info → modid / name / version（JSON 数组，含 1.7.10 老格式）
 *
 * 识别出的 mod id/名称用于在 MR 搜索前缩小范围，避免只靠文件名瞎猜。
 */
public final class ModJarMeta {
   /** 元数据文件候选（按优先级）。 */
   private static final String[] FABRIC_META = {"fabric.mod.json", "quilt.mod.json"};
   private static final String[] TOML_META = {"META-INF/neoforge.mods.toml", "META-INF/mods.toml"};
   private static final String MCMOD_INFO = "mcmod.info";
   /** 单个元数据文件读取上限（防 zip 炸弹）。 */
   private static final long MAX_META_BYTES = 512 * 1024;

   /** 识别结果；字段全空表示没认出来。 */
   public static final class Meta {
      public String modId = "";
      public String name = "";
      public String version = "";
      /** 元数据来源类型：fabric / quilt / neoforge / forge / mcmod。 */
      public String kind = "";

      public boolean isEmpty() {
         return modId.isEmpty() && name.isEmpty();
      }
   }

   private ModJarMeta() {
   }

   /** 读一个 jar 的元数据；任何异常都返回空结果（识别失败不影响主流程）。 */
   public static Meta read(Path jar) {
      Meta out = new Meta();
      try (ZipFile zip = new ZipFile(jar.toFile())) {
         for (String entry : FABRIC_META) {
            if (readFabric(zip, entry, out)) {
               return out;
            }
         }

         for (String entry : TOML_META) {
            if (readToml(zip, entry, out)) {
               return out;
            }
         }

         readMcmodInfo(zip, out);
      } catch (Throwable t) {
         // 坏 jar / 加密 jar / 非 zip：静默放弃，后续仍可走 sha1 反查
      }

      return out;
   }

   private static boolean readFabric(ZipFile zip, String entryName, Meta out) {
      JsonObject o = readJsonEntry(zip, entryName);
      if (o == null) {
         return false;
      }

      out.kind = entryName.startsWith("quilt") ? "quilt" : "fabric";
      out.modId = str(o, "id");
      // quilt 把名字放在 quilt_loader.metadata 里
      out.name = str(o, "name");
      out.version = str(o, "version");
      if (out.name.isEmpty() && o.has("quilt_loader") && o.get("quilt_loader").isJsonObject()) {
         JsonObject ql = o.getAsJsonObject("quilt_loader");
         JsonObject md = ql.has("metadata") && ql.get("metadata").isJsonObject()
            ? ql.getAsJsonObject("metadata") : null;
         if (md != null) {
            out.name = str(md, "name");
            if (out.version.isEmpty()) {
               out.version = str(md, "version");
            }
         }

         if (out.modId.isEmpty()) {
            out.modId = str(ql, "id");
         }
      }

      return !out.isEmpty();
   }

   /** TOML 子集解析：只取 [[mods]] 段里的 modId / displayName / version。 */
   private static boolean readToml(ZipFile zip, String entryName, Meta out) {
      String text = readTextEntry(zip, entryName);
      if (text == null || text.isEmpty()) {
         return false;
      }

      out.kind = entryName.contains("neoforge") ? "neoforge" : "forge";
      boolean inMods = false;
      boolean gotFirst = false;
      for (String raw : text.split("\n")) {
         String line = raw.trim();
         if (line.isEmpty() || line.startsWith("#")) {
            continue;
         }

         if (line.startsWith("[")) {
            // 只认第一个 [[mods]] 段（多 mod 的 jar 取主 mod）
            inMods = line.equals("[[mods]]");
            if (!inMods && gotFirst) {
               break;
            }

            continue;
         }

         if (!inMods) {
            continue;
         }

         int eq = line.indexOf('=');
         if (eq <= 0) {
            continue;
         }

         String key = line.substring(0, eq).trim();
         String val = unquote(line.substring(eq + 1).trim());
         switch (key) {
            case "modId":
               if (out.modId.isEmpty()) {
                  out.modId = val;
                  gotFirst = true;
               }
               break;
            case "displayName":
               if (out.name.isEmpty()) {
                  out.name = val;
               }
               break;
            case "version":
               if (out.version.isEmpty()) {
                  out.version = val;
               }
               break;
            default:
               break;
         }
      }

      return !out.isEmpty();
   }

   /** mcmod.info：数组或单对象，字段 modid/name/version。 */
   private static void readMcmodInfo(ZipFile zip, Meta out) {
      JsonEntry je = readJsonAny(zip, MCMOD_INFO);
      if (je == null) {
         return;
      }

      JsonObject mod = null;
      if (je.value.isJsonArray()) {
         JsonArray arr = je.value.getAsJsonArray();
         if (arr.size() > 0 && arr.get(0).isJsonObject()) {
            mod = arr.get(0).getAsJsonObject();
         }
      } else if (je.value.isJsonObject()) {
         // 老格式：{"modList": [...]}
         JsonObject root = je.value.getAsJsonObject();
         if (root.has("modList") && root.get("modList").isJsonArray()) {
            JsonArray arr = root.getAsJsonArray("modList");
            if (arr.size() > 0 && arr.get(0).isJsonObject()) {
               mod = arr.get(0).getAsJsonObject();
            }
         } else {
            mod = root;
         }
      }

      if (mod == null) {
         return;
      }

      out.kind = "mcmod";
      out.modId = str(mod, "modid");
      out.name = str(mod, "name");
      out.version = str(mod, "version");
   }

   // ---------- zip 读取 ----------

   private static final class JsonEntry {
      JsonElement value;

      JsonEntry(JsonElement v) {
         this.value = v;
      }
   }

   private static JsonObject readJsonEntry(ZipFile zip, String name) {
      JsonEntry e = readJsonAny(zip, name);
      return e != null && e.value.isJsonObject() ? e.value.getAsJsonObject() : null;
   }

   private static JsonEntry readJsonAny(ZipFile zip, String name) {
      String text = readTextEntry(zip, name);
      if (text == null || text.isBlank()) {
         return null;
      }

      try {
         return new JsonEntry(JsonParser.parseString(text));
      } catch (Exception e) {
         return null;
      }
   }

   private static String readTextEntry(ZipFile zip, String name) {
      ZipEntry entry = zip.getEntry(name);
      if (entry == null || entry.getSize() > MAX_META_BYTES) {
         return null;
      }

      try (InputStream in = zip.getInputStream(entry)) {
         byte[] buf = in.readNBytes((int) MAX_META_BYTES);
         return new String(buf, StandardCharsets.UTF_8);
      } catch (Exception e) {
         return null;
      }
   }

   private static String str(JsonObject o, String key) {
      if (o == null || !o.has(key) || o.get(key).isJsonNull()) {
         return "";
      }

      JsonElement el = o.get(key);
      return el.isJsonPrimitive() ? el.getAsString().trim() : "";
   }

   /** 去掉 TOML 值的引号（支持单双引号）。 */
   private static String unquote(String v) {
      if (v.length() >= 2) {
         char c0 = v.charAt(0);
         char c1 = v.charAt(v.length() - 1);
         if ((c0 == '"' && c1 == '"') || (c0 == '\'' && c1 == '\'')) {
            return v.substring(1, v.length() - 1);
         }
      }

      return v;
   }
}
