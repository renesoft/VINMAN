package org.toltec.browsers_files.tunnel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.ServerSocket;
import java.net.Socket;

/**
 * "Просто передача данных": сырой побайтовый релей между двумя парами потоков —
 * без разбора HTTP, без буферизации сообщений, до тех пор пока любая из сторон
 * не закроет соединение.
 */
final class RelayUtil {

    private static final Logger log = LoggerFactory.getLogger(RelayUtil.class);

    private RelayUtil() {
    }

    /**
     * Перекачивает in1 -&gt; out2 в отдельном демон-потоке и, одновременно, in2 -&gt; out1
     * в текущем потоке. Возвращается, когда завершились оба направления; оба сокета
     * при этом гарантированно закрыты (что размыкает второе направление, если оно
     * ещё читает).
     */
    static void pumpBothWays(InputStream in1, OutputStream out1, Socket socket1,
                              InputStream in2, OutputStream out2, Socket socket2) {
        Thread t = new Thread(() -> pumpOneWay(in1, out2), "reverse-proxy-relay");
        t.setDaemon(true);
        t.start();

        pumpOneWay(in2, out1);

        closeQuietly(socket1);
        closeQuietly(socket2);
        try {
            t.join(2000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void pumpOneWay(InputStream in, OutputStream out) {
        byte[] buf = new byte[8192];
        try {
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
        } catch (IOException e) {
            log.debug("Reverse-proxy: поток релея остановлен: {}", e.getMessage());
        }
    }

    static void closeQuietly(Socket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }

    static void closeQuietly(ServerSocket s) {
        if (s == null) return;
        try {
            s.close();
        } catch (IOException ignored) {
        }
    }
}
