package com.xiaozhi.communication;

import com.xiaozhi.utils.ServerIpProbe;
import jakarta.annotation.PostConstruct;
import jakarta.annotation.Resource;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/**
 * 服务地址提供器 — 负责组装各协议的访问地址
 */
@Component
public class ServerAddressProvider {

    /** WebSocket 路径，与 WebSocketConfig.WS_PATH 保持一致 */
    public static final String WS_PATH = "/ws/xiaozhi/v1/";

    private String websocketAddress;
    private String otaAddress;
    private String udpAddress;
    private String mcpAddress;
    private String serverAddress;

    @Resource
    private ServerIpProbe serverIpProbe;

    @Value("${udp.server.port:1884}")
    private int udpPort;

    @Value("${xiaozhi.server.port:8091}")
    private int serverPort;

    @Value("${xiaozhi.dialogue.port:8092}")
    private int dialoguePort;

    @Value("${xiaozhi.server.domain:}")
    private String domain;

    /**
     * 对外访问地址（公网 IP:端口，如 {@code http://120.55.11.101:8084}），留空表示只用内网。
     *
     * <p><b>为什么需要它（2026-12-06）</b>：原来的内网分支把 OTA 里的 websocket 地址拼成
     * {@code ws://192.168.x.x:8092/...}，设备拿到这个地址只能在同一个局域网里连；
     * 一旦把设备带出去（或用 4G），连第一步 OTA 都回不来。
     *
     * <p><b>为什么不用 {@code xiaozhi.server.domain}</b>：那个分支强制生成
     * {@code wss://ws.<domain>/} 与 {@code https://<domain>/}，要求独立子域名 + 443 + 证书。
     * 本项目的公网入口是 {@code http://IP:8084}（nginx 反代到 frp，再回本地），
     * 路径也是 {@code /ws/} 而不是子域名，形态对不上。
     *
     * <p><b>UDP 为什么不跟着走公网</b>：UDP 用于 WiFi 配网广播（设备在局域网内发现服务），
     * 本来就只能内网，走公网没有意义。所以这里只替换 WS / MCP / OTA / server 四个 HTTP 系地址。
     */
    @Value("${xiaozhi.server.external-base-url:}")
    private String externalBaseUrl;

    @PostConstruct
    private void initializeAddresses() {
        // ★ 优先：外部地址（公网 IP:端口）。设备在外网也能用；代价是同局域网时绕一圈公网。
        if (externalBaseUrl != null && !externalBaseUrl.isBlank()) {
            String base = externalBaseUrl.trim();
            while (base.endsWith("/")) {
                base = base.substring(0, base.length() - 1);
            }
            // http → ws / https → wss，保留原有主机与端口
            String wsBase = base.startsWith("https://")
                    ? "wss://" + base.substring("https://".length())
                    : "ws://" + base.substring(base.startsWith("http://") ? "http://".length() : 0);
            websocketAddress = wsBase + WS_PATH;
            mcpAddress = wsBase + "/ws/mcp/";
            otaAddress = base + "/api/device/ota";
            serverAddress = base;
            // UDP 仍走内网：它只服务于局域网配网广播
            udpAddress = serverIpProbe.getServerIp();
            return;
        }
        if (domain != null && !domain.isEmpty()) {
            udpAddress = "udp." + domain;
            websocketAddress = "wss://ws." + domain + WS_PATH;
            mcpAddress = "wss://mcp." + domain + "/ws/mcp/";
            otaAddress = "https://" + domain + "/api/device/ota";
            serverAddress = "https://" + domain;
        } else {
            String serverIp = serverIpProbe.getServerIp();
            udpAddress = serverIp;
            websocketAddress = "ws://" + serverIp + ":" + dialoguePort + WS_PATH;
            mcpAddress = "ws://" + serverIp + ":" + dialoguePort + "/ws/mcp/";
            otaAddress = "http://" + serverIp + ":" + serverPort + "/api/device/ota";
            serverAddress = "http://" + serverIp + ":" + serverPort;
        }
    }

    public String getUdpAddress() {
        return udpAddress;
    }

    public String getWebsocketAddress() {
        return websocketAddress;
    }

    public String getOtaAddress() {
        return otaAddress;
    }

    public String getMcpAddress() {
        return mcpAddress;
    }

    public String getServerAddress() {
        return serverAddress;
    }

    public String getServerIp() {
        return serverIpProbe.getServerIp();
    }

    public int getServerPort() {
        return serverPort;
    }

    public int getDialoguePort() {
        return dialoguePort;
    }
}
