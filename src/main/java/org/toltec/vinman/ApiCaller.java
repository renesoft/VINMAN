package org.toltec.vinman;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.net.ConnectException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.http.HttpClient;
import java.net.http.HttpConnectTimeoutException;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** Вызов API парсера: сообщения X-Message-Step-N в лог и разбор ошибок, как в vinner. */
@Service
public class ApiCaller {
    private static final Logger log = LoggerFactory.getLogger(ApiCaller.class);
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(50);
    private static final long TOTAL_TIMEOUT_SECONDS = 600;
    private static final int BODY_LIMIT = 100_000;

    /** Данные выданного вызова, нужные для лога и текста ошибок. */
    public record Issued(String vin, String catalog, String account, String proxy, String brand, String cacheId,
                         String pool, long queueId, int maxUsage, long useAfter, String database, String format) {
    }

    /** outcome - код вкладки исхода: ok, 404, 401, 402, 403, 406, err. status = 0, если ответа нет. */
    public record Result(String outcome, String message, int status, List<String> log, String body,
                         String applyId, List<QueryBuilder.Step> plan) {
    }

    private final DbWriter writer;

    public ApiCaller(DbWriter writer) {
        this.writer = writer;
    }

    private final HttpClient client = HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .followRedirects(HttpClient.Redirect.NORMAL)
            .connectTimeout(CONNECT_TIMEOUT)
            .executor(java.util.concurrent.Executors.newFixedThreadPool(32, task -> {
                Thread t = new Thread(task, "vin-http");
                t.setDaemon(true);
                return t;
            }))
            .build();

