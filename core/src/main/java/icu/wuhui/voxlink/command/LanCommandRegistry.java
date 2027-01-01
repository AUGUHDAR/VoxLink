package icu.wuhui.voxlink.command;

import com.mojang.brigadier.CommandDispatcher;
import com.mojang.brigadier.tree.CommandNode;
import icu.wuhui.voxlink.VoxLinkMod;
import icu.wuhui.voxlink.mixin.CommandNodeAccessor;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.commands.BanIpCommands;
import net.minecraft.server.commands.BanListCommands;
import net.minecraft.server.commands.BanPlayerCommands;
import net.minecraft.server.commands.DeOpCommands;
import net.minecraft.server.commands.KickCommand;
import net.minecraft.server.commands.OpCommand;
import net.minecraft.server.commands.PardonCommand;
import net.minecraft.server.commands.PardonIpCommand;
import net.minecraft.server.commands.WhitelistCommand;

public final class LanCommandRegistry {
   private static final String[] NATIVE_COMMANDS = new String[]{
      "op", "deop", "ban", "ban-ip", "banlist", "pardon", "pardon-ip", "whitelist", "kick"
   };
   /** 仅 Fabric 走 accessor 路径 */
   private static final boolean ACCESSOR_PATH_USABLE = isFabricLoaderPresent();
   /** 26.4+ 命令树只认 PermissionProviderCheck（自定义 Predicate 会在 Commands 构造里抛崩） */
   private static final boolean PERMISSION_PROVIDER_CHECK_RUNTIME =
      classPresent("net.minecraft.server.permissions.PermissionProviderCheck") && classPresent("net.minecraft.commands.CommandBox");
   private static final String PROVIDER_CHECK_CLASS = "net.minecraft.server.permissions.PermissionProviderCheck";
   private static final String PERMISSION_BRIDGE_CLASS = "icu.wuhui.voxlink.command.LanPermissionBridge";
   private static volatile boolean bridgeLookupDone;
   private static volatile Method bridgeWrapRequirement;

   private LanCommandRegistry() {
   }

   public static void register(CommandDispatcher<CommandSourceStack> dispatcher) {
      OpCommand.register(dispatcher);
      DeOpCommands.register(dispatcher);
      BanPlayerCommands.register(dispatcher);
      BanIpCommands.register(dispatcher);
      BanListCommands.register(dispatcher);
      PardonCommand.register(dispatcher);
      PardonIpCommand.register(dispatcher);
      WhitelistCommand.register(dispatcher);
      KickCommand.register(dispatcher);
      List<String> failures = new ArrayList<>();
      for (String name : NATIVE_COMMANDS) {
         modifyNativeRequires(dispatcher, name, failures);
      }

      if (!failures.isEmpty()) {
         VoxLinkMod.LOGGER.warn(
            "[LanCmd] Failed to modify native command requires, {}/{} failed: {}",
            failures.size(), NATIVE_COMMANDS.length, String.join("; ", failures)
         );
      }
   }

   private static void modifyNativeRequires(CommandDispatcher<CommandSourceStack> dispatcher, String name, List<String> failures) {
      try {
         CommandNode<CommandSourceStack> child = dispatcher.getRoot().getChild(name);
         if (child == null) {
            failures.add(name + ": native command not found");
            return;
         }

         Predicate<CommandSourceStack> original = child.getRequirement();
         setRequirementBypass(child, original, name, failures);
      } catch (Exception e) {
         failures.add(name + ": " + e);
      }
   }

