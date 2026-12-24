package org.toltec.vinman;

import org.springframework.stereotype.Service;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ThreadLocalRandom;
import java.util.stream.Collectors;

/** Кнопка "Получить VIN": повторяет один шаг vinner parse_list. */
@Service
public class RunService {
    private final Store store;
    private final DbService db;

    private final ApiCaller api;

    public RunService(Store store, DbService db, ApiCaller api) {
        this.api = api;
        this.store = store;
        this.db = db;
    }

    public record Response(String status, String message, Map<String, Object> entry, String account, String apiUrl,
                           List<QueryBuilder.Step> executed, List<QueryBuilder.Step> before,
                           List<QueryBuilder.Scenario> outcomes, List<String> skipped) {
    }

    private record Candidate(Model.Account account, Model.Usage usage) {
    }

    public Response next(String profileId) throws SQLException {
        synchronized (store) {
            return doNext(store.profile(profileId));
        }
    }

    public record Sample(String sql, List<Map<String, Object>> rows, String note) {
    }

    /** Только чтение: до 100 VIN по тем же критериям, что и рабочая выборка. */
    public Sample sample(String profileId) throws SQLException {
        Model.Profile p;
        Model.Db config;
        String select;
        String note = "Критерии: конфигурация и аккаунты, свободные сейчас";
        List<Model.Account> enabled;
        synchronized (store) {
            p = store.profile(profileId);
            config = store.data().settings.db;
            ZonedDateTime now = ZonedDateTime.now();
            enabled = p.accounts.stream().filter(a -> a.enabled).toList();
            List<Model.Rules> rules = enabled.stream()
                    .filter(a -> {
                        Model.Usage u = usage(a, now);
                        return ScheduleSupport.isWorkingTime(a, now) && !ScheduleSupport.limitReached(a, u.used)
                                && !(a.hourlyLimit > 0 && u.useAfter > now.toEpochSecond());
                    })
                    .map(a -> a.rules).toList();
            if (rules.isEmpty()) {
                rules = enabled.stream().map(a -> a.rules).toList();
                note = "Свободных аккаунтов сейчас нет: критерии взяты по всем включённым";
            }
            if (rules.isEmpty()) {
                rules = List.of(new Model.Rules()); // без ограничений по аккаунтам
                note = "Включённых аккаунтов нет: только правила конфигурации";
            }
            select = queueSql(p, rules, 100);
        }
        try (Connection c = db.open(config)) {
            List<Map<String, Object>> rows = db.all(c, select);
            if (!rows.isEmpty()) {
                String where = " where cache_id = " + Sql.quote(p.cacheId) + " and vin in (" + String.join(", ",
                        rows.stream().map(r -> Sql.quote(str(r.get("vin")).trim())).toList()) + ")";
                Set<String> cached = vins(c, "select vin from vin_cache" + where);
                Set<String> banned = vins(c, "select vin from vin_ban" + where);
                for (Map<String, Object> row : rows) {
                    String vin = str(row.get("vin")).trim();
                    String brand = str(row.get("brand")).trim();
                    row.put("в кэше", cached.contains(vin) ? "да" : "нет");
                    row.put("в бане", banned.contains(vin) ? "да" : "нет");
                    row.put("подходящих аккаунтов", enabled.stream()
                            .filter(a -> RuleMatcher.matches(a.rules, vin, brand)).count());
                }
            }
            return new Sample(select, rows, note);
        }
    }

    private Set<String> vins(Connection c, String sql) throws SQLException {
        return db.all(c, sql).stream().map(r -> str(r.get("vin")).trim()).collect(Collectors.toSet());
    }

