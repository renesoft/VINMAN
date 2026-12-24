package org.toltec.vinman;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ThreadLocalRandom;

/**
 * Тексты запросов, которые vinner выполняет при parse_list
 * (ProcessorIdle::idle, ParserManager, ProcessorBase::checkException, AccountPool).
 * Это только образцы для показа; реальная запись (по одной строке) - в DbWriter.
 */
public final class QueryBuilder {
    private QueryBuilder() {
    }

    public record Step(String title, String source, String sql) {
    }

    public record Scenario(String code, String title, String note, List<Step> steps, String log) {
    }

    public record Context(String vin, String brand, String catalog, String cacheId, long queueId,
                          String pool, String account, Long accountId, int limit, long useAfter, String format) {
    }

    private static final String RESULT_PLACEHOLDER = "<РЕЗУЛЬТАТ_API>";

    public static List<Step> beforeCall(Context c) {
        List<Step> steps = new ArrayList<>();
        if (c.accountId() == null) {
            steps.add(new Step("Завести суточную запись аккаунта", "AccountPool::getAccountByName",
                    "INSERT INTO account(pool, name, used_amount, last_used, use_after, max_usage, date)\n"
                            + "SELECT " + q(c.pool()) + ", " + q(c.account()) + ", 0, 0, 0, " + c.limit() + ", now()::date;"));
        }
        steps.add(new Step("Отметить использование аккаунта", "AccountPool::markAccount",
                "UPDATE account\nSET last_used = " + now() + ",\n    use_after = " + c.useAfter()
                        + "\nWHERE account_id = " + accountId(c) + ";"));
        steps.add(new Step("Увеличить счётчик попыток VIN", "VinQueue::startParsing",
                "UPDATE vin_queue\nSET try_count = try_count + 1,\n    try_after = now() + interval '300 second'\n"
                        + "WHERE vin_queue_id = " + c.queueId() + ";"));
        steps.add(new Step("Открыть запись в журнале разбора", "ParseLog::markUsage",
                "INSERT INTO parse_log(vin, catalog, account_name, account_pool)\nSELECT " + q(c.vin()) + ", "
                        + q(c.catalog()) + ", " + q(c.account()) + ", " + q(c.pool()) + "\nRETURNING *;"));
        return steps;
    }

    public static List<Scenario> outcomes(Context c, Model.Settings s) {
        List<Scenario> out = new ArrayList<>();
        String tag = c.pool() + " " + c.account();

        out.add(new Scenario("ok", "Успех",
                "API вернул данные. Вместо " + RESULT_PLACEHOLDER + " подставляется ответ (vinner считает ответ короче 17 символов ненайденным).",
                List.of(logResult(c, 0, ""),
                        new Step("Записать результат по VIN", "Cache::put",
                                "INSERT INTO vin_cache(cache_id, vin, data, format, source)\nVALUES (" + q(c.cacheId()) + ", "
                                        + q(c.vin()) + ", " + q(RESULT_PLACEHOLDER) + ", " + q(c.format()) + ", " + q(c.account() + "@" + c.pool()) + ");"),
                        removeFromQueue(c),
                        counter(c, "success", "AccountPool::markSuccess")),
                log(c, "INFO", "@@@@@ " + tag + " success")));

        out.add(new Scenario("brand", "Уточнён бренд",
                "Парсер вернул только бренд (ParserResultBrand): VIN остаётся в очереди с новым брендом.",
                List.of(logResult(c, 4, "<БРЕНД>"),
                        new Step("Обновить бренд в очереди", "VinQueue::updateBrand",
                                "UPDATE vin_queue SET brand = '<БРЕНД>'\nWHERE vin_queue_id = " + c.queueId() + ";"),
                        counter(c, "brand_success", "AccountPool::markBrandSuccess")),
                log(c, "INFO", "@@@@@ " + tag + " brand success")));

        out.add(new Scenario("404", "404 не найден",
                "VIN удаляется из очереди и попадает в чёрный список.",
                List.of(logResult(c, 1, "Not found"),
                        counter(c, "not_found", "AccountPool::markNotFound"),
                        removeFromQueue(c),
                        new Step("Заблокировать VIN", "Ban::blockVin",
                                "INSERT INTO vin_ban (catalog, brand, vin, cache_id, source)\nVALUES (" + q(c.catalog()) + ", "
                                        + q(c.brand()) + ", " + q(c.vin()) + ", " + q(c.cacheId()) + ", "
                                        + q(c.account() + "@" + c.pool()) + ");")),
                log(c, "INFO", "@@@@@ " + tag + " not found")));

        out.add(denied(c, 401, s.delay401, "Cookies аккаунта удаляются; parse_list дополнительно ждёт 30 минут."));
        out.add(denied(c, 402, s.delay402, "Cookies аккаунта удаляются; parse_list прекращает работу."));
        out.add(denied(c, 403, s.delay403, "Cookies аккаунта удаляются; parse_list дополнительно ждёт 30 минут."));

        out.add(new Scenario("406", "406 не поддерживается",
                "VIN удаляется из очереди без бана.",
                List.of(logResult(c, 1, "Vin not supported"),
                        counter(c, "not_found", "AccountPool::markNotFound"),
                        removeFromQueue(c)),
                log(c, "WARN", "@@@@@ Vin not supported")));

        out.add(new Scenario("err", "Прочая ошибка",
                "VIN остаётся в очереди (после 3 попыток больше не выбирается). После 6 ошибок подряд parse_list останавливается; при 429 ждёт 10 минут.",
                List.of(logResult(c, 2, "<ТЕКСТ_ОШИБКИ>"),
                        counter(c, "error", "AccountPool::markError")),
                log(c, "ERROR", "@@@@@ " + tag + " <ТЕКСТ_ОШИБКИ>")));
        return out;
    }

