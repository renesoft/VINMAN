package org.toltec.browsers_files.tunnel;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * Настройки реверсивного прокси (тоннеля) — секция {@code app.reverse-proxy.*}
 * в application.properties. См. {@link ReverseProxyManager} для описания того,
 * как режимы SERVER/CLIENT запускаются, и {@link TunnelServer}/{@link TunnelClient}
 * для протокола тоннеля.
 * <pre>{@code
 * # --- машина A: публичный сервер тоннеля ---
 * app.reverse-proxy.mode=server
 * app.reverse-proxy.server.public-port=28701
 * app.reverse-proxy.server.tunnel-port=28702
 *
 * # --- машина B: клиент (например, за NAT, без белого IP) ---
 * app.reverse-proxy.mode=client
 * app.reverse-proxy.client.server-host=A.A.A.A
 * app.reverse-proxy.client.server-port=28702
 * app.reverse-proxy.client.local-port=28703
 * }</pre>
 * После этого на машине A по адресу {@code http://A.A.A.A:28701/} открывается
 * страница приложения машины B (console.html/profiles.html), а на самой машине B
 * та же страница дополнительно доступна напрямую по {@code http://B:28703/}.
 */
@Component
@ConfigurationProperties(prefix = "app.reverse-proxy")
public class ReverseProxyProperties {

    public enum Mode {OFF, SERVER, CLIENT}

    /** off (по умолчанию) — выключено; server — принимает браузеры и клиента; client — подключается к серверу. */
    private Mode mode = Mode.OFF;

    /** Куда проксируются запросы. По умолчанию — само это же Spring-приложение. */
    private String targetHost = "127.0.0.1";

    /** 0 (по умолчанию) = взять server.port этого же приложения, см. {@link ReverseProxyManager}. */
    private int targetPort = 0;

    private final Server server = new Server();
    private final Client client = new Client();

    public Mode getMode() {
        return mode;
    }

    public void setMode(Mode mode) {
        this.mode = mode;
    }

    public String getTargetHost() {
        return targetHost;
    }

    public void setTargetHost(String targetHost) {
        this.targetHost = targetHost;
    }

    public int getTargetPort() {
        return targetPort;
    }

    public void setTargetPort(int targetPort) {
        this.targetPort = targetPort;
    }

    public Server getServer() {
        return server;
    }

    public Client getClient() {
        return client;
    }

    /** Настройки роли SERVER (app.reverse-proxy.server.*). */
    public static class Server {
        /** Публичный HTTP-порт: сюда заходит браузер по ссылке http://host:PORT/, ответ приходит от клиента через тоннель. */
        private int publicPort = 28701;
        /** Служебный порт для соединений от клиента (control- и data-каналы тоннеля). */
        private int tunnelPort = 28702;

        public int getPublicPort() {
            return publicPort;
        }

        public void setPublicPort(int publicPort) {
            this.publicPort = publicPort;
        }

        public int getTunnelPort() {
            return tunnelPort;
        }

        public void setTunnelPort(int tunnelPort) {
            this.tunnelPort = tunnelPort;
        }
    }

    /** Настройки роли CLIENT (app.reverse-proxy.client.*). */
    public static class Client {
        /** Хост reverse-proxy сервера (его server.tunnel-port). Пусто = не подключаться к серверу (только локальный порт). */
        private String serverHost = "";
        /** Порт reverse-proxy сервера (его server.tunnel-port). */
        private int serverPort = 28702;
        /** Свой локальный порт — отдаёт те же страницы напрямую (прямой релей на target, без шифрования). 0 = выключено. */
        private int localPort = 28703;

        public String getServerHost() {
            return serverHost;
        }

        public void setServerHost(String serverHost) {
            this.serverHost = serverHost;
        }

        public int getServerPort() {
            return serverPort;
        }

        public void setServerPort(int serverPort) {
            this.serverPort = serverPort;
        }

        public int getLocalPort() {
            return localPort;
        }

        public void setLocalPort(int localPort) {
            this.localPort = localPort;
        }
    }
}
