package org.toltec.vinman.tunnel;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.*;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;

/** API вкладки «Прокси». */
@RestController
@RequestMapping("/api/reverse-proxy")
public class ReverseProxyController {

    private static final Logger log = LoggerFactory.getLogger(ReverseProxyController.class);

    public record Form(String serverHost, int serverPort, boolean autoConnect, String protocol, String linkKey) {
    }

    private final ReverseProxyManager manager;

    public ReverseProxyController(ReverseProxyManager manager) {
        this.manager = manager;
    }

    @GetMapping
    public Map<String, Object> get() {
        ReverseProxySettings s = manager.settings();
        Map<String, Object> m = new LinkedHashMap<>(manager.status());
        m.put("serverHost", s.serverHost());
        m.put("serverPort", s.serverPort());
        m.put("autoConnect", s.autoConnect());
        m.put("protocol", s.protocol());
        m.put("linkKey", s.linkKey());
        return m;
    }

    @PutMapping(consumes = "application/json")
    public ResponseEntity<?> save(@RequestBody Form form) {
        try {
            manager.save(toSettings(form));
            return result(true, "Сохранено");
        } catch (IllegalArgumentException | IllegalStateException | IOException e) {
            log.warn("Reverse-proxy: ошибка запроса", e);
            return result(false, e.getMessage());
        }
    }

    @PostMapping(value = "/test", consumes = "application/json")
    public ResponseEntity<?> test(@RequestBody Form form) {
        try {
            return result(true, manager.test(toSettings(form)));
        } catch (IllegalArgumentException | IOException e) {
            log.warn("Reverse-proxy: ошибка запроса", e);
            return result(false, e.getMessage());
        }
    }

    @PostMapping(value = "/connect", consumes = "application/json")
    public ResponseEntity<?> connect() {
        try {
            manager.connect();
            return result(true, "Подключаюсь…");
        } catch (IllegalStateException e) {
            log.warn("Reverse-proxy: ошибка запроса", e);
            return result(false, e.getMessage());
        }
    }

    @PostMapping(value = "/disconnect", consumes = "application/json")
    public ResponseEntity<?> disconnect() {
        try {
            manager.disconnect();
            return result(true, "Отключено");
        } catch (IllegalStateException e) {
            log.warn("Reverse-proxy: ошибка запроса", e);
            return result(false, e.getMessage());
        }
    }

    private ReverseProxySettings toSettings(Form f) {
        ReverseProxySettings s = new ReverseProxySettings(f.serverHost(), f.serverPort(), f.autoConnect(),
                f.protocol(), f.linkKey());
        if (s.serverHost().isEmpty()) throw new IllegalArgumentException("Укажите адрес компьютера");
        if (s.serverPort() < 1 || s.serverPort() > 65535) {
            throw new IllegalArgumentException("Порт должен быть от 1 до 65535");
        }
        if (!ReverseProxySettings.PROTOCOL_BUILTIN.equals(s.protocol())
                && !ReverseProxySettings.PROTOCOL_WSRV1.equals(s.protocol())) {
            throw new IllegalArgumentException("Неизвестный протокол тоннеля: " + s.protocol());
        }
        return s;
    }

    private static ResponseEntity<?> result(boolean ok, String message) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("ok", ok);
        m.put("message", message);
        return ok ? ResponseEntity.ok(m) : ResponseEntity.badRequest().body(m);
    }
}
