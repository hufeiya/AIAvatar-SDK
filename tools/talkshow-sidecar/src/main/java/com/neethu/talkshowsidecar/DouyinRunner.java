package com.neethu.talkshowsidecar;

import cool.scx.live_room_watcher.impl.douyin_hack.DouYinHackLiveRoomWatcher;

/**
 * douyin 模式：live-room-watcher 0.5.2 的 DouYinHackLiveRoomWatcher 在 startWatch()
 * 内部自己走 Playwright（弹出可见 Chromium 抓 webcast WS 地址与 cookie，见上游源码
 * DouYinHackHelper.getWebSocketOptions），因此本类只需传直播间 URL + 注册五个回调。
 * 回调线程来自 watcher 内部线程池，Java-WebSocket 的 broadcast 线程安全，直接转发。
 *
 * 注意（§6.5 风控）：Hack 路线存在账号风控可能，演示请用小号；上游声明仅供学习。
 */
final class DouyinRunner {

    private DouyinRunner() {
    }

    static void run(SidecarServer server, String roomUrl) {
        DouYinHackLiveRoomWatcher watcher = new DouYinHackLiveRoomWatcher(roomUrl);
        watcher.onChat(chat -> server.broadcastEvent(
                        EventJson.chat(chat.user().nickname(), chat.content())))
                .onLike(like -> server.broadcastEvent(
                        EventJson.like(like.user().nickname(), like.count())))
                .onGift(gift -> server.broadcastEvent(
                        EventJson.gift(gift.user().nickname(), gift.name(), gift.count())))
                .onFollow(follow -> server.broadcastEvent(
                        EventJson.follow(follow.user().nickname())))
                .onUser(user -> server.broadcastEvent(
                        EventJson.enter(user.nickname())));
        System.out.println("[sidecar] 启动 watcher，回调注册完成");
        // startWatch 内部自带重连与 keep-alive 线程；异常直接抛出由外层打印
        watcher.startWatch();
    }
}
