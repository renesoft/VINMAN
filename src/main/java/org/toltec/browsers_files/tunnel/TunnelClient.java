package org.toltec.browsers_files.tunnel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Роль CLIENT реверсивного прокси.
 * <p>
 * Делает две независимые вещи:
 * <ul>
 *   <li>если задан {@code serverHost} — держит постоянное исходящее CONTROL-соединение
 *       с сервером ({@link TunnelServer}) и переподключается с задержкой при обрыве;
 *       на каждый {@code OPEN <id>} от сервера открывает новое DATA-соединение и
 *       перекачивает байты между ним и {@code targetHost:targetPort} — тем самым
 *       публичная ссылка на сервере показывает страницы этого клиента;</li>
 *   <li>если задан {@code localPort} (&gt;0) — независимо от тоннеля, слушает этот порт
 *       локально и напрямую (без шифрования) перекачивает байты на
 *       {@code targetHost:targetPort} — те же страницы доступны прямо на машине
 *       клиента/в его локальной сети, без похода через сервер.</li>
 * </ul>
 */
final class TunnelClient implements ReverseTunnelClient {

    private static final Logger log = LoggerFactory.getLogger(TunnelClient.class);
    static final long RECONNECT_DELAY_MS = 60_000;
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    /** Сервер шлёт PING каждые 20 с; тишина дольше этого означает «мёртвое» соединение. */
    private static final int IDLE_TIMEOUT_MS = 60_000;

    private final ReverseProxyProperties.Client config;
    private final String targetHost;
    private final int targetPort;

    private ExecutorService workers;
    private ServerSocket localServerSocket;
    private volatile boolean running;
    private Thread controlThread;
    private volatile Socket controlSocket;

    private final boolean autoReconnect;
    private volatile TunnelState state = TunnelState.STOPPED;
    private volatile String lastError = "";
    /** Момент подключения (CONNECTED) или следующей попытки (WAITING), мс; иначе 0. */
    private volatile long since;
    private volatile long nextRetryAt;

    TunnelClient(ReverseProxyProperties.Client config, String targetHost, int targetPort,
                 boolean autoReconnect) {
        this.autoReconnect = autoReconnect;
        this.config = config;
        this.targetHost = targetHost;
        this.targetPort = targetPort;
    }

    @Override
    public void start() throws IOException {
        workers = Executors.newCachedThreadPool(r -> newDaemonThread(r, "reverse-proxy-client"));
        running = true;

        if (config.getLocalPort() > 0) {
            localServerSocket = new ServerSocket();
            localServerSocket.bind(new InetSocketAddress(config.getLocalPort()));
            workers.submit(this::acceptLocalLoop);
            log.info("Reverse-proxy клиент: страница также доступна напрямую по http://<этот-хост>:{}/ " +
                    "(проксируется локально на {}:{})", config.getLocalPort(), targetHost, targetPort);
        }

        if (config.getServerHost() != null && !config.getServerHost().isBlank()) {
            controlThread = newDaemonThread(this::controlLoop, "reverse-proxy-client-control");
            controlThread.start();
        } else {
            log.warn("Reverse-proxy клиент: app.reverse-proxy.client.server-host не задан — соединение с " +
                    "сервером не устанавливается, работает только локальный порт (если задан).");
        }
    }

    @Override
    public void stop() {
        running = false;
        state = TunnelState.STOPPED;
        since = 0;
        nextRetryAt = 0;
        RelayUtil.closeQuietly(localServerSocket);
        // interrupt() не прерывает блокирующее чтение сокета — закрываем его явно
        RelayUtil.closeQuietly(controlSocket);
        if (controlThread != null) controlThread.interrupt();
        if (workers != null) workers.shutdownNow();
    }

    private void acceptLocalLoop() {
        while (running) {
            Socket local;
            try {
                local = localServerSocket.accept();
            } catch (IOException e) {
                if (running) log.warn("Reverse-proxy клиент: ошибка приёма локального соединения: {}", e.getMessage());
                continue;
            }
            workers.submit(() -> relayLocalToTarget(local));
        }
    }

    private void relayLocalToTarget(Socket local) {
        Socket target = null;
        try {
            target = new Socket(targetHost, targetPort);
            RelayUtil.pumpBothWays(
                    local.getInputStream(), local.getOutputStream(), local,
                    target.getInputStream(), target.getOutputStream(), target);
        } catch (IOException e) {
            log.warn("Reverse-proxy клиент: не удалось подключиться к {}:{}: {}", targetHost, targetPort, e.getMessage());
            RelayUtil.closeQuietly(local);
            RelayUtil.closeQuietly(target);
        }
    }

    @Override
    public TunnelState state() {
        return state;
    }

    @Override
    public String lastError() {
        return lastError;
    }

