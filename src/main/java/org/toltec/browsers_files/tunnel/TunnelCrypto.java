package org.toltec.browsers_files.tunnel;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.util.Arrays;

/**
 * Рукопожатие тоннеля: обе стороны обмениваются magic-токеном, чтобы отличать свой протокол
 * от посторонних подключений. Пароля и шифрования нет — дальше байты идут как есть.
 */
final class TunnelCrypto {

    private static final byte[] MAGIC = {'R', 'P', 'X', '1'};

    private TunnelCrypto() {
    }

    record Streams(InputStream in, OutputStream out) {
    }

    static Streams handshake(Socket socket) throws IOException {
        InputStream in = socket.getInputStream();
        OutputStream out = socket.getOutputStream();
        out.write(MAGIC);
        out.flush();
        if (!Arrays.equals(in.readNBytes(MAGIC.length), MAGIC)) {
            throw new IOException("Это не сервер тоннеля или на нём старая версия с паролем");
        }
        return new Streams(in, out);
    }
}