    private Response doNext(Model.Profile p) throws SQLException {
        ZonedDateTime now = ZonedDateTime.now(); // время сервера
        long epoch = now.toEpochSecond();
        List<String> skipped = new ArrayList<>();
        List<Candidate> candidates = new ArrayList<>();

        for (Model.Account a : p.accounts) {
            Model.Usage u = usage(a, now);
            String label = accountKey(a);
            if (!a.enabled) skipped.add(label + ": выключен");
            else if (!ScheduleSupport.isWorkingTime(a, now)) skipped.add(label + ": нерабочее время (" + a.workFrom + "–" + a.workTo + ")");
            else if (ScheduleSupport.limitReached(a, u.used)) skipped.add(label + ": часовой лимит исчерпан (" + u.used + "/" + a.hourlyLimit + ")");
            else if (a.hourlyLimit > 0 && u.useAfter > epoch) skipped.add(label + ": пауза до " + time(u.useAfter));
            else candidates.add(new Candidate(a, u));
        }
        if (candidates.isEmpty()) {
            return stop("no_account", p.accounts.isEmpty() ? "В конфигурации нет аккаунтов" : "Нет свободных аккаунтов", skipped);
        }

        String select = queueSql(p, candidates.stream().map(c -> c.account().rules).toList(), 1);
        List<QueryBuilder.Step> executed = new ArrayList<>();
        executed.add(new QueryBuilder.Step("Выбрать VIN из очереди", "VinQueue::getQueueItems", select));

        try (Connection c = db.open(store.data().settings.db)) {
            Map<String, Object> row = db.first(c, select);
            if (row == null) {
                return new Response("empty", "В очереди нет подходящих VIN", null, null, null,
                        executed, List.of(), List.of(), skipped);
            }
            String vin = str(row.get("vin")).trim();
            String brand = str(row.get("brand")).trim();
            String catalog = str(row.get("catalog")).trim();
            long queueId = ((Number) row.get("vin_queue_id")).longValue();

            String cacheSql = "select data, format from vin_cache where vin = " + Sql.quote(vin)
                    + " and cache_id = " + Sql.quote(p.cacheId) + ";";
            String banSql = "select 1 as banned from vin_ban where vin = " + Sql.quote(vin)
                    + " and cache_id = " + Sql.quote(p.cacheId) + ";";
            executed.add(new QueryBuilder.Step("Проверить кэш результатов", "Cache::get", cacheSql));
            boolean cached = db.first(c, cacheSql) != null;
            boolean banned = false;
            if (!cached) {
                executed.add(new QueryBuilder.Step("Проверить чёрный список", "Ban::checkVin", banSql));
                banned = db.first(c, banSql) != null;
            }
            if (cached || banned) {
                QueryBuilder.Context ctx = new QueryBuilder.Context(vin, brand, catalog, p.cacheId, queueId,
                        p.pool, "", null, 0, 0, p.jsonFormat);
                return new Response("skipped",
                        cached ? "VIN уже есть в vin_cache: API не вызывается, VIN удаляется из очереди"
                                : "VIN в vin_ban: API не вызывается, VIN удаляется из очереди",
                        row, null, null, executed, List.of(QueryBuilder.removeFromQueue(ctx)), List.of(), skipped);
            }

            // Как AccountPool::getAccount: сортировка по давности, случайный из самых "отдохнувших" 20%
            List<Candidate> fit = new ArrayList<>(candidates.stream()
                    .filter(x -> RuleMatcher.matches(x.account().rules, vin, brand))
                    .sorted(Comparator.comparingLong((Candidate x) -> x.usage().lastUsed))
                    .toList());

            while (!fit.isEmpty()) {
                int top = (int) Math.ceil(fit.size() * 0.2);
                Candidate chosen = fit.remove(ThreadLocalRandom.current().nextInt(top));
                Model.Account a = chosen.account();
                String key = accountKey(a);

                String accountSql = "select account_id, use_after from account where pool = " + Sql.quote(p.pool)
                        + " and date = current_date and name = " + Sql.quote(key) + ";";
                Map<String, Object> accountRow = db.first(c, accountSql);
                if (accountRow != null && accountRow.get("use_after") instanceof Number n && n.longValue() > epoch) {
                    skipped.add(key + ": в таблице account пауза до " + time(n.longValue()));
                    continue;
                }
                executed.add(new QueryBuilder.Step("Прочитать запись аккаунта", "AccountPool::getAccountByName", accountSql));

                Model.Usage u = chosen.usage();
                long interval = ScheduleSupport.intervalSeconds(a);
                u.used++;
                u.lastUsed = epoch;
                u.useAfter = epoch + Math.round(interval * ThreadLocalRandom.current().nextDouble(1.0, 1.05)); // не раньше, чем 1 час / лимит
                store.save();

                Long accountId = accountRow == null ? null : ((Number) accountRow.get("account_id")).longValue();
                QueryBuilder.Context ctx = new QueryBuilder.Context(vin, brand, catalog, p.cacheId, queueId,
                        p.pool, key, accountId, maxUsage(a), u.useAfter, p.jsonFormat);
                String url = apiUrl(store.data().settings.api, a, vin);
                api.register(url, new ApiCaller.Issued(vin, catalog, key, a.proxy, brand, p.cacheId, p.pool,
                        queueId, maxUsage(a), u.useAfter, DbService.identity(store.data().settings.db), p.jsonFormat));
                return new Response("ok",
                        "VIN передан аккаунту " + key + " (" + u.used + "/" + ScheduleSupport.limitText(a) + " за этот час"
                                + (interval > 0 ? ", следующий по графику после " + time(u.useAfter) : "") + ")",
                        row, key, url, executed,
                        QueryBuilder.beforeCall(ctx), QueryBuilder.outcomes(ctx, store.data().settings), skipped);
            }
            return new Response("no_account", "Для этого VIN нет подходящего аккаунта", row, null, null,
                    executed, List.of(), List.of(), skipped);
        }
    }