    @Override
    public long connectedSince() {
        return since;
    }

    @Override
    public long nextRetryAt() {
        return nextRetryAt;
    }

    private void controlLoop() {
        while (running) {
            state = TunnelState.CONNECTING;
            nextRetryAt = 0;
            try (Socket socket = new Socket()) {
                controlSocket = socket;
                if (!running) return;
                TunnelCrypto.Streams s = connect(socket, config.getServerHost(), config.getServerPort());
                LineProtocol.writeLine(s.out(), "CONTROL");
                if (!running) return;
                state = TunnelState.CONNECTED;
                since = System.currentTimeMillis();
                lastError = "";
                log.info("Reverse-proxy клиент: соединение с сервером {}:{} установлено",
                        config.getServerHost(), config.getServerPort());

                String line;
                while (running && (line = LineProtocol.readLine(s.in())) != null) {
                    if (line.equals("PING")) {
                        // таймаут включаем только для сервера, который умеет слать PING
                        socket.setSoTimeout(IDLE_TIMEOUT_MS);
                    } else if (line.startsWith("OPEN ")) {
                        String streamId = line.substring(5).trim();
                        workers.submit(() -> openDataChannel(streamId));
                    }
                }
                if (running) lastError = "Соединение с сервером разорвано";
            } catch (IOException | RuntimeException e) {
                if (running) lastError = describe(e);
            }
            since = 0;
            if (!running) return;
            if (!autoReconnect) {
                state = TunnelState.FAILED;
                log.warn("Reverse-proxy клиент: {}; автоподключение выключено", lastError);
                return;
            }
            state = TunnelState.WAITING;
            nextRetryAt = System.currentTimeMillis() + RECONNECT_DELAY_MS;
            log.warn("Reverse-proxy клиент: {}; повтор через {} с", lastError, RECONNECT_DELAY_MS / 1000);
            sleepQuietly(RECONNECT_DELAY_MS);
        }
    }

    /** TCP-подключение и рукопожатие; оба шага ограничены по времени. */
    private static TunnelCrypto.Streams connect(Socket socket, String host, int port)
            throws IOException {
        socket.connect(new InetSocketAddress(host, port), CONNECT_TIMEOUT_MS);
        socket.setSoTimeout(CONNECT_TIMEOUT_MS);
        TunnelCrypto.Streams s = TunnelCrypto.handshake(socket);
        socket.setSoTimeout(0);
        return s;
    }

    /**
     * Разовая проверка связи с сервером тоннеля: отдельное соединение, рабочий тоннель не затрагивается.
     * Возвращает текст успеха; при неудаче бросает IOException.
     */
    static String probe(String host, int port) throws IOException {
        try (Socket socket = new Socket()) {
            long started = System.currentTimeMillis();
            TunnelCrypto.Streams s = connect(socket, host, port);
            socket.setSoTimeout(CONNECT_TIMEOUT_MS);
            LineProtocol.writeLine(s.out(), "PING");
            String reply;
            try {
                reply = LineProtocol.readLine(s.in());
            } catch (IOException e) {
                reply = null;
            }
            long ms = System.currentTimeMillis() - started;
            if (!"PONG".equals(reply)) {
                throw new IOException("Порт отвечает и рукопожатие прошло, но сервер не ответил на проверку. "
                        + "Обновите программу на компьютере-сервере до этой же версии.");
            }
            return "Сервер тоннеля отвечает (" + ms + " мс)";
        }
    }

    static String describe(Exception e) {
        if (e instanceof java.net.UnknownHostException) return "Адрес не найден: " + e.getMessage();
        if (e instanceof java.net.SocketTimeoutException) {
            return "Нет ответа (таймаут): проверьте адрес, порт, файрвол";
        }
        if (e instanceof java.net.ConnectException) {
            return "Подключение отклонено: на этом порту никто не слушает (" + e.getMessage() + ")";
        }
        return e.getMessage() != null ? e.getMessage() : e.getClass().getSimpleName();
    }

    private void openDataChannel(String streamId) {
        Socket dataSocket = null;
        Socket target = null;
        try {
            dataSocket = new Socket();
            TunnelCrypto.Streams s = connect(dataSocket, config.getServerHost(), config.getServerPort());
            LineProtocol.writeLine(s.out(), "DATA " + streamId);

            target = new Socket(targetHost, targetPort);
            RelayUtil.pumpBothWays(
                    s.in(), s.out(), dataSocket,
                    target.getInputStream(), target.getOutputStream(), target);
        } catch (IOException e) {
            log.warn("Reverse-proxy клиент: ошибка обработки потока {}: {}", streamId, e.getMessage());
            RelayUtil.closeQuietly(dataSocket);
            RelayUtil.closeQuietly(target);
        }
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static Thread newDaemonThread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }
}
