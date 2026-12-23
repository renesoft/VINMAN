package org.toltec.browsers_files.tunnel;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Однострочные служебные сообщения тоннеля (CONTROL / OPEN &lt;id&gt; / DATA &lt;id&gt;)
 * поверх (возможно, зашифрованного) байтового потока. Читает побайтово, без
 * буферизации "с запасом" — после {@link #readLine} можно сразу же безопасно перейти
 * к сырому побайтовому релею того же InputStream, не потеряв ни байта полезной нагрузки.
 */
final class LineProtocol {

    private LineProtocol() {
    }

    static String readLine(InputStream in) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream();
        int b;
        boolean any = false;
        while ((b = in.read()) != -1) {
            any = true;
            if (b == '\n') break;
            if (b != '\r') buf.write(b);
        }
        if (!any) return null; // поток закрыт, ни байта не пришло
        return buf.toString(StandardCharsets.UTF_8);
    }

    static void writeLine(OutputStream out, String line) throws IOException {
        out.write((line + "\n").getBytes(StandardCharsets.UTF_8));
        out.flush();
    }
}