    private static Response stop(String status, String message, List<String> skipped) {
        return new Response(status, message, null, null, null, List.of(), List.of(), List.of(), skipped);
    }

    /** VinQueue::getQueueItems с criteria: правила конфигурации И (правила любого свободного аккаунта). */
    String queueSql(Model.Profile p, List<Model.Rules> accountRules, int limit) {
        List<String> where = new ArrayList<>();
        where.add("cache_id = " + Sql.quote(p.cacheId));
        where.add("try_count < 3");
        where.add("try_after < now()");
        String own = RuleMatcher.toSql(p.rules);
        if (own != null) where.add(own);
        List<String> any = accountRules.stream().map(RuleMatcher::toSql).toList();
        if (any.stream().noneMatch(java.util.Objects::isNull)) {
            where.add("(" + String.join(" or ", any.stream().distinct().map(s -> "(" + s + ")").toList()) + ")");
        }
        where.add("added < now()");
        return "select *\nfrom vin_queue\nwhere " + String.join("\n  and ", where)
                + "\norder by priority, random()\nlimit " + limit + ";";
    }

    public Model.Usage usage(Model.Account a, ZonedDateTime now) {
        Model.Usage u = store.data().usage.computeIfAbsent(a.id, k -> new Model.Usage());
        String hour = now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH"));
        if (!hour.equals(u.hour)) {
            u.hour = hour;
            u.used = 0;
        }
        return u;
    }

    public String accountKey(Model.Account a) {
        return store.data().settings.api.accountTemplate
                .replace("{login}", a.login.replace("-", ""))
                .replace("{name}", a.accountName)
                .replace("{postfix}", a.postfix);
    }

    String apiUrl(Model.Api api, Model.Account a, String vin) {
        StringBuilder url = new StringBuilder("http://").append(api.host).append(':').append(api.port)
                .append(api.path.startsWith("/") ? api.path : "/" + api.path)
                .append("?login=").append(enc(a.login))
                .append("&account_name=").append(enc(a.accountName))
                .append("&account=").append(enc(accountKey(a)))
                .append("&password=").append(enc(a.password));
        if (!a.proxy.isBlank()) url.append("&proxy=").append(enc(a.proxy));
        return url.append("&locale=").append(enc(api.locale))
                .append("&headless=").append(enc(api.headless))
                .append("&keep=").append(enc(api.keep))
                .append("&vin=").append(enc(vin))
                .toString();
    }

    private static String enc(String s) {
        return URLEncoder.encode(s, StandardCharsets.UTF_8).replace("+", "%20");
    }

    /** max_usage в таблице account - суточный: часовой лимит × часы окна. */
    static int maxUsage(Model.Account a) {
        if (a.hourlyLimit <= 0) return 999999;
        return (int) Math.min(999999L, a.hourlyLimit * ((ScheduleSupport.windowSeconds(a) + 3599) / 3600));
    }

    private static String time(long epoch) {
        return Instant.ofEpochSecond(epoch).atZone(ZoneId.systemDefault())
                .format(DateTimeFormatter.ofPattern("dd.MM HH:mm"));
    }

    private static String str(Object o) {
        return o == null ? "" : o.toString();
    }
}
