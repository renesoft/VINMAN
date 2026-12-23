package org.toltec.browsers_files.tunnel;

/**
 * Состояние клиентской роли реверсивного прокси — общее для обоих протоколов
 * ({@link TunnelClient}, "builtin", и {@link WsrvOutClient}, "wsrv1"), чтобы UI
 * (вкладка «Прокси») и {@link ReverseProxyManager#status()} не зависели от того,
 * какой протокол выбран в настройках.
 */
enum TunnelState {STOPPED, CONNECTING, CONNECTED, WAITING, FAILED}
