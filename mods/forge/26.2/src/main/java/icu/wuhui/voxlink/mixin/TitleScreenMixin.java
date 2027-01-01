package icu.wuhui.voxlink.mixin;

import icu.wuhui.voxlink.ui.RoomBrowserScreenBase;
import java.util.List;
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
      // 主菜单按钮：找回旧的，统一落位
      String voxLinkText = Component.translatable("voxlink.title").getString();
      AbstractWidget vox = null;
      for (GuiEventListener l : this.children()) {
         if (l instanceof AbstractWidget w) {
            Component widgetMsg = w.getMessage();
            if (widgetMsg != null && widgetMsg.getString().equals(voxLinkText)) {
               vox = w;
               break;
            }
         }
      }
      if (vox == null) {
         Button button = Button.builder(Component.translatable("voxlink.title"), b -> Minecraft.getInstance().setScreenAndShow(new RoomBrowserScreenBase(this)))
            .bounds(this.width / 2 + 2, this.height / 4 + 72, 98, 20)
            .build();
         this.addRenderableWidget(button);
         vox = button;
      }
      this.voxlink$titleButton = vox;
      this.voxlink$titleSettled = false;
      this.voxlink$placeTitleButton(vox);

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

   private AbstractWidget voxlink$titleButton;
   private boolean voxlink$titleSettled;

   // 首次 tick 复核，防其它模组重排带歪
   @Inject(method = "tick", at = @At("TAIL"), require = 0)
   private void voxlink$onTitleTick(CallbackInfo ci) {
      if (this.voxlink$titleSettled) {
         return;
      }
      this.voxlink$titleSettled = true;
      AbstractWidget vox = this.voxlink$titleButton;
      if (vox == null || !this.children().contains(vox)) {
         return;
      }
      this.voxlink$healTitleButton(vox);
   }

   private void voxlink$healTitleButton(AbstractWidget vox) {
      AbstractWidget anchor = voxlink$findMultiplayer(vox);
      boolean overlapped = voxlink$overlapsAny(vox);
      boolean attached = anchor != null
         && vox.getY() == anchor.getY()
         && vox.getX() == anchor.getX() + anchor.getWidth() + 4;
      if (!overlapped && (attached || !voxlink$canAttach(vox, anchor))) {
         return;
      }
      voxlink$placeTitleButton(vox);
   }

   /** 优先贴"多人游戏"右半（整行 200 时对半拆）；被占就下方新开整行或右侧空槽，绝不压住别的控件。 */
   private void voxlink$placeTitleButton(AbstractWidget vox) {
      AbstractWidget anchor = voxlink$findMultiplayer(vox);
      if (anchor != null) {
         int aw = anchor.getWidth();
         if (aw >= 196 && anchor.getHeight() == 20) {
            int half = aw / 2 - 2;
            int sx = anchor.getX() + half + 4;
            int sy = anchor.getY();
            if (voxlink$slotFree(sx, sy, half, 20, vox, anchor)) {
               anchor.setWidth(half);
               voxlink$applySlot(vox, sx, sy, half, anchor);
               return;
            }
         } else if (aw <= 100) {
            int sx = anchor.getX() + aw + 4;
            int sy = anchor.getY();
            if (voxlink$slotFree(sx, sy, aw, 20, vox, null)) {
               voxlink$applySlot(vox, sx, sy, aw, anchor);
               return;
            }
         }
      }
      int cx = this.width / 2 - 100;
      int bottom = 0;
      for (GuiEventListener l : this.children()) {
         if (l instanceof AbstractWidget w && w != vox
            && w.getWidth() >= 90
            && w.getX() < cx + 200 && w.getX() + w.getWidth() > cx) {
            bottom = Math.max(bottom, w.getY() + w.getHeight());
         }
      }
      for (int y = bottom + 4; y + 20 <= this.height; y += 24) {
         if (voxlink$slotFree(cx, y, 200, 20, vox, null)) {
            voxlink$applySlot(vox, cx, y, 200, null);
            return;
         }
      }
      for (int y = this.height / 4 + 72; y + 20 <= this.height - 4; y += 24) {
         if (voxlink$slotFree(this.width / 2 + 2, y, 98, 20, vox, null)) {
            voxlink$applySlot(vox, this.width / 2 + 2, y, 98, null);
            return;
         }
      }
      voxlink$applySlot(vox, this.width / 2 + 2, this.height / 4 + 72, 98, anchor);
   }

   private AbstractWidget voxlink$findMultiplayer(AbstractWidget vox) {
      String multiplayerText = Component.translatable("menu.multiplayer").getString();
      for (GuiEventListener l : this.children()) {
         if (l instanceof AbstractWidget w && w != vox) {
            Component widgetMsg = w.getMessage();
            if (widgetMsg != null && widgetMsg.getString().equals(multiplayerText)) {
               return w;
            }
         }
      }
      String realmsText = Component.translatable("menu.online").getString();
      int cx = this.width / 2 - 100;
      int top = this.height / 4 + 48;
      AbstractWidget best = null;
      for (GuiEventListener l : this.children()) {
         if (l instanceof AbstractWidget w && w != vox
            && w.getX() == cx && w.getWidth() == 200 && w.getHeight() == 20
            && w.getY() > top) {
            Component widgetMsg = w.getMessage();
            String widgetText = widgetMsg == null ? "" : widgetMsg.getString();
            if (widgetText.equals(realmsText)) {
               continue;
            }
            if (best == null || w.getY() < best.getY()) {
               best = w;
            }
         }
      }
      return best;
   }

   @SuppressWarnings("unchecked")
   private void voxlink$applySlot(AbstractWidget vox, int x, int y, int w, AbstractWidget after) {
      vox.setX(x);
      vox.setY(y);
      vox.setWidth(w);
      if (after == null) {
         return;
      }
      // 紧跟多人游戏入列，随列表重排一起挪
      List<GuiEventListener> list = (List<GuiEventListener>) (List<?>) this.children();
      if (list.remove(vox)) {
         int idx = list.indexOf(after);
         if (idx >= 0) {
            list.add(idx + 1, vox);
         } else {
            list.add(vox);
         }
      }
   }

   private boolean voxlink$slotFree(int x, int y, int w, int h, AbstractWidget self, AbstractWidget ignore) {
      if (x < 0 || y < 0 || x + w > this.width || y + h > this.height) {
         return false;
      }
      for (GuiEventListener l : this.children()) {
         if (l instanceof AbstractWidget o && o != self && o != ignore
            && x < o.getX() + o.getWidth() && o.getX() < x + w
            && y < o.getY() + o.getHeight() && o.getY() < y + h) {
            return false;
         }
      }
      return true;
   }

   private boolean voxlink$overlapsAny(AbstractWidget vox) {
      for (GuiEventListener l : this.children()) {
         if (l instanceof AbstractWidget o && o != vox
            && vox.getX() < o.getX() + o.getWidth() && o.getX() < vox.getX() + vox.getWidth()
            && vox.getY() < o.getY() + o.getHeight() && o.getY() < vox.getY() + vox.getHeight()) {
            return true;
         }
      }
      return false;
   }

   private boolean voxlink$canAttach(AbstractWidget vox, AbstractWidget anchor) {
      if (anchor == null) {
         return false;
      }
      int aw = anchor.getWidth();
      if (aw >= 196 && anchor.getHeight() == 20) {
         int half = aw / 2 - 2;
         return voxlink$slotFree(anchor.getX() + half + 4, anchor.getY(), half, 20, vox, anchor);
      }
      if (aw <= 100) {
         return voxlink$slotFree(anchor.getX() + aw + 4, anchor.getY(), aw, 20, vox, null);
      }
      return false;
   }

}
