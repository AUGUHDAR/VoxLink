package icu.wuhui.voxlink.mixin;

import icu.wuhui.voxlink.ui.RoomBrowserScreenBase;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.events.GuiEventListener;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.network.chat.Component;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TitleScreen.class)
public abstract class TitleScreenMixin extends Screen {
   protected TitleScreenMixin(Component title) {
      super(title);
   }

   @Inject(method = "init", at = @At("TAIL"), require = 0)
   private void onInit(CallbackInfo ci) {
      icu.wuhui.voxlink.network.TicketClient.pollOnceIfNeeded(() -> {
         Minecraft mc = Minecraft.getInstance();
         mc.execute(() -> {
            if (icu.wuhui.voxlink.network.TicketClient.hasUnread()
               && mc.gui.screen() instanceof TitleScreen) {
               mc.gui.setScreen(mc.gui.screen());
            }
         });
      });
      // 按文案认按钮：旧写法靠 x/宽度/行高猜，外部模组动过按钮、或 init 重跑时宽度已被改成 98，
      // 就会漏掉"多人游戏"而错选到 Realms 行，把 Realms 压窄并盖住（特定分辨率/环境下才暴露的错位）。
      // 文案不随宽度/坐标变，且同一 Screen 重复 init 也幂等。
      String multiplayerText = Component.translatable("menu.multiplayer").getString();
      String realmsText = Component.translatable("menu.online").getString();
      String voxLinkText = Component.translatable("voxlink.title").getString();
      AbstractWidget multiplayerBtn = null;
      AbstractWidget voxLinkBtn = null;
      for (GuiEventListener l : this.children()) {
         if (l instanceof AbstractWidget w) {
            Component widgetMsg = w.getMessage();
            String widgetText = widgetMsg == null ? "" : widgetMsg.getString();
            if (widgetText.equals(voxLinkText)) {
               voxLinkBtn = w;   // 上次 init 已加过：只重排，避免叠一层
            } else if (widgetText.equals(multiplayerText)) {
               if (multiplayerBtn == null) {
                  multiplayerBtn = w;
               }
            }
         }
      }
      // 兜底：文案被其它模组改过时按原版坐标认，但必须排除 Realms 行，否则会压窄 Realms 并盖住它
      if (multiplayerBtn == null) {
         for (GuiEventListener l : this.children()) {
            if (l instanceof AbstractWidget w
               && w.getX() == this.width / 2 - 100
               && w.getWidth() == 200
               && w.getY() > this.height / 4 + 48) {
               Component widgetMsg = w.getMessage();
               String widgetText = widgetMsg == null ? "" : widgetMsg.getString();
               if (widgetText.equals(realmsText)) {
                  continue;
               }
               if (multiplayerBtn == null || w.getY() < multiplayerBtn.getY()) {
                  multiplayerBtn = w;
               }
            }
         }
      }
      if (multiplayerBtn != null) {
         multiplayerBtn.setWidth(98);
      }
      int mx = multiplayerBtn != null ? multiplayerBtn.getX() : this.width / 2 - 100;
      int my = multiplayerBtn != null ? multiplayerBtn.getY() : this.height / 4 + 72;
      if (voxLinkBtn != null) {
         voxLinkBtn.setX(mx + 102);
         voxLinkBtn.setY(my);
         voxLinkBtn.setWidth(98);
      } else {
         this.addRenderableWidget(
            Button.builder(Component.translatable("voxlink.title"), button -> Minecraft.getInstance().setScreenAndShow(new RoomBrowserScreenBase(this)))
               .bounds(mx + 102, my, 98, 20)
               .build()
         );
      }
      // 左上角工单未读弹窗：点击进我的工单
      if (icu.wuhui.voxlink.network.TicketClient.hasUnread()) {
         this.addRenderableWidget(
            Button.builder(Component.translatable("voxlink.ticket.notify"), button ->
                  Minecraft.getInstance().setScreenAndShow(new icu.wuhui.voxlink.ui.TicketListScreen(this)))
               .bounds(8, 8, 100, 18)
               .build()
         );
      }
   }
}
