package org.toltec.vinman.tunnel;

import com.fasterxml.jackson.databind.ObjectMapper;
import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Управляет реверсивным прокси (тоннелем).
 * <p>
 * SERVER включается только через {@code app.reverse-proxy.mode=server} в application.properties.
 * CLIENT настраивается на вкладке «Прокси»: настройки сохраняются в {@code app.reverse-proxy.settings-file}
 * и имеют приоритет над {@code app.reverse-proxy.client.*}. Пока файла нет, используются properties
 * ({@code mode=client} означает включённое автоподключение).
 */
@Component
public class ReverseProxyManager {

    private static final Logger log = LoggerFactory.getLogger(ReverseProxyManager.class);
    private final ObjectMapper mapper = new ObjectMapper();

    private final ReverseProxyProperties properties;
    private final Environment environment;

    private TunnelServer tunnelServer;
    private ReverseTunnelClient tunnelClient;
    private ReverseProxySettings settings;
    private String startError = "";

    public ReverseProxyManager(ReverseProxyProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    @EventListener(ApplicationReadyEvent.class)
    public synchronized void start() {
        if (isServerMode()) {
            try {
                tunnelServer = new TunnelServer(properties.getServer());
                tunnelServer.start();
            } catch (IOException e) {
                tunnelServer.stop(); // освободить уже занятый порт и потоки
                tunnelServer = null;
                startError = e.getMessage();
                log.error("Не удалось запустить сервер reverse-proxy: {}", e.getMessage(), e);
            }
        } else if (settings().autoConnect()) {
            startClient();
        }
    }

    @PreDestroy
    public synchronized void stop() {
        if (tunnelServer != null) tunnelServer.stop();
        stopClient();
    }

    public synchronized ReverseProxySettings settings() {
        if (settings == null) settings = load();
        return settings;
    }

    /** Сохраняет настройки; если клиент запущен или включено автоподключение — перезапускает его. */
    public synchronized void save(ReverseProxySettings updated) throws IOException {
        requireClientMode();
        Path file = file().toAbsolutePath();
        Files.createDirectories(file.getParent());
        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        mapper.writerWithDefaultPrettyPrinter().writeValue(tmp.toFile(), updated);
        Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);

        boolean restart = updated.autoConnect() || tunnelClient != null;
        settings = updated;
        if (restart) {
            stopClient();
            startClient();
        }
    }

    public synchronized void connect() {
        requireClientMode();
        if (settings().serverHost().isEmpty()) {
            throw new IllegalStateException("Сначала укажите адрес компьютера и сохраните настройки");
        }
        stopClient();
        startClient();
    }

    /** Отключает до кнопки «Подключить» или перезапуска программы (при включённом автоподключении). */
    public synchronized void disconnect() {
        requireClientMode();
        stopClient();
        startError = "";
    }

    /** Проверка без сохранения: локальная страница и сервер тоннеля. Не synchronized — может ждать таймаут. */
    public String test(ReverseProxySettings candidate) throws IOException {
        try (Socket target = new Socket()) {
            target.connect(new InetSocketAddress(properties.getTargetHost(), targetPort()), 3_000);
        } catch (IOException e) {
            throw new IOException("Локальная страница " + properties.getTargetHost() + ":" + targetPort()
                    + " недоступна: " + e.getMessage());
        }
        try {
            return candidate.isWsrv1()
                    ? WsrvOutClient.probe(candidate.serverHost(), candidate.serverPort())
                    : TunnelClient.probe(candidate.serverHost(), candidate.serverPort());
        } catch (IOException e) {
            throw new IOException(candidate.isWsrv1() ? WsrvOutClient.describe(e) : TunnelClient.describe(e));
        }
    }

    public synchronized Map<String, Object> status() {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("serverMode", isServerMode());
        m.put("state", tunnelClient == null ? "STOPPED" : tunnelClient.state().name());
        m.put("error", tunnelClient == null ? startError : tunnelClient.lastError());
        long now = System.currentTimeMillis();
        long since = tunnelClient == null ? 0 : tunnelClient.connectedSince();
        long next = tunnelClient == null ? 0 : tunnelClient.nextRetryAt();
        m.put("connectedSec", since > 0 ? (now - since) / 1000 : 0);
        m.put("retryInSec", next > 0 ? Math.max(0, (next - now + 999) / 1000) : 0);
        return m;
    }

    private void startClient() {
        ReverseProxySettings s = settings();
        startError = "";
        if (s.isWsrv1()) {
            startWsrvClient(s);
            return;
        }
        ReverseProxyProperties.Client config = new ReverseProxyProperties.Client();
        config.setServerHost(s.serverHost());
        config.setServerPort(s.serverPort());
        // Локальный дополнительный порт — только для прежней настройки mode=client
        config.setLocalPort(properties.getMode() == ReverseProxyProperties.Mode.CLIENT
                ? properties.getClient().getLocalPort() : 0);
        TunnelClient client = new TunnelClient(config, properties.getTargetHost(),
                targetPort(), s.autoConnect());
        try {
            client.start();
            tunnelClient = client;
        } catch (IOException e) {
            client.stop();
            startError = e.getMessage();
            log.error("Не удалось запустить клиент reverse-proxy: {}", e.getMessage(), e);
        }
    }

    /** Протокол "wsrv1" — подключение к уже отдельно запущенному входящему реверсу другой программы. */
    private void startWsrvClient(ReverseProxySettings s) {
        WsrvOutClient client = new WsrvOutClient(s.serverHost(), s.serverPort(), s.linkKey(),
                properties.getTargetHost(), targetPort(), s.autoConnect());
        try {
            client.start();
            tunnelClient = client;
        } catch (IOException e) {
            client.stop();
            startError = e.getMessage();
            log.error("Не удалось запустить клиент reverse-proxy (wsrv1): {}", e.getMessage(), e);
        }
    }

    private void stopClient() {
        if (tunnelClient != null) tunnelClient.stop();
        tunnelClient = null;
    }

    private ReverseProxySettings load() {
        Path file = file();
        if (Files.exists(file)) {
            try {
                return mapper.readValue(file.toFile(), ReverseProxySettings.class);
            } catch (IOException e) {
                log.error("Не удалось прочитать {}: {}", file, e.getMessage());
            }
        }
        return new ReverseProxySettings(properties.getClient().getServerHost(), properties.getClient().getServerPort(),
                properties.getMode() == ReverseProxyProperties.Mode.CLIENT,
                ReverseProxySettings.PROTOCOL_BUILTIN, "");
    }

    private Path file() {
        return Path.of(environment.getProperty("app.reverse-proxy.settings-file", "data/reverse-proxy.json"));
    }

    private int targetPort() {
        return properties.getTargetPort() > 0
                ? properties.getTargetPort()
                : environment.getProperty("server.port", Integer.class, 8080);
    }

    private boolean isServerMode() {
        return properties.getMode() == ReverseProxyProperties.Mode.SERVER;
    }

    private void requireClientMode() {
        if (isServerMode()) {
            throw new IllegalStateException("Эта копия программы работает сервером тоннеля (mode=server)");
        }
    }
}
