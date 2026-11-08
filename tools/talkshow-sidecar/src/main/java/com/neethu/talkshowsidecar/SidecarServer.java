package com.neethu.talkshowsidecar;

import org.java_websocket.WebSocket;
import org.java_websocket.handshake.ClientHandshake;
import org.java_websocket.server.WebSocketServer;

import java.net.InetSocketAddress;

/**
 * WS 服务端：把事件行广播给所有已连接客户端（手机 app）。app 侧
 * SidecarDanmakuSource 连上后只收不发（收到消息仅打印），断线重连在 app 侧自理，
 * 本端零状态：无握手校验、无会话，广播给全部连接即可。
 */
final class SidecarServer extends WebSocketServer {

    SidecarServer(int port) {
        super(new InetSocketAddress(port));
    }

    /** 广播一行事件给所有客户端，并回显到控制台（无客户端也照发，方便观察）。 */
    void broadcastEvent(String line) {
        broadcast(line);
        System.out.println("[发] " + line);
    }

    @Override
    public void onOpen(WebSocket conn, ClientHandshake handshake) {
        System.out.println("[sidecar] 客户端接入 " + conn.getRemoteSocketAddress()
                + "（当前在线 " + getConnections().size() + "）");
    }

    @Override
    public void onClose(WebSocket conn, int code, String reason, boolean remote) {
        System.out.println("[sidecar] 客户端断开 " + conn.getRemoteSocketAddress()
                + "（当前在线 " + getConnections().size() + "）");
    }

    @Override
    public void onMessage(WebSocket conn, String message) {
        // app 不发数据；收到即回显（调试用）
        System.out.println("[收] " + conn.getRemoteSocketAddress() + ": " + message);
    }

    @Override
    public void onError(WebSocket conn, Exception ex) {
        System.err.println("[sidecar] 连接异常: " + ex.getMessage());
    }

    @Override
    public void onStart() {
        // 主入口已打印监听地址；此处等待首个连接即可
    }
}
