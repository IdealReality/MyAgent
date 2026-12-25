// IMaintenance.aidl — 本应用（agent）维护同签名的 CyIME 键盘。
package com.cyletix.cyime.api;

interface IMaintenance {
    String connect();
    String status();
    String readConfig(String token, String rel);
    boolean writeConfig(String token, String rel, String content);
    String redeploy(String token);
    String recentLogs(String token, int maxLines);
}
