package org.toltec.browsers_files.tunnel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.util.HexFormat;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Протокол "wsrv1" — роль "исходящий" (CLIENT), совместимая со входящим реверсивным прокси
 * ДРУГОЙ программы (уже отдельно запущенным, например на съёмном/публичном сервере): сама
 * ничего не слушает, только подключается наружу к {@code linkHost:linkPort} (порт связи
 * входящего) и отдаёт тому, что доступно локально по {@code targetHost:targetPort}
 * (этому же Spring-приложению). Так открытая снаружи форма на удалённом сервере на самом
 * деле показывает страницы этой программы — без необходимости поднимать свой сервер тоннеля.
 * <p>
 * Протокол (как у исходной {@code ReverseOutProxyProcess} той программы): при подключении к
 * порту связи входящий первым шлёт {@code "WSRV1 <nonce>\n"}; исходящий отвечает
 * {@code "CONTROL <подпись>"} или {@code "DATA <id> <подпись>"}, подпись — HMAC-SHA256 от
 * {@code nonce + "|" + запрос} на общем ключе (если ключ не задан — на фиксированной строке
 * "без ключа", как и у входящего). Входящий отвечает {@code "OK"} либо рвёт соединение.
 * На управляющем соединении входящий шлёт {@code PING} (отвечаем {@code PONG}) и
 * {@code OPEN <id>} на каждый новый публичный запрос — на него исходящий открывает отдельное
 * {@code DATA <id>} соединение и перекачивает байты с {@code targetHost:targetPort}.
 * Трафик не шифруется — как и у совместимого входящего.
 */
final class WsrvOutClient implements ReverseTunnelClient {

    private static final Logger log = LoggerFactory.getLogger(WsrvOutClient.class);

    static final String GREETING = "WSRV1 ";
    /** Подпись при пустом ключе: протокол тот же, но секрета нет (как у входящего без ключа). */
    private static final String NO_KEY = "web-studio-reverse-without-key";
    private static final int CONNECT_TIMEOUT_MS = 10_000;
    /** Входящий шлёт PING каждые ~15 с; тишина дольше этого означает «мёртвое» соединение. */
    private static final int CONTROL_TIMEOUT_MS = 45_000;
    static final long RETRY_MS = 5_000;

    private final String linkHost;
    private final int linkPort;
    private final String key;
    private final String targetHost;
    private final int targetPort;
    private final boolean autoReconnect;

    private ExecutorService workers;
    private volatile boolean running;
    private Thread controlThread;
    private volatile Socket controlSocket;

    private volatile TunnelState state = TunnelState.STOPPED;
    private volatile String lastError = "";
    private volatile long since;
    private volatile long nextRetryAt;

    /**
     * @param linkHost      адрес машины со входящим реверсом другой программы
     * @param linkPort      её «порт связи» (targetPort у входящего)
     * @param key           общий ключ связи (как пароль у входящего); пусто — без ключа
     * @param targetHost    куда отдавать трафик локально (обычно 127.0.0.1)
     * @param targetPort    локальный порт этого приложения
     * @param autoReconnect переподключаться ли после обрыва (иначе один раз, дальше состояние FAILED)
     */
    WsrvOutClient(String linkHost, int linkPort, String key, String targetHost, int targetPort,
                  boolean autoReconnect) {
        this.linkHost = linkHost;
        this.linkPort = linkPort;
        this.key = key == null ? "" : key;
        this.targetHost = targetHost;
        this.targetPort = targetPort;
        this.autoReconnect = autoReconnect;
    }

    /**
     * Не бросает IOException на деле (подключение происходит асинхронно в фоновом потоке —
     * см. {@link #controlLoop()} и {@link #state()}), но объявляет её как в {@link ReverseTunnelClient},
     * чтобы вызывающий код (единый для обоих протоколов, см. {@link ReverseProxyManager}) не различал их.
     */
    @Override
    public void start() throws IOException {
        workers = Executors.newCachedThreadPool(r -> newDaemonThread(r, "reverse-proxy-wsrv-client"));
        running = true;
        controlThread = newDaemonThread(this::controlLoop, "reverse-proxy-wsrv-client-control");
        controlThread.start();
    }

