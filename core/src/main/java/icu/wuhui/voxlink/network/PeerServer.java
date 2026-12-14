package icu.wuhui.voxlink.network;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import icu.wuhui.voxlink.VoxLinkMod;
import icu.wuhui.voxlink.compat.GeyserCompat;
import icu.wuhui.voxlink.compat.ViaCompat;
import icu.wuhui.voxlink.platform.ClientInfo;
import icu.wuhui.voxlink.room.RoomInfo;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/// 本机 /info 服务。
///
/// 曾用 JDK HttpServer，其 HTTP-Dispatcher 线程非守护，JVM 退出时永远等它，
/// 而关闭它的钩子又要等 JVM 开始退出 —— 互相等死，退出必被看门狗判崩溃。
/// 改为自建 ServerSocket + 守护线程，语义不变。
public class PeerServer {
    private static final Logger LOGGER = LoggerFactory.getLogger("voxlink-peer");
    private static final Gson GSON = new Gson();
    private static final String INFO_PATH = "/info";
    private static final int MAX_HEAD_BYTES = 16 * 1024;
    private static final int HEAD_READ_TIMEOUT_MS = 5000;
    private static final long STOP_GRACE_MS = 1000L;
    private static final byte[] UNAUTHORIZED = "{\"error\":\"unauthorized\"}".getBytes(StandardCharsets.UTF_8);

    private static volatile ServerSocket listener;
    private static volatile Thread acceptThread;
    private static volatile int port = -1;
    private static volatile ExecutorService peerExecutor = null;
    private static volatile String cachedGameVersion = "";
    private static volatile int cachedProtocolVersion = 0;
    private static volatile List<Map<String, String>> cachedMods = Collections.emptyList();

    //Java21+用虚拟线程, Java17 fallback到cachedThreadPool, --release 17编译兼容
    private static ExecutorService newVirtualThreadExecutor() {
        try {
            var m = Executors.class.getMethod("newVirtualThreadPerTaskExecutor");
            return (ExecutorService) m.invoke(null);
        } catch (Exception e) {
            return Executors.newCachedThreadPool(r -> {
                Thread t = new Thread(r, "voxlink-peer");
                t.setDaemon(true);
                return t;
            });
        }
    }

    public static synchronized int start() {
        if (listener != null) return port;
        try {
            //Windows 上 backlog 太小会漏拒瞬时并发连接, 直接给足
            ServerSocket socket = new ServerSocket(0, 200, InetAddress.getLoopbackAddress());
            listener = socket;
            peerExecutor = newVirtualThreadExecutor();
            port = socket.getLocalPort();
            Thread t = new Thread(PeerServer::acceptLoop, "VoxLink-PeerAccept");
            t.setDaemon(true);
            acceptThread = t;
            t.start();
            refreshCache();
            LOGGER.info("Peer server started, port {}", port);
            return port;
        } catch (IOException e) {
            LOGGER.error("Peer server start failed: {}", e.getMessage());
            return -1;
        }
    }

    public static synchronized void stop() {
        ServerSocket server = listener;
        listener = null;
        port = -1;
        if (server != null) {
            try {
                server.close();
            } catch (IOException ignored) {
            }
        }
        Thread t = acceptThread;
        acceptThread = null;
        if (t != null) {
            t.interrupt();
        }
        ExecutorService executor = peerExecutor;
        peerExecutor = null;
        if (executor != null) {
            executor.shutdown();
            try {
                if (!executor.awaitTermination(STOP_GRACE_MS, TimeUnit.MILLISECONDS)) {
                    executor.shutdownNow();
                }
            } catch (InterruptedException ie) {
                executor.shutdownNow();
                Thread.currentThread().interrupt();
            }
        }
    }

    public static int getPort() {
        return port;
    }

    private static void acceptLoop() {
        while (true) {
            ServerSocket server = listener;
            if (server == null || server.isClosed()) {
                return;
            }
            Socket client;
            try {
                client = server.accept();
            } catch (SocketException closed) {
                return;
            } catch (IOException e) {
                //已关服就是正常收摊; 其余偶发错误小睡后续接, 别静默报废服务
                if (server.isClosed()) {
                    return;
                }
                LOGGER.debug("Peer accept error: {}", e.getMessage());
                try {
                    Thread.sleep(50L);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }
            ExecutorService executor = peerExecutor;
            try {
                if (executor == null || executor.isShutdown()) {
                    closeQuietly(client);
                    return;
                }
                executor.execute(() -> handleConnection(client));
            } catch (RuntimeException rejected) {
                closeQuietly(client);
            }
        }
    }

    private static void handleConnection(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(HEAD_READ_TIMEOUT_MS);
            InputStream in = socket.getInputStream();
            OutputStream out = socket.getOutputStream();
            String head = readHead(in);
            if (head == null) {
                return;
            }
            int lineEnd = head.indexOf("\r\n");
            String requestLine = lineEnd >= 0 ? head.substring(0, lineEnd) : head;
            //请求行形如 "GET /info?token=x HTTP/1.1", 容忍多空格
            String[] parts = requestLine.split(" +");
            if (parts.length < 2) {
                writeResponse(out, 400, "Bad Request", "text/plain", "bad request".getBytes(StandardCharsets.UTF_8));
                return;
            }
            String target = parts[1];
            int queryAt = target.indexOf('?');
            String path = queryAt >= 0 ? target.substring(0, queryAt) : target;
            String query = queryAt >= 0 ? target.substring(queryAt + 1) : null;
            if (!INFO_PATH.equals(path)) {
                writeResponse(out, 404, "Not Found", "text/plain", "not found".getBytes(StandardCharsets.UTF_8));
                return;
            }
            RoomInfo room = VoxLinkMod.getRoomManager() != null ? VoxLinkMod.getRoomManager().getCurrentRoom() : null;
            String roomToken = room != null ? room.getToken() : null;
            String token = parseToken(query);
            // 常量时间比较, 防逐字节猜测房间令牌
            boolean tokenValid = roomToken != null && token != null
                    && MessageDigest.isEqual(token.getBytes(StandardCharsets.UTF_8), roomToken.getBytes(StandardCharsets.UTF_8));
            if (!tokenValid) {
                writeResponse(out, 403, "Forbidden", "application/json", UNAUTHORIZED);
                return;
            }
            JsonObject info = buildInfo();
            byte[] data = GSON.toJson(info).getBytes(StandardCharsets.UTF_8);
            writeResponse(out, 200, "OK", "application/json", data);
        } catch (SocketTimeoutException timeout) {
            //读头超时: 丢弃该连接
        } catch (Exception e) {
            LOGGER.debug("Peer request failed: {}", e.getMessage());
        }
    }

