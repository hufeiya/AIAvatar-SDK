package com.neethu.talkshowsidecar;

/**
 * 双人脱口秀 PC sidecar 主入口（docs/talkshow-feasibility.md §6.3 路线 B）。
 *
 * 职责：在 PC 上跑完整依赖的 live-room-watcher（抖音 Hack 模式，Playwright 在桌面
 * JVM 原生可用），把弹幕/点赞/礼物/关注/进场事件映射成 app 侧 DanmakuCodec 约定的
 * 「一行一事件 JSON」，经 WebSocket 广播给手机 app（SidecarDanmakuSource）。
 * 另提供 --mock 模式（循环发模拟事件），无 cookie/浏览器即可联调全链路。
 *
 * 用法：
 *   talkshow-sidecar --room https://live.douyin.com/xxxx [--port 19046]
 *   talkshow-sidecar --mock [--interval 4] [--port 19046]
 */
public final class SidecarMain {

    public static void main(String[] args) throws Exception {
        String roomUrl = null;
        int port = 19046;
        int mockIntervalSec = 4;
        boolean mock = false;

        for (int i = 0; i < args.length; i++) {
            switch (args[i]) {
                case "--room" -> roomUrl = (++i < args.length) ? args[i] : null;
                case "--mock" -> mock = true;
                case "--port" -> port = (++i < args.length) ? Integer.parseInt(args[i]) : port;
                case "--interval" -> mockIntervalSec = (++i < args.length) ? Integer.parseInt(args[i]) : mockIntervalSec;
                case "--help", "-h" -> {
                    printUsage();
                    return;
                }
                default -> {
                    System.err.println("未知参数: " + args[i]);
                    printUsage();
                    System.exit(2);
                }
            }
        }

        if (!mock && roomUrl == null) {
            printUsage();
            System.exit(2);
            return;
        }

        SidecarServer server = new SidecarServer(port);
        server.start();
        System.out.println("[sidecar] 监听 ws://0.0.0.0:" + port + "（手机设置面板 sidecar_url 填 ws://<本机局域网IP>:" + port + "）");

        if (mock) {
            System.out.println("[sidecar] mock 模式：每 " + mockIntervalSec + "s 循环广播模拟事件（无需直播间/cookie）");
            MockRunner.run(server, mockIntervalSec);
        } else {
            System.out.println("[sidecar] douyin 模式（Playwright 会弹出 Chromium 窗口，请勿关闭）：" + roomUrl);
            DouyinRunner.run(server, roomUrl);
        }

        // watcher 内部有非守护 keep-alive 线程 + 本线程阻塞即可，进程常驻由 Ctrl+C 结束
        Thread.currentThread().join();
    }

    private static void printUsage() {
        System.out.println("""
                用法:
                  --room <直播间URL>   抖音直播间地址（https://live.douyin.com/xxxx），Playwright 路线
                  --mock              模拟弹幕循环（联调用，无需直播间）
                  --port <N>          WS 监听端口（默认 19046）
                  --interval <秒>     mock 事件间隔（默认 4）""");
    }
}
