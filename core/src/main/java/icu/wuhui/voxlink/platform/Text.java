package icu.wuhui.voxlink.platform;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * 平台无关的聊天/界面文案值类型, 替代 net.minecraft.network.chat.Component。
 * 翻译渲染由宿主注入, key/args 原样透传, 语言文件零改动。
 */
public final class Text {
   private final String key;
   private final Object[] args;
   private final String literal;
   private final Style style;
   private final List<Text> children;

   private Text(String key, Object[] args, String literal, Style style, List<Text> children) {
      this.key = key;
      this.args = args == null ? new Object[0] : args;
      this.literal = literal;
      this.style = style == null ? Style.EMPTY : style;
      this.children = children == null || children.isEmpty()
         ? Collections.emptyList()
         : List.copyOf(children);
   }

   public static Text translatable(String key, Object... args) {
      return new Text(Objects.requireNonNull(key, "key"), args, null, null, null);
   }

   public static Text literal(String value) {
      return new Text(null, null, value == null ? "" : value, null, null);
   }

   public static Text empty() {
      return new Text(null, null, "", null, null);
   }

   public String getKey() {
      return this.key;
   }

   /** 恒非 null; 调用方可能注入后修改, 返回副本防外部污染。 */
   public Object[] getArgs() {
      return Arrays.copyOf(this.args, this.args.length);
   }

   /** 字面量节点; 空壳容器不在此列。 */
   public boolean isLiteral() {
      return this.key == null && this.literal != null;
   }

   public String getLiteral() {
      return this.literal;
   }

   public Style getStyle() {
      return this.style;
   }

   public Text withStyle(Style s) {
      if (s == null || s == Style.EMPTY) {
         return this;
      }
      return new Text(this.key, this.args, this.literal, this.style.merge(s), this.children);
   }

   /** 按 append 顺序返回, 恒非 null。 */
   public List<Text> getChildren() {
      return this.children;
   }

   /** 展开后叶子总数; 空壳容器不计自身。 */
   public int flatSize() {
      int n = this.isContainer() ? 0 : 1;
      for (Text c : this.children) {
         n += c.flatSize();
      }
      return n;
   }

   /** 仅承载子节点的空壳。 */
   public boolean isContainer() {
      return this.key == null && this.literal == null && !this.children.isEmpty();
   }

   private boolean isEmpty() {
      return this.key == null && this.literal != null && this.literal.isEmpty() && this.children.isEmpty();
   }

   /** 结构化拼接, 不塌成字面量。 */
   public Text append(Text other) {
      if (other == null || other.isEmpty()) {
         return this;
      }
      if (this.isEmpty()) {
         return other;
      }
      List<Text> merged = new ArrayList<>(this.children.size() + 1);
      if (this.isContainer()) {
         merged.addAll(this.children);
      } else {
         merged.add(new Text(this.key, this.args, this.literal, this.style, this.children));
      }
      merged.add(other);
      return new Text(null, null, null, null, merged);
   }

   /** 无宿主时的降级文本; 可翻译段回落裸 key。 */
   public String toPlainString() {
      if (this.isContainer()) {
         StringBuilder sb = new StringBuilder();
         for (Text c : this.children) {
            sb.append(c.toPlainString());
         }
         return sb.toString();
      }
      if (this.literal != null) {
         StringBuilder sb = new StringBuilder(this.literal);
         for (Text c : this.children) {
            sb.append(c.toPlainString());
         }
         return sb.toString();
      }
      return this.key == null ? "" : this.key;
   }

   /** 按分隔符拼接, 保留结构。 */
   public static Text join(String sep, List<Text> parts) {
      Text result = empty();
      String gap = sep == null ? "" : sep;
      boolean first = true;
      for (Text t : parts) {
         if (t == null) {
            continue;
         }
         if (!first && !gap.isEmpty()) {
            result = result.append(literal(gap));
         }
         first = false;
         result = result.append(t);
      }
      return result;
   }

   @Override
   public boolean equals(Object o) {
      if (this == o) {
         return true;
      }
      if (!(o instanceof Text t)) {
         return false;
      }
      return Objects.equals(this.key, t.key)
         && Objects.equals(this.literal, t.literal)
         && Arrays.equals(this.args, t.args)
         && Objects.equals(this.style, t.style)
         && Objects.equals(this.children, t.children);
   }

