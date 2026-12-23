package org.toltec.browsers_files.tunnel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Роль SERVER реверсивного прокси.
 * <p>
 * Слушает два TCP-порта:
 * <ul>
 *   <li>{@code publicPort} — сюда стучится браузер обычным HTTP-запросом (ссылка
 *       {@code http://host:publicPort/}); ответ на самом деле приходит от клиента
 *       через тоннель;</li>
 *   <li>{@code tunnelPort} — сюда подключается клиент: сначала одним постоянным
 *       CONTROL-соединением (по нему сервер шлёт {@code OPEN <id>} на каждый новый
 *       публичный запрос), а клиент в ответ на каждый {@code OPEN} открывает новое
 *       DATA-соединение с тем же {@code id} — сервер сцепляет его с ожидающим
 *       публичным сокетом и дальше просто перекачивает байты в обе стороны.</li>
 * </ul>
 * Такая раздельная схема (control + data-по-запросу) нужна потому, что клиент почти
 * всегда находится за NAT/файрволом и не может принимать входящие соединения —
 * поэтому и данные, не только сигнал "новый запрос", тоже идут исходящим от клиента
 * соединением.
 */
final class TunnelServer {

    private static final Logger log = LoggerFactory.getLogger(TunnelServer.class);

    private final ReverseProxyProperties.Server config;

    private ServerSocket publicServerSocket;
    private ServerSocket tunnelServerSocket;
    private ExecutorService workers;
    private ScheduledExecutorService scheduler;
    private volatile boolean running;

    private volatile ControlLink activeControlLink;
    private final Map<String, Socket> pending = new ConcurrentHashMap<>();
    private final AtomicLong streamSeq = new AtomicLong();

    TunnelServer(ReverseProxyProperties.Server config) {
        this.config = config;
    }

    void start() throws IOException {
        workers = Executors.newCachedThreadPool(r -> newDaemonThread(r, "reverse-proxy-server"));
        scheduler = Executors.newSingleThreadScheduledExecutor(r -> newDaemonThread(r, "reverse-proxy-server-gc"));

        publicServerSocket = new ServerSocket();
        publicServerSocket.bind(new InetSocketAddress(config.getPublicPort()));
        tunnelServerSocket = new ServerSocket();
        tunnelServerSocket.bind(new InetSocketAddress(config.getTunnelPort()));

        running = true;
        workers.submit(this::acceptPublicLoop);
        workers.submit(this::acceptTunnelLoop);
        scheduler.scheduleWithFixedDelay(this::pingClient, 20, 20, TimeUnit.SECONDS);

        log.info("Reverse-proxy сервер запущен: страница клиента будет доступна по ссылке http://<этот-хост>:{}/ " +
                "(служебный порт тоннеля для клиента: {})", config.getPublicPort(), config.getTunnelPort());
    }

    void stop() {
        running = false;
        RelayUtil.closeQuietly(publicServerSocket);
        RelayUtil.closeQuietly(tunnelServerSocket);
        ControlLink link = activeControlLink;
        if (link != null) RelayUtil.closeQuietly(link.socket);
        pending.values().forEach(RelayUtil::closeQuietly);
        pending.clear();
        if (scheduler != null) scheduler.shutdownNow();
        if (workers != null) workers.shutdownNow();
    }

    private void acceptPublicLoop() {
        while (running) {
            Socket s;
            try {
                s = publicServerSocket.accept();
            } catch (IOException e) {
                if (running) log.warn("Reverse-proxy: ошибка приёма публичного соединения: {}", e.getMessage());
                continue;
            }
            workers.submit(() -> handlePublicConnection(s));
        }
    }

    private void acceptTunnelLoop() {
        while (running) {
            Socket s;
            try {
                s = tunnelServerSocket.accept();
            } catch (IOException e) {
                if (running) log.warn("Reverse-proxy: ошибка приёма тоннельного соединения: {}", e.getMessage());
                continue;
            }
            workers.submit(() -> handleTunnelConnection(s));
        }
    }

    private void handlePublicConnection(Socket publicSocket) {
        ControlLink link = activeControlLink;
        if (link == null) {
            writeHttpError(publicSocket, 502, "Bad Gateway", "Reverse-proxy: клиент ещё не подключился к тоннелю.");
            RelayUtil.closeQuietly(publicSocket);
            return;
        }
        String streamId = String.valueOf(streamSeq.incrementAndGet());
        pending.put(streamId, publicSocket);
        try {
            link.sendOpen(streamId);
        } catch (IOException e) {
            pending.remove(streamId);
            writeHttpError(publicSocket, 502, "Bad Gateway", "Reverse-proxy: тоннель к клиенту оборвался.");
            RelayUtil.closeQuietly(publicSocket);
            return;
        }
        // Подчистка, если клиент почему-то не откроет data-канал за разумное время.
        scheduler.schedule(() -> {
            Socket leftover = pending.remove(streamId);
            if (leftover != null) {
                writeHttpError(leftover, 504, "Gateway Timeout", "Reverse-proxy: клиент не ответил вовремя.");
                RelayUtil.closeQuietly(leftover);
            }
        }, 15, TimeUnit.SECONDS);
    }

    private void handleTunnelConnection(Socket tunSocket) {
        try {
            tunSocket.setSoTimeout(10_000);
            TunnelCrypto.Streams s = TunnelCrypto.handshake(tunSocket);
            String line = LineProtocol.readLine(s.in());
            tunSocket.setSoTimeout(0);
            if (line == null) {
                RelayUtil.closeQuietly(tunSocket);
                return;
            }
            if ("PING".equals(line)) {
                LineProtocol.writeLine(s.out(), "PONG");
                RelayUtil.closeQuietly(tunSocket);
            } else if ("CONTROL".equals(line)) {
                handleControlConnection(tunSocket, s);
            } else if (line.startsWith("DATA ")) {
                handleDataConnection(tunSocket, s, line.substring(5).trim());
            } else {
                RelayUtil.closeQuietly(tunSocket);
            }
        } catch (IOException e) {
            log.warn("Reverse-proxy: ошибка тоннельного рукопожатия: {}", e.getMessage());
            RelayUtil.closeQuietly(tunSocket);
        }
    }

    private void handleControlConnection(Socket tunSocket, TunnelCrypto.Streams s) {
        ControlLink link = new ControlLink(tunSocket, s.out());
        ControlLink previous = activeControlLink;
        activeControlLink = link;
        if (previous != null) RelayUtil.closeQuietly(previous.socket);
        log.info("Reverse-proxy: клиент подключился ({})", tunSocket.getRemoteSocketAddress());
        try {
            // Держим соединение открытым и детектируем обрыв блокирующим чтением;
            // никаких данных от клиента на control-канале не ожидается.
            while (s.in().read() != -1) {
                // ignore
            }
        } catch (IOException ignored) {
            // нормальный обрыв соединения
        }
        if (activeControlLink == link) {
            activeControlLink = null;
        }
        log.info("Reverse-proxy: клиент отключился ({})", tunSocket.getRemoteSocketAddress());
        RelayUtil.closeQuietly(tunSocket);
    }

    /** Держит control-канал живым и позволяет обеим сторонам заметить «тихий» обрыв. */
    private void pingClient() {
        ControlLink link = activeControlLink;
        if (link == null) return;
        try {
            link.send("PING");
        } catch (IOException e) {
            RelayUtil.closeQuietly(link.socket);
        }
    }

    private void handleDataConnection(Socket tunSocket, TunnelCrypto.Streams s, String streamId) {
        Socket publicSocket = pending.remove(streamId);
        if (publicSocket == null) {
            RelayUtil.closeQuietly(tunSocket);
            return;
        }
        try {
            RelayUtil.pumpBothWays(
                    publicSocket.getInputStream(), publicSocket.getOutputStream(), publicSocket,
                    s.in(), s.out(), tunSocket);
        } catch (IOException e) {
            log.warn("Reverse-proxy: ошибка релея потока {}: {}", streamId, e.getMessage());
            RelayUtil.closeQuietly(publicSocket);
            RelayUtil.closeQuietly(tunSocket);
        }
    }

    private static void writeHttpError(Socket socket, int code, String reason, String message) {
        try {
            byte[] body = message.getBytes(StandardCharsets.UTF_8);
            String head = "HTTP/1.1 " + code + " " + reason + "\r\n" +
                    "Content-Type: text/plain; charset=utf-8\r\n" +
                    "Content-Length: " + body.length + "\r\n" +
                    "Connection: close\r\n\r\n";
            OutputStream out = socket.getOutputStream();
            out.write(head.getBytes(StandardCharsets.UTF_8));
            out.write(body);
            out.flush();
        } catch (IOException ignored) {
            // сокет всё равно сейчас закроется
        }
    }

    private static Thread newDaemonThread(Runnable r, String name) {
        Thread t = new Thread(r, name);
        t.setDaemon(true);
        return t;
    }

    private static final class ControlLink {
        final Socket socket;
        private final OutputStream out;
        private final Object writeLock = new Object();

        ControlLink(Socket socket, OutputStream out) {
            this.socket = socket;
            this.out = out;
        }

        void sendOpen(String streamId) throws IOException {
            send("OPEN " + streamId);
        }

        void send(String line) throws IOException {
            synchronized (writeLock) {
                LineProtocol.writeLine(out, line);
            }
        }
    }
}
