package org.toltec.browsers_files.tunnel;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;

/**
 * Настройки клиента тоннеля, заданные на вкладке «Прокси» (data/reverse-proxy.json).
 * <p>
 * {@code protocol}:
 * <ul>
 *   <li>{@value #PROTOCOL_BUILTIN} (по умолчанию) — свой протокол, пара с {@link TunnelServer}
 *       этой же программы (см. {@link TunnelClient});</li>
 *   <li>{@value #PROTOCOL_WSRV1} — совместимость со входящим реверсивным прокси ДРУГОЙ программы,
 *       уже отдельно запущенным (см. {@link WsrvOutClient}). В этом случае {@code serverHost}/
 *       {@code serverPort} — это адрес и «порт связи» того входящего, а {@code linkKey} —
 *       его общий ключ (если задан на той стороне).</li>
 * </ul>
 */
@JsonIgnoreProperties(ignoreUnknown = true) // в файле прежней версии есть поле password
public record ReverseProxySettings(String serverHost, int serverPort, boolean autoConnect,
                                    String protocol, String linkKey) {

    static final String PROTOCOL_BUILTIN = "builtin";
    static final String PROTOCOL_WSRV1 = "wsrv1";

    public ReverseProxySettings {
        serverHost = serverHost == null ? "" : serverHost.trim();
        protocol = protocol == null || protocol.isBlank() ? PROTOCOL_BUILTIN : protocol.trim();
        linkKey = linkKey == null ? "" : linkKey;
    }

    boolean isWsrv1() {
        return PROTOCOL_WSRV1.equals(protocol);
    }
}
