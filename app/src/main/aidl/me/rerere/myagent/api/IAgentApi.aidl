// IAgentApi.aidl — CyIME(键盘) → MyAgent(agent) 的一次性问答通道。
// 签名级权限保护：只有同 key 签名的键盘才能 bind。
package me.rerere.myagent.api;

interface IAgentApi {
    String connect();
    int getApiVersion();
    // mode: ask | reply | rewrite | translate | summary
    String ask(String token, String text, String mode);
    boolean cancel(String token);
}