    private static String readHead(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(512);
        int matched = 0;
        byte[] end = {'\r', '\n', '\r', '\n'};
        while (true) {
            int b = in.read();
            if (b < 0) {
                return null;
            }
            buf.write(b);
            if ((byte) b == end[matched]) {
                matched++;
                if (matched == end.length) {
                    return buf.toString(StandardCharsets.ISO_8859_1.name());
                }
            } else {
                // \r\n\r\n 无自重叠前缀, 失配只看当前字节是不是新的开头
                matched = (byte) b == end[0] ? 1 : 0;
            }
            if (buf.size() > MAX_HEAD_BYTES) {
                return null;
            }
        }
    }

    private static String parseToken(String query) {
        if (query == null || query.isEmpty()) {
            return null;
        }
        for (String param : query.split("&")) {
            String[] kv = param.split("=", 2);
            if (kv.length == 2 && "token".equals(kv[0])) {
                try {
                    return URLDecoder.decode(kv[1], StandardCharsets.UTF_8);
                } catch (IllegalArgumentException badEscape) {
                    return null;
                }
            }
        }
        return null;
    }

    private static void writeResponse(OutputStream out, int status, String reason, String contentType, byte[] body)
            throws IOException {
        String head = "HTTP/1.1 " + status + " " + reason + "\r\n"
                + "Content-Type: " + contentType + "\r\n"
                + "Content-Length: " + body.length + "\r\n"
                + "Connection: close\r\n\r\n";
        out.write(head.getBytes(StandardCharsets.ISO_8859_1));
        out.write(body);
        out.flush();
    }

    private static void closeQuietly(Socket socket) {
        if (socket != null) {
            try {
                socket.close();
            } catch (IOException ignored) {
            }
        }
    }

    public static void refreshCache() {
        // loader 差异收敛到 ClientInfo 注入：install 时缓存的已启动版本快照
        try {
            cachedGameVersion = ClientInfo.gameVersion();
        } catch (Exception ignored) {
        }
        try {
            cachedProtocolVersion = ViaCompat.isViaLoaded() ? ViaCompat.getServerProtocolVersion() : 0;
        } catch (Exception e) {
            LOGGER.debug("Failed to get protocol version: {}", e.getMessage());
        }
        try {
            List<Map<String, String>> mods = ClientInfo.installedMods();
            List<Map<String, String>> copy = new java.util.ArrayList<>();
            if (mods != null) {
                for (Map<String, String> m : mods) {
                    Map<String, String> entry = new LinkedHashMap<>();
                    if (m != null) {
                        entry.putAll(m);
                    }
                    copy.add(entry);
                }
            }
            cachedMods = Collections.unmodifiableList(copy);
        } catch (Exception e) {
            LOGGER.debug("Failed to get mod list: {}", e.getMessage());
        }
    }

    private static JsonObject buildInfo() {
        JsonObject info = new JsonObject();
        var rm = VoxLinkMod.getRoomManager();
        if (rm == null) {
            info.addProperty("error", "RoomManager not initialized");
            return info;
        }
        RoomInfo room = rm.getCurrentRoom();
        if (room != null) {
            info.addProperty("hasRoom", true);
            info.addProperty("code", room.getCode());
            info.addProperty("name", room.getName());
            info.addProperty("currentPlayers", room.getCurrentPlayers());
            info.addProperty("maxPlayers", room.getMaxPlayers());
            info.addProperty("hasPassword", room.hasPassword());
            info.addProperty("category", room.getCategory() != null ? room.getCategory() : "other");
            info.addProperty("natType", room.getNatType());
            info.addProperty("hostPort", room.getHostPort());
            info.addProperty("bedrockPort", room.getBedrockPort());
            info.addProperty("protocolVersion", room.getServerProtocolVersion());
        } else {
            info.addProperty("hasRoom", false);
        }

        info.addProperty("gameVersion", cachedGameVersion);
        info.addProperty("serverProtocolVersion", cachedProtocolVersion);
        info.addProperty("geyserLoaded", GeyserCompat.isGeyserLoaded());
        info.addProperty("voxlinkVersion", VoxLinkMod.MOD_VERSION);
        info.add("mods", GSON.toJsonTree(cachedMods));

        return info;
    }
}
