## English
# VoxLink

Play with your friends, or find new ones in the lobby :D

## Links

| | |
|---|---|
| Official Website | https://link.voxdev.top/ |
| Standalone App | https://github.com/AUGUHDAR/VoxLink-app |
| Standalone App (Gitee mirror) | https://gitee.com/AUGUHDAR/VoxLink-app |
| MC Wiki (mcmod.cn) | https://www.mcmod.cn/class/28295.html |
| Modrinth | https://modrinth.com/mod/voxlink |
| CurseForge | https://www.curseforge.com/minecraft/mc-mods/voxlink |
| QQ Group | https://qm.qq.com/cgi-bin/qm/qr?k=OEkk9L8m8jdFMkbGDhKZs0u2U0azLAPo&jump_from=webapi |
| Discord | https://discord.gg/XaAFxvzPDS |

---

## How to play

Open your world to LAN, create a room, get a **6-digit code**, and send it to your friend. They enter the code and join. No port forwarding, no router settings, no server, and no need to know what a public IP is. Install the mod, make a room, share the code, that's it.

Usually it connects within seconds. Connection speed and success rate depend on both sides' network: same-ISP home broadband works almost every time, while campus networks, office networks and phone hotspots can be less reliable. When direct punching fails, VoxLink falls back to peer relay or TURN relay automatically. If the first attempt is flaky, restarting the game on both sides can refresh NAT ports. Punching strategies are still being improved.

## Terracotta

Starting from **1.0.4**, VoxLink works alongside **Terracotta** (optional, not required). You can download and enable it in the settings screen. It lets VoxLink connect with other Terracotta-based tools, and in native VoxLink rooms both punching methods run in parallel.

