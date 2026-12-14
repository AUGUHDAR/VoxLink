package icu.wuhui.voxlink.room;

import icu.wuhui.voxlink.VoxLinkMod;
import icu.wuhui.voxlink.network.ConnectionFallback;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.util.Collection;
import java.util.Enumeration;
import java.util.List;

public final class StunDetector {
   private static final List<List<String>> STUN_SERVER_GROUPS = List.of(
      List.of("stun:stun.miwifi.com"),
      List.of("stun:stun.hitv.com"),
      List.of("stun:stun.chat.bilibili.com"),
      List.of("stun:stun.l.google.com:19302"),
      List.of("stun:stun1.l.google.com:19302"),
      List.of("stun:stun2.l.google.com:19302"),
      List.of("stun:stun3.l.google.com:19302"),
      List.of("stun:stun4.l.google.com:19302"),
      List.of("stun:stun.nextcloud.com"),
      List.of("stun:stun.nfon.net"),
      List.of("stun:stun.freeswitch.org"),
      List.of("stun:stun.sipnet.com"),
      List.of("stun:stun.voipbuster.com")
   );
   private static volatile String cachedLocalIp;
   private static volatile long localIpCacheTime;
   private static final long LOCAL_IP_CACHE_MS = 30000L;
   private static volatile Boolean cachedIpv6Reachable;
   private static volatile long ipv6CacheTime;
   private static final long IPV6_CACHE_MS = 60000L;

   private StunDetector() {
   }

   public static List<String> getStunGroup(int index) {
      return STUN_SERVER_GROUPS.get(index % STUN_SERVER_GROUPS.size());
   }

   public static int getStunGroupCount() {
      return STUN_SERVER_GROUPS.size();
   }

   // 连接级重置: 网络可能已变, 强制失效本地IP/IPv6缓存, 避免换网络后仍用旧值
   public static void clearLocalCaches() {
      cachedLocalIp = null;
      localIpCacheTime = 0L;
      cachedIpv6Reachable = null;
      ipv6CacheTime = 0L;
   }

   public static List<String> getAllStunUrls() {
      return STUN_SERVER_GROUPS.stream().flatMap(Collection::stream).toList();
   }

   public static List<List<String>> getStunServerGroups() {
      return STUN_SERVER_GROUPS;
   }

   public static boolean isNatTypeSymmetric(String natType) {
      return "symmetric".equals(natType) || "symmetric_easy_inc".equals(natType) || "symmetric_easy_dec".equals(natType);
   }

   public static boolean isEasySymmetric(String natType) {
      return "symmetric_easy_inc".equals(natType) || "symmetric_easy_dec".equals(natType);
   }

   public static boolean isHardSymmetric(String natType) {
      return "symmetric".equals(natType);
   }

   public static String getLocalIpAddress() {
      long now = System.currentTimeMillis();
      if (cachedLocalIp != null && now - localIpCacheTime < 30000L) {
         return cachedLocalIp;
      }

      String ip = probeLocalIpAddress();
      if (ip != null) {
         cachedLocalIp = ip;
         localIpCacheTime = now;
      }

      return ip;
   }

   private static String probeLocalIpAddress() {
      String best = null;
      int bestScore = Integer.MIN_VALUE;
      try {
         Enumeration<NetworkInterface> interfaces = NetworkInterface.getNetworkInterfaces();

         while (interfaces.hasMoreElements()) {
            NetworkInterface ni = interfaces.nextElement();
            if (!ni.isLoopback() && !ni.isVirtual() && ni.isUp()) {
               Enumeration<InetAddress> addrEnum = ni.getInetAddresses();

               while (addrEnum.hasMoreElements()) {
                  InetAddress addr = addrEnum.nextElement();
                  if (addr instanceof Inet4Address && !addr.isLoopbackAddress()) {
                     String ip = addr.getHostAddress();
                     if (!ip.startsWith("127.")) {
                        // 多候选打分选优，不再取首个（网卡顺序干扰）
                        int score = scoreLocalCandidate(ip);
                        if (score > bestScore) {
                           bestScore = score;
                           best = ip;
                        }
                     }
                  }
               }
            }
         }
      } catch (Exception e) {
         VoxLinkMod.LOGGER.warn("[StunDetector] Get local IP failed: {}", e.getMessage());
      }

      return best;
   }

   /** 候选打分：RFC1918 优先，VBox 默认段垫底，26/8 等 VPN 段次之 */
   private static int scoreLocalCandidate(String ip) {
      int o2 = secondOctet(ip);
      int score;
      if (ip.startsWith("10.") || ip.startsWith("192.168.") || (ip.startsWith("172.") && o2 >= 16 && o2 <= 31)) {
         score = 40; // RFC1918 局域网段优先
      } else if (ip.startsWith("26.") || (ip.startsWith("100.") && o2 >= 64 && o2 <= 127)) {
         score = 20; // Radmin/Tailscale 等 VPN 段次之
      } else {
         score = 10;
      }

      if (ip.startsWith("192.168.56.")) {
         score -= 100; // VBox Host-Only 默认段，仅唯一候选时兜底
      }

      return score;
   }

   private static int secondOctet(String ip) {
      try {
         return Integer.parseInt(ip.split("\\.")[1]);
      } catch (Exception e) {
         return -1;
      }
   }

   public static boolean verifyIPv6Connectivity() {
      long now = System.currentTimeMillis();
      if (cachedIpv6Reachable != null && now - ipv6CacheTime < 60000L) {
         return cachedIpv6Reachable;
      }

      boolean result = ConnectionFallback.verifyIPv6Connectivity();
      cachedIpv6Reachable = result;
      ipv6CacheTime = now;
      return result;
   }

   /**
    * 实验室开关：禁 LAN 直连。同网段也返回 false，逼流程走公网 UDP 打洞。
    * 只为在单网段环境里复现"跨 NAT 打洞"，生产构建不调用。
    */
   private static volatile boolean labDisableLan = false;

   public static void labDisableLan() {
      labDisableLan = true;
   }

   public static boolean isSameLan(String hostLocalIp) {
      if (labDisableLan) {
         VoxLinkMod.LOGGER.info("[StunDetector] LAB: LAN disabled, hostIp={}", hostLocalIp);
         return false;
      }
      String myLocalIp = getLocalIpAddress();
      if (myLocalIp != null && hostLocalIp != null) {
         try {
            String[] myParts = myLocalIp.split("\\.");
            String[] hostParts = hostLocalIp.split("\\.");
            if (myParts.length == 4 && hostParts.length == 4) {
               boolean same = myParts[0].equals(hostParts[0]) && myParts[1].equals(hostParts[1]) && myParts[2].equals(hostParts[2]);
               if (same) {
                  VoxLinkMod.LOGGER.info("[StunDetector] LAN check: myIp={} hostIp={} same LAN", myLocalIp, hostLocalIp);
               }

               return same;
            }
         } catch (Exception e) {
            VoxLinkMod.LOGGER.warn("[StunDetector] LAN check failed: {}", e.getMessage());
         }

         return false;
      } else {
         return false;
      }
   }
}