    public static Step removeFromQueue(Context c) {
        return new Step("Удалить VIN из очереди", "VinQueue::remove",
                "DELETE FROM vin_queue\nWHERE vin = " + q(c.vin()) + " AND cache_id = " + q(c.cacheId()) + ";");
    }

    private static Scenario denied(Context c, int code, int delay, String note) {
        return new Scenario(String.valueOf(code), code + " доступ запрещён",
                "Аккаунт отдыхает " + delay + " сек. " + note,
                List.of(logResult(c, 3, "Access denied (" + code + ")"),
                        counter(c, "access_denied", "AccountPool::markAccessDenied"),
                        new Step("Отправить аккаунт на паузу", "AccountPool::freeAccount",
                                "UPDATE account SET use_after = " + (now() + delay) + "\nWHERE pool = " + q(c.pool())
                                        + " AND name = " + q(c.account()) + ";")),
                log(c, "WARN", "@@@@@ " + c.pool() + " " + c.account() + " access denied"));
    }

    private static Step logResult(Context c, int result, String note) {
        // YTowOnt9 = base64(serialize([])) - пустой dump
        return new Step("Закрыть запись в журнале", "ParseLog::markUsageResult",
                "UPDATE parse_log SET\n    result = " + result + ",\n    note = " + q(note)
                        + ",\n    finished = now(),\n    dump = 'YTowOnt9'\nWHERE parse_log_id = <parse_log_id из INSERT>;");
    }

    private static Step counter(Context c, String column, String source) {
        return new Step("Обновить статистику аккаунта", source,
                "UPDATE account SET used_amount = used_amount + 1, " + column + " = " + column + " + 1\n"
                        + "WHERE account_id = " + accountId(c) + ";");
    }

    private static String accountId(Context c) {
        return c.accountId() != null ? String.valueOf(c.accountId())
                : "(SELECT account_id FROM account WHERE pool = " + q(c.pool()) + " AND name = " + q(c.account())
                + " AND date = current_date)";
    }

    private static String log(Context c, String level, String message) {
        return LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")) + " "
                + ThreadLocalRandom.current().nextInt(1000000, 10000000)
                + " [" + c.catalog() + "/" + c.vin() + " @parse_list/" + c.account() + "@] [" + level + "] " + message;
    }

    private static long now() {
        return System.currentTimeMillis() / 1000;
    }

    private static String q(String s) {
        return Sql.quote(s);
    }
}