Terracotta is developed by [burningtnt](https://github.com/burningtnt/Terracotta) under AGPL-3.0. Its binary is downloaded from official releases and verified with SHA-256. Due to sandboxing, Terracotta can't run on Android for now. Inside VoxLink it also can't read the Terracotta copy bundled with your launcher.

## When punching fails

- **Reverse punch**: when one side's NAT blocks forward punching, the other side sends the connection request the opposite way.
- **Peer relay**: if direct connection isn't possible (both sides on symmetric NAT, for example), VoxLink picks a player with a suitable connection from public rooms and relays traffic through their client. Traffic never goes through the server, and the relay player shouldn't notice any real impact.
- **TURN relay**: for networks where hole punching keeps failing, traffic goes through a public relay server. Starting from **1.2.0**, VoxLink switches to TURN automatically when needed. While on relay, it keeps trying P2P in the background for 6 minutes and switches back smoothly if it succeeds; builds before 1.2.3 retry for 10 minutes.

Relay can be turned off in settings at any time. With it off, your client neither relays for others nor uses other players as relay.

Thanks to **XIOPNM**, who joined over 300 remote tests out of 700+ total.

## Host mod sync

Added in **1.1.2**. When joining a room, VoxLink can fetch the host's mod list and download the mods you're missing. Restart Minecraft manually after downloading.

Up to 1.1.9, lookups and downloads used Modrinth. **1.2.0+** added CurseForge. On **1.2.3+**, if a mod downloads too slowly or isn't listed on either platform, VoxLink can pull it straight from the host's mods folder through a relay server after you agree to it.

VoxLink checks dependency completeness and catches version differences between your mods and the host's, but it cannot detect mod conflicts or crash risks. Joining a stranger's room that forces client-side mods is safer with a clean instance (VoxLink and Fabric API only). The feature can be turned off in the simple settings page.

## Rooms and lobby

Rooms have no player limit and offline players can join too. Public room names and custom tags go through AI moderation before they show up. In our tests, ping between Guangdong and Jiangxi was around 15–20 ms; actual latency depends on both networks.

Public rooms appear in the lobby with tags for filtering. The lobby doesn't expose player IPs. You can browse it on the web or in game: copy the room code from the web, or join directly from the mod.

Since **1.2.0**, the lobby also lists interop rooms from **Happy Link**. You can join Happy Link rooms directly from VoxLink, and the other way around. Happy Link also provides a TURN relay server for VoxLink.

## Compatibility

Works with Simple Voice Chat and ViaFabric (plus the rest of the ViaVersion family).

Supports **Forge, NeoForge and Fabric** on Minecraft **1.20 and above**. The mod includes 12 languages: English, Simplified Chinese, Traditional Chinese, Japanese, Korean, French, German, Spanish, Russian, Portuguese (Brazil), Arabic and Classical Chinese.

## Standalone app

There's also a separate VoxLink app that works across game versions and can even tunnel other games. It runs on Windows, Linux, macOS and Android, with no mod installation needed. Download or browse the source from the links above. A CLI build is available for developers.

## Found a bug?

Report it on GitHub: https://github.com/AUGUHDAR/VoxLink/issues

Please attach the logs from both host and joiner:

```
.minecraft/versions/<version>/logs/latest.log
```

Starting from **1.1.0**, logs are uploaded automatically to help improve punch success rates. You can turn this off in settings. VoxLink doesn't upload or expose private information. In-game feedback arrived in **1.1.7**.

Mention both sides' network type (home broadband, campus network, phone hotspot, etc.) when reporting. It makes issues much easier to track down.

## How it works

Before punching, VoxLink probes the local network and NAT type, then picks the best punching strategy. The strategy takes some inspiration from EasyTier. After the connection is up, Minecraft traffic runs over VoxLink's own reliable UDP transport.

The signaling server only exchanges addresses during connection setup. Game data stays peer-to-peer and never passes through the server. The mod is pure Java with no native dependencies and runs on Windows, Linux, macOS and Android. Some code was written with help from AI.

Website: `https://link.voxdev.top/`

## Server address migration

> **Starting November 11, 2026, versions below 1.2.1 can no longer connect.** Update to **1.2.1 or later**, or open `config/voxlink.json` and change `serverUrl` from `https://p2p.wuhui.icu` to `https://link.voxdev.top`. Versions 1.2.1 and above are out of beta.

---

## 中文

# VoxLink

与好友快速联机，或在大厅寻找志同道合的伙伴 :D

## 相关链接

| | |
|---|---|
| 官网 | https://link.voxdev.top/ |
| 独立应用端 | https://github.com/AUGUHDAR/VoxLink-app |
| 独立应用端（Gitee 镜像） | https://gitee.com/AUGUHDAR/VoxLink-app |
| MC百科 | https://www.mcmod.cn/class/28295.html |
| Modrinth | https://modrinth.com/mod/voxlink |
| CurseForge | https://www.curseforge.com/minecraft/mc-mods/voxlink |
| QQ群 | https://qm.qq.com/cgi-bin/qm/qr?k=OEkk9L8m8jdFMkbGDhKZs0u2U0azLAPo&jump_from=webapi |
| Discord | https://discord.gg/XaAFxvzPDS |

---

## 如何游玩

打开存档并开启局域网，创建房间，得到一个 **6 位房间码**，发给好友，对方输入即可加入。不需要端口映射，不用改路由器，不用租服务器，也不必知道公网 IP 是什么。装好模组，创建房间，分享房间码就行。

通常几秒内就能连上。实际速度和成功率取决于双方网络：同运营商的家用宽带基本都能连，校园网、企业网和手机热点就不一定了。直连打洞失败时，VoxLink 会自动尝试玩家中继或 TURN 中继兜底。第一次连接不稳的话，双方重启游戏刷新一下 NAT 端口通常会有帮助。打洞策略也还在持续优化。

## 陶瓦联机

从 **1.0.4** 开始，VoxLink 兼容 **陶瓦（Terracotta）**（非依赖，非必装）。可以在设置界面下载并启用。启用后能与其他支持陶瓦的工具互通；进入 VoxLink 原生房间时，两套打洞方案会并行运行。

陶瓦由 [burningtnt](https://github.com/burningtnt/Terracotta) 开发，遵循 AGPL-3.0 协议。其二进制从官方 Release 下载并做 SHA-256 校验。受沙箱限制，陶瓦目前无法在安卓设备上运行；在 VoxLink 里也无法直接读取启动器自带的陶瓦。

## 直连失败时

- **逆向打洞**：一方 NAT 不适合正向打洞时，由另一方反向发起连接请求。
- **玩家中继**：双方确实无法直连时（比如都是对称 NAT），VoxLink 会从大厅当前在线的公开房间玩家中挑选网络条件合适的一位作为中继节点，由该玩家的客户端转发流量。流量不经过服务器，中继玩家基本无感知。
- **TURN 中继**：打洞一直不成功时，改由公网中继服务器转发。**1.2.0** 起会自动切换到 TURN。走中继期间，后台会继续尝试 P2P，成功后平滑切回；1.2.3 起后台重试时间为 6 分钟，更早的 1.2.x 版本为 10 分钟。

中继可以在设置中随时关闭。关闭后既不为别人中继，也无法使用别人的中继。

感谢 **XIOPNM** 在 700+ 次测试中参与异地测试 300+ 次。

## 获取房主模组

**1.1.2** 加入。加入房间时，VoxLink 可以拉取房主的模组清单，并下载你缺失的模组。下载完成后需要手动重启 Minecraft。

1.1.9 及以前，模组查询和下载都走 Modrinth；**1.2.0+** 接入了 CurseForge。**1.2.3+** 如果遇到模组下载过慢，或在两个平台都找不到，经你同意后，会通过中继服务器直接从房主的 mods 文件夹拉取。

这个功能会校验依赖是否完整，也能识别本地模组和房主模组之间的版本差异，但无法检测模组冲突和崩溃风险。加入陌生人强制要求客户端模组的房间时，用只装了 VoxLink 和 Fabric API 的纯净客户端会更稳妥。功能可在“简单配置”页面关闭。

## 房间与大厅

房间没有人数上限，离线玩家也能进入。公开显示的房间名和自定义标签会经过 AI 审核。测试时广东到江西的延迟约 15–20 ms，实际延迟取决于双方网络。

创建房间时选择公开，房间就会出现在大厅中并按标签分类。大厅不会暴露玩家 IP。网页端和游戏内都能浏览房间列表：网页端可以复制房间码，游戏内可以直接加入。

**1.2.0** 起，大厅也会显示 **Happy Link** 的互通房间。在 VoxLink 里可以直接加入 Happy Link 玩家的房间，反过来也一样。Happy Link 还为 VoxLink 提供了 TURN 中继服务器。

## 兼容性

兼容 Simple Voice Chat 和 ViaFabric（以及 ViaVersion 全家桶）。

支持 **Forge、NeoForge 和 Fabric**，覆盖 Minecraft **1.20 及以上**版本。模组内置 12 种语言：English、简体中文、繁體中文、日本語、한국어、Français、Deutsch、Español、Русский、Português (Brasil)、العربية、文言文。

## 独立应用端

另外还有一个独立的 VoxLink 应用端，无视游戏版本，甚至能给其他游戏联机。支持 Windows、Linux、macOS 和安卓，不需要安装模组。下载和源码见上方链接。开发者还可以使用 CLI 版本。

## 遇到 Bug 怎么办

到 GitHub 提交 Issue：https://github.com/AUGUHDAR/VoxLink/issues

请附上房主和加入者双方的日志：

```
.minecraft/versions/版本名/logs/latest.log
```

**1.1.0** 起日志会自动上传，用来改进打洞成功率，可在设置中关闭。VoxLink 不会上传或暴露隐私信息。**1.1.7** 起游戏内也加了反馈入口。

反馈时请说明双方网络类型（家用宽带、校园网、手机热点等），会更容易定位问题。

## 技术原理

打洞前，VoxLink 会先探测本地网络环境和 NAT 类型，再选择对应的打洞策略。策略部分参考了 EasyTier。连接建立后，Minecraft 流量通过 VoxLink 自研的可靠 UDP 传输承载。

信令服务器只在连接阶段交换双方地址，游戏数据全程 P2P 直连，不经过服务器。模组为纯 Java 实现，没有原生依赖，支持 Windows、Linux、macOS 和 Android。部分代码由 AI 辅助生成。

官网：`https://link.voxdev.top/`

## 服务器地址迁移

> **自 2026 年 11 月 11 日起，低于 1.2.1 的版本将无法连接。** 请升级到 **1.2.1 或更高版本**，或打开 `config/voxlink.json`，将 `serverUrl` 从 `https://p2p.wuhui.icu` 改为 `https://link.voxdev.top`。1.2.1 及以上版本已结束 Beta。