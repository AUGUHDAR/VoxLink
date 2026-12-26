package icu.wuhui.voxlink.modsync;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * 本地 jar 元数据识别（只读 jar，不联网）：
 * id / 名称 / 环境（*·client·server）/ provides / 必装依赖 mod id。
 * fabric.mod.json、quilt.mod.json、META-INF/*.toml、mcmod.info。
 */
public final class ModJarMeta {
   private static final String[] FABRIC_META = {"fabric.mod.json", "quilt.mod.json"};
   private static final String[] TOML_META = {"META-INF/neoforge.mods.toml", "META-INF/mods.toml"};
   private static final String MCMOD_INFO = "mcmod.info";
   /** 单个元数据文件读取上限（防 zip 炸弹）。 */
   private static final long MAX_META_BYTES = 512 * 1024;
   /** 平台伪 modId：不算真实前置。 */
   private static final Set<String> PLATFORM_IDS = new HashSet<>(Arrays.asList(
      "minecraft", "fabricloader", "fabric-loader", "fabric_loader", "java",
      "quilt_loader", "quilt-loader", "quilt_base", "quilt-base", "forge", "neoforge", "fml"));

   /** 识别结果；字段全空表示没认出来。 */
   public static final class Meta {
      public String modId = "";
      public String name = "";
      public String version = "";
      /** 元数据来源类型：fabric / quilt / neoforge / forge / mcmod。 */
      public String kind = "";
      /** 加载环境：* / client / server；空 = 未知（按双端处理）。 */
      public String environment = "";
      /** 本 jar 提供的 mod id 别名（provides）。 */
      public final List<String> provides = new ArrayList<>();
      /** 必装依赖的 mod id（小写去重，已滤掉平台伪 id）。 */
      public final List<String> depends = new ArrayList<>();

      public boolean isEmpty() {
         return modId.isEmpty() && name.isEmpty();
      }

      /** 无 API 元数据时的回退：只排除纯服务端 mod（client 端也算必装）。 */
      public boolean requiredOnGuest() {
         return !"server".equals(environment);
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
      JsonObject ql = o.has("quilt_loader") && o.get("quilt_loader").isJsonObject()
         ? o.getAsJsonObject("quilt_loader") : null;
      if (ql != null) {
         if (out.name.isEmpty()) {
            JsonObject md = ql.has("metadata") && ql.get("metadata").isJsonObject()
               ? ql.getAsJsonObject("metadata") : null;
            if (md != null) {
               out.name = str(md, "name");
               if (out.version.isEmpty()) {
                  out.version = str(md, "version");
               }
            }
         }

         if (out.modId.isEmpty()) {
            out.modId = str(ql, "id");
         }

         String env = str(o, "environment");
         if (env.isEmpty()) {
            env = str(ql, "environment");
         }

         out.environment = normalizeEnv(env);
         collectProvides(o.get("provides"), out);
         collectProvides(ql.get("provides"), out);
         collectFabricDepends(o.get("depends"), out);
         collectQuiltDepends(ql.get("depends"), out);
      } else {
         out.environment = normalizeEnv(str(o, "environment"));
         collectProvides(o.get("provides"), out);
         collectFabricDepends(o.get("depends"), out);
      }

      return !out.isEmpty();
   }

   /** TOML 子集解析：[[mods]] 与 [[dependencies.*]]（mandatory/type + side）。 */
   private static boolean readToml(ZipFile zip, String entryName, Meta out) {
      String text = readTextEntry(zip, entryName);
      if (text == null || text.isEmpty()) {
         return false;
      }

      out.kind = entryName.contains("neoforge") ? "neoforge" : "forge";
      int section = 0;
      String triple = null;
      String depId = "";
      String depSide = "BOTH";
      String depType = "";
      Boolean depMandatory = null;
      for (String raw : text.split("\n")) {
         String line = raw.trim();
         if (triple != null) {
            if (line.contains(triple)) {
               triple = null;
            }

            continue;
         }

         if (line.isEmpty() || line.startsWith("#")) {
            continue;
         }

         if (line.startsWith("[")) {
            String header = stripComment(line).trim();
            if (section == 2) {
               addTomlDep(out, depId, depSide, depType, depMandatory);
            }

            depId = "";
            depSide = "BOTH";
            depType = "";
            depMandatory = null;
            if (header.equals("[[mods]]")) {
               section = 1;
            } else if (header.startsWith("[[dependencies.") && header.endsWith("]]")) {
               section = 2;
            } else {
               section = 0;
            }

            continue;
         }

         if (section == 0) {
            continue;
         }

         int eq = line.indexOf('=');
         if (eq <= 0) {
            continue;
         }

         String key = line.substring(0, eq).trim();
         String rawVal = line.substring(eq + 1).trim();
         if (rawVal.startsWith("'''") || rawVal.startsWith("\"\"\"")) {
            String q = rawVal.substring(0, 3);
            if (!rawVal.substring(3).contains(q)) {
               triple = q;
            }

            continue;
         }

         String val = unquote(stripComment(rawVal));
         if (section == 1) {
            if ("modId".equals(key) && out.modId.isEmpty()) {
               out.modId = val;
            } else if ("displayName".equals(key) && out.name.isEmpty()) {
               out.name = val;
            } else if ("version".equals(key) && out.version.isEmpty()) {
               out.version = val;
            }
         } else if ("modId".equals(key)) {
            depId = val;
         } else if ("side".equals(key)) {
            depSide = val;
         } else if ("type".equals(key)) {
            depType = val;
         } else if ("mandatory".equals(key)) {
            depMandatory = Boolean.valueOf("true".equalsIgnoreCase(val));
         }
      }

      if (section == 2) {
         addTomlDep(out, depId, depSide, depType, depMandatory);
      }

      return !out.isEmpty();
   }