    @Override
    public void stop() {
        running = false;
        state = TunnelState.STOPPED;
        since = 0;
        nextRetryAt = 0;
        RelayUtil.closeQuietly(controlSocket);
        if (controlThread != null) controlThread.interrupt();
        if (workers != null) workers.shutdownNow();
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
            Socket socket = null;
            try {
                socket = link("CONTROL");
                controlSocket = socket;
                socket.setSoTimeout(CONTROL_TIMEOUT_MS);
                state = TunnelState.CONNECTED;
                since = System.currentTimeMillis();
                lastError = "";
                log.info("Reverse-proxy (wsrv1) клиент: связь со входящим реверсом {}:{} установлена",
                        linkHost, linkPort);

                String line;
                while (running && (line = readLine(socket)) != null) {
                    if (line.equals("PING")) {
                        send(socket, "PONG");
                    } else if (line.startsWith("OPEN ")) {
                        String id = line.substring(5).trim();
                        workers.submit(() -> serve(id));
                    }
                }
                if (running) lastError = "Входящий реверс закрыл соединение";
            } catch (IOException | RuntimeException e) {
                if (running) lastError = describe(e);
            } finally {
                RelayUtil.closeQuietly(socket);
                controlSocket = null;
            }
            since = 0;
            if (!running) return;
            if (!autoReconnect) {
                state = TunnelState.FAILED;
                log.warn("Reverse-proxy (wsrv1) клиент: {}; автоподключение выключено", lastError);
                return;
            }
            state = TunnelState.WAITING;
            nextRetryAt = System.currentTimeMillis() + RETRY_MS;
            log.warn("Reverse-proxy (wsrv1) клиент: {}; повтор через {} с", lastError, RETRY_MS / 1000);
            sleepQuietly(RETRY_MS);
        }
    }

    /** Обслуживает один {@code OPEN <id>}: отдельное DATA-соединение + локальная страница, байты насквозь. */
    private void serve(String id) {
        Socket target = null;
        Socket data = null;
        try {
            try {
                target = new Socket();
                target.connect(new InetSocketAddress(targetHost, targetPort), CONNECT_TIMEOUT_MS);
            } catch (IOException e) {
                log.warn("Reverse-proxy (wsrv1) клиент: локальная страница {}:{} недоступна: {}",
                        targetHost, targetPort, e.getMessage());
                Socket control = controlSocket;
                if (control != null) {
                    try {
                        send(control, "FAIL " + id + " " + targetHost + ":" + targetPort + " -- " + e.getMessage());
                    } catch (IOException ignored) {
                        // управляющее соединение и так уже рвётся — переподключение разберётся само
                    }
                }
                return;
            }
            data = link("DATA " + id);
            RelayUtil.pumpBothWays(
                    data.getInputStream(), data.getOutputStream(), data,
                    target.getInputStream(), target.getOutputStream(), target);
        } catch (IOException | RuntimeException e) {
            if (running) log.warn("Reverse-proxy (wsrv1) клиент: ошибка обработки потока {}: {}", id, e.getMessage());
        } finally {
            RelayUtil.closeQuietly(target);
            RelayUtil.closeQuietly(data);
        }
    }

    /** Подключение к порту связи входящего реверса + подтверждение (опционального) ключа. */
    private Socket link(String request) throws IOException {
        Socket socket = new Socket();
        try {
            socket.connect(new InetSocketAddress(linkHost.trim(), linkPort), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(CONNECT_TIMEOUT_MS);
            String greeting = readLine(socket);
            if (greeting == null || !greeting.startsWith(GREETING)) {
                throw new IOException("На этом порту не входящий реверс (протокол wsrv1 не ответил)");
            }
            send(socket, request + " " + sign(greeting.substring(GREETING.length()), request));
            if (!"OK".equals(readLine(socket))) {
                throw new IOException("Входящий реверс отклонил подключение (проверьте ключ связи)");
            }
            socket.setSoTimeout(0);
            return socket;
        } catch (IOException e) {
            RelayUtil.closeQuietly(socket);
            throw e;
        }
    }

    private String sign(String nonce, String request) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            String secret = key.isBlank() ? NO_KEY : key;
            mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return HexFormat.of().formatHex(mac.doFinal((nonce + "|" + request).getBytes(StandardCharsets.UTF_8)));
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static void send(Socket socket, String line) throws IOException {
        synchronized (socket) {
            socket.getOutputStream().write((line + "\n").getBytes(StandardCharsets.UTF_8));
            socket.getOutputStream().flush();
        }
    }

    /** Читает строку побайтово — после неё можно сразу перейти к сырому релею того же сокета. */
    private static String readLine(Socket socket) throws IOException {
        InputStream in = socket.getInputStream();
        StringBuilder line = new StringBuilder();
        int c;
        while ((c = in.read()) != -1) {
            if (c == '\n') return line.toString();
            if (line.length() >= 300) throw new IOException("слишком длинная служебная строка");
            line.append((char) c);
        }
        return null;
    }

    /** Разовая проверка: убеждаемся, что на {@code host:port} отвечает именно входящий реверс wsrv1. */
    static String probe(String host, int port) throws IOException {
        try (Socket socket = new Socket()) {
            long started = System.currentTimeMillis();
            socket.connect(new InetSocketAddress(host.trim(), port), CONNECT_TIMEOUT_MS);
            socket.setSoTimeout(CONNECT_TIMEOUT_MS);
            String greeting = readLine(socket);
            long ms = System.currentTimeMillis() - started;
            if (greeting == null || !greeting.startsWith(GREETING)) {
                throw new IOException("На этом порту не входящий реверс (протокол wsrv1 не ответил)");
            }
            return "Входящий реверс (wsrv1) отвечает (" + ms + " мс)";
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