    /** Вызвать можно только ссылку, выданную кнопкой "Получить VIN", и только один раз. */
    private final Map<String, Issued> issued = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Issued> eldest) {
            return size() > 100;
        }
    };

    public void register(String url, Issued info) {
        synchronized (issued) {
            issued.put(url, info);
        }
    }

    public Result call(String url) {
        Issued info;
        synchronized (issued) {
            info = issued.remove(url);
        }
        if (info == null) {
            throw new IllegalArgumentException("Этот вызов уже выполнен или устарел: получите VIN заново");
        }
        List<String> lines = new ArrayList<>();
        List<ParseLogDump.Item> items = new ArrayList<>(); // лог для parse_log.dump
        Result r = execute(url, info, lines, items); // здесь body полный: он пойдёт в vin_cache
        if (!"ok".equals(r.outcome())) items.add(ParseLogDump.Item.of("ERROR", r.message()));
        DbWriter.Prepared plan = writer.prepare(info, r.outcome(), r.message(), r.body(), ParseLogDump.encode(items));
        return new Result(r.outcome(), r.message(), r.status(), r.log(), cut(r.body(), BODY_LIMIT),
                plan.id(), plan.steps());
    }

    /** Ответ пакетного вызова. apiDown - до API не достучались, запрос не выполнялся. */
    record Done(Result result, String dump, boolean apiDown) {
    }

    /** Неблокирующий вызов: тысячи запросов не занимают тысячи потоков. */
    CompletableFuture<Done> callAsync(String url, Issued info) {
        List<String> lines = new ArrayList<>();
        List<ParseLogDump.Item> items = new ArrayList<>();
        CompletableFuture<HttpResponse<String>> future = send(url, info, lines);
        return future.copy().orTimeout(TOTAL_TIMEOUT_SECONDS, TimeUnit.SECONDS).handle((response, error) -> {
            Result r;
            boolean apiDown = false;
            if (error == null) {
                r = read(response, info, lines, items);
            } else {
                Throwable cause = error;
                while (cause instanceof java.util.concurrent.CompletionException && cause.getCause() != null) {
                    cause = cause.getCause();
                }
                if (cause instanceof TimeoutException) future.cancel(true);
                apiDown = cause instanceof ConnectException || cause instanceof HttpConnectTimeoutException;
                r = broken(url, info, lines, cause);
            }
            if (!"ok".equals(r.outcome())) items.add(ParseLogDump.Item.of("ERROR", r.message()));
            return new Done(r, ParseLogDump.encode(items), apiDown);
        });
    }

    private CompletableFuture<HttpResponse<String>> send(String url, Issued info, List<String> lines) {
        add(lines, info, "INFO", url.replaceAll("([?&]password=)[^&]*", "$1***"));
        return client.sendAsync(HttpRequest.newBuilder(URI.create(url)).GET().build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private Result execute(String url, Issued info, List<String> lines, List<ParseLogDump.Item> items) {
        CompletableFuture<HttpResponse<String>> future = send(url, info, lines);
        try {
            return read(future.get(TOTAL_TIMEOUT_SECONDS, TimeUnit.SECONDS), info, lines, items);
        } catch (TimeoutException e) {
            future.cancel(true);
            return broken(url, info, lines, e);
        } catch (ExecutionException e) {
            return broken(url, info, lines, e.getCause());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return fail(lines, info, "err", "Вызов прерван", 0, "", e);
        }
    }

    /** Ответа нет. */
    private static Result broken(String url, Issued info, List<String> lines, Throwable cause) {
        String message;
        if (cause instanceof TimeoutException || cause instanceof HttpTimeoutException) {
            message = "Connection timout " + info.proxy();
        } else if (cause instanceof ConnectException) {
            message = "Failed to connect to API " + URI.create(url).getAuthority();
        } else if (cause instanceof IOException) {
            message = "Ошибка соединения с API: " + cause;
        } else {
            message = String.valueOf(cause);
        }
        return fail(lines, info, "err", message, 0, "", cause);
    }

    private static Result read(HttpResponse<String> response, Issued info, List<String> lines,
                               List<ParseLogDump.Item> items) {
        for (int step = 0; ; step++) {
            List<String> values = response.headers().allValues("X-Message-Step-" + step);
            if (values.isEmpty()) break;
            String message = decode(String.join(", ", values));
            add(lines, info, "INFO", message);
            items.add(ParseLogDump.Item.of("INFO", message));
        }

        int status = response.statusCode();
        String body = response.body();
        if (status >= 400) {
            if (body.contains("Proxy not working")) return fail(lines, info, "err", "Proxy not working", status, body, null);
            if (body.contains("Failed to connect to ")) {
                return fail(lines, info, "err", "Failed to connect to " + info.proxy(), status, body, null);
            }
            if (body.contains("Operation timed out ") || body.contains("Connection timed out ")) {
                return fail(lines, info, "err", "Connection timout " + info.proxy(), status, body, null);
            }
            if (body.contains("Too many requests")) return fail(lines, info, "err", "Too many requests", status, body, null);
            if (body.contains("Control element not found")) {
                return fail(lines, info, "err", "Control element not found", status, body, null);
            }
            if (body.contains("Authentication attempt failed")) {
                return fail(lines, info, "403", "Authentication attempt failed", status, body, null);
            }
            String outcome = switch (status) {
                case 401, 402, 403, 404, 406 -> String.valueOf(status);
                default -> "err";
            };
            return fail(lines, info, outcome, "HTTP " + status + ": " + cut(body, 500), status, body, null);
        }
        if (body.contains("Unprocessable entity")) return fail(lines, info, "404", "Vin not found", status, body, null);
        // как в vinner: ответ короче 17 символов считается ненайденным
        if (body.length() < 17) return fail(lines, info, "404", "Vin not found", status, body, null);

        add(lines, info, "INFO", "success");
        return new Result("ok", "Данные получены (HTTP " + status + ")", status, lines, body, null, List.of());
    }

    private static Result fail(List<String> lines, Issued info, String outcome, String message, int status,
                               String body, Throwable error) {
        add(lines, info, "ERROR", message);
        if (error != null) log.error("Ошибка вызова API для VIN {}", info.vin(), error);
        return new Result(outcome, message, status, lines, body, null, List.of());
    }

    private static void add(List<String> lines, Issued info, String level, String message) {
        String line = "[" + info.catalog() + "/" + info.vin() + " @parse_list/" + info.account() + "@] " + message;
        if ("ERROR".equals(level)) log.error(line);
        else log.info(line);
        lines.add(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"))
                + " [" + level + "] " + line);
    }

    private static String decode(String value) {
        try {
            return URLDecoder.decode(value, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException e) {
            log.warn("Не удалось декодировать заголовок: {}", value, e);
            return value;
        }
    }

    private static String cut(String s, int max) {
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
