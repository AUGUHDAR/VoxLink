package icu.wuhui.voxlink.command;

import com.mojang.serialization.MapCodec;
import net.minecraft.client.server.IntegratedServer;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.permissions.Permission;
import net.minecraft.server.permissions.PermissionCheck;
import net.minecraft.server.permissions.PermissionProviderCheck;
import net.minecraft.server.permissions.PermissionSet;

/**
 * 26.4+ 命令权限桥接：命令树只认 PermissionProviderCheck（自定义 Predicate 会在
 * Commands 构造里被 CommandBox.convertNodePermissionCheck 直接拒掉、崩建世界）。
 * 这里把「原检查 或 LAN 房主」表达成 PermissionCheck，并给房主的权限集打上房主原子标记。
 */
public final class LanPermissionBridge {
   /** 仅本模组使用的房主标记原子；其它玩家的权限集不含它。 */
   private static final Permission LAN_HOST_ATOM = Permission.Atom.create("voxlink_lan_host_command");
   private static final PermissionSet HOST_MARKER_SET = p -> LAN_HOST_ATOM.equals(p);

   private LanPermissionBridge() {
   }

   /** 给 26.4+ 的节点 requirement 包一层：原检查通过，或来源带 LAN 房主标记。 */
   public static Object wrapRequirement(Object currentRequirement) {
      if (!(currentRequirement instanceof PermissionProviderCheck<?> provider)) {
         return null;
      }
      return new PermissionProviderCheck<CommandSourceStack>(new HostOrCheck(provider.test()));
   }

   /** LAN 房主的权限集并入房主标记；其它来源原样返回。 */
   public static PermissionSet markIfLanHost(ServerPlayer player, PermissionSet base) {
      if (!isLanHostPlayer(player)) {
         return base;
      }
      return base == null ? HOST_MARKER_SET : base.union(HOST_MARKER_SET);
   }

   private static boolean isLanHostPlayer(ServerPlayer player) {
      MinecraftServer server = player.level().getServer();
      if (!(server instanceof IntegratedServer) || server.getSingleplayerProfile() == null) {
         return false;
      }
      return LanHostRegistry.isBootstrapProfile(server, player.getUUID());
   }

   private record HostOrCheck(PermissionCheck original) implements PermissionCheck {
      @Override
      public boolean check(PermissionSet set) {
         return original.check(set) || set.hasPermission(LAN_HOST_ATOM);
      }

      @Override
      public MapCodec<? extends PermissionCheck> codec() {
         // 命令节点 requirement 不走 codec 序列化（数据包只传 restricted 布尔），仅需满足接口
         return PermissionCheck.Require.MAP_CODEC;
      }
   }
}