   /**
    * 写入放宽后的 requirement。首选 mixin accessor（Fabric 下已应用零成本）；
    * 原生 NeoForge 上 brigadier 位于 MC-BOOTSTRAP 层、未被本模组 mixin 覆盖，
    * accessor 强转必败（线上实证：28 个会话 LAN 权限 bypass 全部失效），
    * 此时退回反射——brigadier 是无混淆库且 jar 为自动模块（全开放），反射跨加载器可用。
    */
   @SuppressWarnings({"unchecked", "rawtypes"})
   private static void setRequirementBypass(CommandNode<CommandSourceStack> node, Predicate<CommandSourceStack> original, String name, List<String> failures) {
      Predicate replacement;
      if (PERMISSION_PROVIDER_CHECK_RUNTIME) {
         replacement = voxlink$wrapPermissionRequirement(node.getRequirement());
         if (replacement == null) {
            // 包装失败宁可不改也不能写回自定义 lambda：26.4+ 会崩建世界
            failures.add(name + ": permission check requirement for " + PROVIDER_CHECK_CLASS + " not wrappable");
            return;
         }
      } else {
         replacement = src -> original != null && original.test((CommandSourceStack)src) ? true : isLanHost((CommandSourceStack)src);
      }
      if (ACCESSOR_PATH_USABLE) {
         try {
            CommandNodeAccessor accessor = (CommandNodeAccessor)node;
            accessor.voxlink$setRequirement(replacement);
            VoxLinkMod.LOGGER.info("[LanCmd] Native command {} requires bypassed for LAN host", name);
            return;
         } catch (ClassCastException mixinNotApplied) {
            // 降级到反射
         }
      }

      try {
         java.lang.reflect.Field requirementField = CommandNode.class.getDeclaredField("requirement");
         requirementField.setAccessible(true);
         requirementField.set(node, replacement);
         VoxLinkMod.LOGGER.info("[LanCmd] Native command {} requires bypassed for LAN host (reflection)", name);
      } catch (Exception e) {
         failures.add(name + ": " + e);
      }
   }

   /**
    * 26.4+：把节点 requirement（PermissionProviderCheck）交给模板侧 {@code LanPermissionBridge} 包成
    * "原检查 或 LAN 房主标记" 的新 PermissionProviderCheck；桥接类不存在或失败返回 null。
    */
   private static Predicate<?> voxlink$wrapPermissionRequirement(Object current) {
      if (current == null || !PROVIDER_CHECK_CLASS.equals(current.getClass().getName())) {
         return null;
      }
      try {
         Method m = bridgeWrapRequirement;
         if (!bridgeLookupDone) {
            try {
               Class<?> bridge = Class.forName(PERMISSION_BRIDGE_CLASS, true, LanCommandRegistry.class.getClassLoader());
               m = bridge.getMethod("wrapRequirement", Object.class);
            } catch (ClassNotFoundException missingBridge) {
               m = null;
            }
            bridgeWrapRequirement = m;
            bridgeLookupDone = true;
         }
         if (m == null) {
            return null;
         }
         Object wrapped = m.invoke(null, current);
         return wrapped instanceof Predicate<?> p ? p : null;
      } catch (Throwable t) {
         VoxLinkMod.LOGGER.warn("[LanCmd] PermissionProviderCheck requirement wrap failed: {}", t.toString());
         return null;
      }
   }

   private static boolean classPresent(String name) {
      try {
         Class.forName(name, false, LanCommandRegistry.class.getClassLoader());
         return true;
      } catch (ClassNotFoundException e) {
         return false;
      }
   }

   private static boolean isFabricLoaderPresent() {
      try {
         // 不触发类初始化
         Class.forName("net.fabricmc.loader.api.FabricLoader", false, LanCommandRegistry.class.getClassLoader());
         return true;
      } catch (ClassNotFoundException notFabric) {
         return false;
      }
   }

   /**
    * LAN 房主判定（安全修复，P0）：
    * 旧实现比较 {@code src.getTextName() == 本地用户名}，离线模式下同名攻击者可直接
    * 获得 op/ban/kick 等特权；离线 UUID 按名字派生，因此单纯改比 UUID 也不够。
    * 现改为：集成服务器 + singleplayerProfile 存在 + 命令来源玩家的 profile UUID
    * 属于 {@link LanHostRegistry} 的"启动快照"。
    * 时序保证：Open to LAN 时房主必然先于任何远程玩家在场（快照捕获于服务器启动后、
    * 远程玩家加入前），后来者无论同名还是同离线 UUID 都不在快照中。
    */
   private static boolean isLanHost(CommandSourceStack src) {
      MinecraftServer server = src.getServer();
      if (!(server instanceof IntegratedServer)) {
         return false;
      } else if (server.getSingleplayerProfile() == null) {
         return false;
      } else {
         // 仅当命令来源是本服在线玩家时才取其 profile UUID；控制台/Rcon 等非玩家来源一律不放行
         if (src.getEntity() instanceof ServerPlayer sender) {
            return LanHostRegistry.isBootstrapProfile(server, sender.getUUID());
         }

         return false;
      }
   }
}