   @Override
   public int hashCode() {
      int h = Objects.hash(this.key, this.literal, this.style);
      h = 31 * h + Arrays.hashCode(this.args);
      return 31 * h + this.children.hashCode();
   }

   @Override
   public String toString() {
      if (this.isContainer()) {
         return "Text{children=" + this.children + "}";
      }
      String self = this.isLiteral()
         ? "literal='" + this.literal + "'"
         : "key=" + this.key + ", args=" + Arrays.toString(this.args);
      return this.children.isEmpty() ? "Text{" + self + "}" : "Text{" + self + ", children=" + this.children + "}";
   }

   /** 样式值类型: 字段与设计文档 1.1 一致, 仅承载现存用值。 */
   public record Style(Text.ChatFormat color, Boolean bold, Boolean italic, Boolean underLine, Boolean strikethrough,
      Boolean obfuscated, String clickAction, String clickValue, Text hoverText) {
      public static final Style EMPTY = new Style(null, null, null, null, null, null, null, null, null);

      public Style merge(Style other) {
         return new Style(
            other.color != null ? other.color : this.color,
            other.bold != null ? other.bold : this.bold,
            other.italic != null ? other.italic : this.italic,
            other.underLine != null ? other.underLine : this.underLine,
            other.strikethrough != null ? other.strikethrough : this.strikethrough,
            other.obfuscated != null ? other.obfuscated : this.obfuscated,
            other.clickAction != null ? other.clickAction : this.clickAction,
            other.clickValue != null ? other.clickValue : this.clickValue,
            other.hoverText != null ? other.hoverText : this.hoverText
         );
      }

      public static Builder builder() {
         return new Builder();
      }

      @Override
      public boolean equals(Object o) {
         if (this == o) {
            return true;
         }
         if (!(o instanceof Style s)) {
            return false;
         }
         return this.color == s.color
            && Objects.equals(this.bold, s.bold)
            && Objects.equals(this.italic, s.italic)
            && Objects.equals(this.underLine, s.underLine)
            && Objects.equals(this.strikethrough, s.strikethrough)
            && Objects.equals(this.obfuscated, s.obfuscated)
            && Objects.equals(this.clickAction, s.clickAction)
            && Objects.equals(this.clickValue, s.clickValue)
            && Objects.equals(this.hoverText, s.hoverText);
      }

      @Override
      public int hashCode() {
         return Objects.hash(
            this.color, this.bold, this.italic, this.underLine, this.strikethrough, this.obfuscated,
            this.clickAction, this.clickValue, this.hoverText
         );
      }
   }

   public static final class Builder {
      private Text.ChatFormat color;
      private Boolean bold;
      private Boolean italic;
      private Boolean underLine;
      private Boolean strikethrough;
      private Boolean obfuscated;
      private String clickAction;
      private String clickValue;
      private Text hoverText;

      private Builder() {
      }

      public Builder color(Text.ChatFormat c) {
         this.color = c;
         return this;
      }

      public Builder bold(Boolean b) {
         this.bold = b;
         return this;
      }

      public Builder italic(Boolean b) {
         this.italic = b;
         return this;
      }

      public Builder underline(Boolean b) {
         this.underLine = b;
         return this;
      }

      public Builder strikethrough(Boolean b) {
         this.strikethrough = b;
         return this;
      }

      public Builder obfuscated(Boolean b) {
         this.obfuscated = b;
         return this;
      }

      public Builder click(String action, String value) {
         this.clickAction = action;
         this.clickValue = value;
         return this;
      }

      public Builder hover(Text text) {
         this.hoverText = text;
         return this;
      }

      public Style build() {
         return new Style(this.color, this.bold, this.italic, this.underLine, this.strikethrough, this.obfuscated, this.clickAction, this.clickValue, this.hoverText);
      }
   }

   /** 仅复刻现存用到的格式值; 未列出的格式暂无消费方。 */
   public enum ChatFormat {
      AQUA, YELLOW, GRAY, RED, BLUE, DARK_RED, GREEN, WHITE, BLACK, GOLD, UNDERLINE, BOLD;

      public static ChatFormat parse(String name) {
         try {
            return ChatFormat.valueOf(name);
         } catch (IllegalArgumentException e) {
            return null;
         }
      }
   }
}
