package com.neethu.talkshowsidecar;

/**
 * mock 模式：循环广播一组模拟事件，节奏贴近真实直播间（开场弹幕簇、点赞、两级
 * 礼物、关注、进场）。无需直播间 URL/cookie/浏览器，联调 app 全链路（§6.4 的
 * PC 端对应物；手机内还有 assets/talkshow/danmaku_sim.json 的 app 内回放）。
 */
final class MockRunner {

    private MockRunner() {
    }

    /** 一轮脚本：事件 + 相对上一条的间隔毫秒。 */
    private record Step(int delayMs, String line) {
    }

    static void run(SidecarServer server, int intervalSec) throws InterruptedException {
        int step = Math.max(1, intervalSec) * 1000;
        // 轮次事件（聊天/点赞/关注/进场）按 intervalSec 节奏走；礼物每 6 轮插一次
        String[][] script = {
                {"enter", "路人甲", ""},
                {"chat", "路人甲", "两个主播谁更帅？"},
                {"chat", "爱吃火锅", "豆包唱歌来一个"},
                {"chat", "爱吃火锅", "大肥鱼你会啥才艺"},
                {"like", "爱吃火锅", "50"},
                {"follow", "路人甲", ""},
                {"chat", "深夜诗人", "这个话题有深度啊"},
                {"chat", "深夜诗人", "AI 直播算不算创新"},
                {"gift", "土豪哥", "小心心"},
                {"chat", "摸鱼达人", "上班偷偷看直播哈哈"},
                {"enter", "摸鱼达人", ""},
                {"chat", "潜水员", "扣 1 催更才艺"},
                {"chat", "潜水员", "扣 1"},
                {"gift", "土豪哥", "嘉年华"},
                {"chat", "潜水员", "嘉年华排面！"},
        };
        int i = 0;
        while (true) {
            String[] row = script[i % script.length];
            switch (row[0]) {
                case "chat" -> server.broadcastEvent(EventJson.chat(row[1], row[2]));
                case "like" -> server.broadcastEvent(EventJson.like(row[1], parseCount(row[2])));
                case "gift" -> server.broadcastEvent(EventJson.gift(row[1], row[2], 1));
                case "follow" -> server.broadcastEvent(EventJson.follow(row[1]));
                case "enter" -> server.broadcastEvent(EventJson.enter(row[1]));
                default -> { /* 不可能 */ }
            }
            i++;
            Thread.sleep(step);
        }
    }

    private static long parseCount(String s) {
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return 1;
        }
    }
}