   private static void addTomlDep(Meta out, String id, String side, String type, Boolean mandatory) {
      if (id == null || id.isEmpty()) {
         return;
      }

      if ("SERVER".equalsIgnoreCase(side)) {
         return;
      }

      boolean required = type != null && !type.isEmpty()
         ? "required".equalsIgnoreCase(type)
         : (mandatory == null || mandatory.booleanValue());
      if (required) {
         addDep(out, id);
      }
   }

   /** mcmod.info：数组或单对象，字段 modid/name/version（含旧版依赖）。 */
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
      if (mod.has("clientSideOnly") && mod.get("clientSideOnly").isJsonPrimitive()
         && mod.get("clientSideOnly").getAsBoolean()) {
         out.environment = "client";
      }

      if (mod.has("dependencies") && mod.get("dependencies").isJsonArray()) {
         for (JsonElement el : mod.getAsJsonArray("dependencies")) {
            if (el.isJsonPrimitive()) {
               addOldDep(out, el.getAsString());
            }
         }
      }
   }

   private static void addOldDep(Meta out, String raw) {
      String s = raw == null ? "" : raw.trim();
      if (s.isEmpty()) {
         return;
      }

      String low = s.toLowerCase(Locale.ROOT);
      if (low.startsWith("after:") || low.startsWith("before:")) {
         return;
      }

      if (low.startsWith("required-after:") || low.startsWith("required-before:") || low.startsWith("required:")) {
         s = s.substring(s.indexOf(':') + 1);
      }

      int cut = s.length();
      for (int i = 0; i < s.length(); i++) {
         char c = s.charAt(i);
         if (c == '@' || c == '[' || c == '(' || c == ' ' || c == '\t') {
            cut = i;
            break;
         }
      }

      addDep(out, s.substring(0, cut));
   }

   private static String normalizeEnv(String raw) {
      String s = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
      return "client".equals(s) || "server".equals(s) ? s : "*";
   }

   private static void collectProvides(JsonElement el, Meta out) {
      if (el == null || !el.isJsonArray()) {
         return;
      }

      for (JsonElement e : el.getAsJsonArray()) {
         if (e.isJsonPrimitive()) {
            addProvide(out, e.getAsString());
         } else if (e.isJsonObject()) {
            addProvide(out, str(e.getAsJsonObject(), "id"));
         }
      }
   }

   private static void collectFabricDepends(JsonElement el, Meta out) {
      if (el == null || !el.isJsonObject()) {
         return;
      }

      for (String key : el.getAsJsonObject().keySet()) {
         addDep(out, key);
      }
   }

   private static void collectQuiltDepends(JsonElement el, Meta out) {
      if (el == null || !el.isJsonArray()) {
         return;
      }

      for (JsonElement e : el.getAsJsonArray()) {
         if (e.isJsonPrimitive()) {
            addDep(out, e.getAsString());
         } else if (e.isJsonObject()) {
            JsonObject o = e.getAsJsonObject();
            if (o.has("optional") && o.get("optional").isJsonPrimitive() && o.get("optional").getAsBoolean()) {
               continue;
            }

            addDep(out, str(o, "id"));
         }
      }
   }

   private static void addDep(Meta out, String raw) {
      String id = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
      if (id.isEmpty() || PLATFORM_IDS.contains(id) || out.depends.contains(id)) {
         return;
      }

      out.depends.add(id);
   }

   private static void addProvide(Meta out, String raw) {
      String id = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
      if (id.isEmpty() || out.provides.contains(id)) {
         return;
      }

      out.provides.add(id);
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

   /** 去掉 TOML 行尾注释（引号内的 # 保留）。 */
   private static String stripComment(String v) {
      char quote = 0;
      for (int i = 0; i < v.length(); i++) {
         char c = v.charAt(i);
         if (quote != 0) {
            if (c == quote && (i == 0 || v.charAt(i - 1) != '\\')) {
               quote = 0;
            }
         } else if (c == '"' || c == '\'') {
            quote = c;
         } else if (c == '#') {
            return v.substring(0, i).trim();
         }
      }

      return v;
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