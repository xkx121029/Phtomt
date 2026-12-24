package com.phoneagent.provider;

/**
 * 观察总线回调（R1）：Provider → 主应用的跨进程事件推送。
 *
 * 单向（oneway）方法不阻塞 Provider 的事件分发；主应用异常/被杀由 RemoteCallbackList 自动清理。
 */
oneway interface IObservationConsumer {

    /**
     * 一帧观察事件（JSON）：
     * {"seq":1,"deviceTimeMs":123456,"stableForMs":120,"eventType":"window_state_changed",
     *  "packageName":"com.example","source":"A11Y_EVENT"}
     * source 取 A11Y_EVENT | FULL_FRAME | SERVICE_DOWN。
     */
    void onObservation(String frameJson);

    /** 订阅失效（token 被回收 / 无障碍服务掉线 / Provider 主动清理） */
    void onSubscriptionClosed(String reason);
}
