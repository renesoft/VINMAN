package org.toltec.browsers_files.tunnel;

import java.io.IOException;

/**
 * Контракт клиентской роли реверсивного прокси, одинаковый для обоих протоколов:
 * <ul>
 *   <li>{@link TunnelClient} — протокол "builtin" (пара с {@link TunnelServer} этой же программы,
 *       с рукопожатием {@link TunnelCrypto});</li>
 *   <li>{@link WsrvOutClient} — протокол "wsrv1", совместимый со входящим реверсивным прокси
 *       другой программы (уже запущенным где-то отдельно).</li>
 * </ul>
 * {@link ReverseProxyManager} работает с выбранным протоколом только через этот интерфейс.
 */
interface ReverseTunnelClient {

    void start() throws IOException;

    void stop();

    TunnelState state();

    String lastError();

    /** Момент подключения (мс, {@link System#currentTimeMillis()}), пока {@link #state()} == CONNECTED; иначе 0. */
    long connectedSince();

    /** Момент следующей попытки подключения, пока {@link #state()} == WAITING; иначе 0. */
    long nextRetryAt();
}
