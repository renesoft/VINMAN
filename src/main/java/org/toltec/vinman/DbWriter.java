package org.toltec.vinman;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;

/**
 * Единственный класс, который изменяет базу.
 * Правила безопасности:
 * 1) всё выполняется одной транзакцией, любая неожиданность - rollback целиком;
 * 2) UPDATE и DELETE сначала блокируют ОДНУ строку (LIMIT 1 FOR UPDATE) и меняют только её по tableoid + ctid;
 * 3) каждый изменяющий запрос обязан затронуть ровно 1 строку;
 * 4) имена таблиц и колонок - только константы из этого файла, значения - только параметры;
 * 5) SQL строится на сервере, из браузера приходит лишь одноразовый номер плана.
 */
@Service
public class DbWriter {
    private static final Logger log = LoggerFactory.getLogger(DbWriter.class);
    static final String FORMAT = "json-2026-01";

    private enum Kind { ACCOUNT, UPDATE, DELETE, PARSE_LOG, INSERT_IF_ABSENT }

    /** Значение, которое станет известно во время выполнения. */
    private enum Ref { ACCOUNT_ID, PARSE_LOG_ID }

    private record Op(Kind kind, String title, String source, String table, String sql, List<Object> args,
                      String where, List<Object> whereArgs) {
    }

    record Plan(ApiCaller.Issued info, List<Op> ops, Fast fast) {
    }

    /** Итог запроса для быстрой записи: то же конечное состояние, что и после всех ops. */
    record Fast(String outcome, int result, String note, String body, String dump, long now, long accountUseAfter) {
    }

    private record Session(String key, Connection connection) {
    }

    /** Постоянные соединения и номера суточных записей account для быстрой записи. */
    private final ConcurrentLinkedDeque<Session> sessions = new ConcurrentLinkedDeque<>();
    private final Map<String, Object> accountIds = new ConcurrentHashMap<>();

    /** Ошибка на commit: неизвестно, записано или нет, поэтому повторять нельзя. */
    static final class CommitUnknownException extends SQLException {
        CommitUnknownException(String message, Throwable cause) {
            super(message, cause);
        }
    }

    /** Записи одного аккаунта идут строго по очереди, разных - параллельно. */
    private final Object[] locks = java.util.stream.IntStream.range(0, 64).mapToObj(i -> new Object()).toArray();

    public record Prepared(String id, List<QueryBuilder.Step> steps) {
    }

    private final Store store;
    private final DbService db;
    private final Map<String, Plan> plans = new LinkedHashMap<>() {
        @Override
        protected boolean removeEldestEntry(Map.Entry<String, Plan> eldest) {
            return size() > 100;
        }
    };

    public DbWriter(Store store, DbService db) {
        this.store = store;
        this.db = db;
    }

    /** Строит план изменений по исходу вызова API. Ничего не выполняет. */
    public Prepared prepare(ApiCaller.Issued i, String outcome, String message, String body, String dump) {
        Plan plan = build(i, outcome, message, body, dump);
        if (plan == null) return new Prepared(null, List.of());
        String id = UUID.randomUUID().toString();
        synchronized (plans) {
            plans.put(id, plan);
        }
        return new Prepared(id, plan.ops().stream().map(DbWriter::preview).toList());
    }

    /** План без сохранения в списке одноразовых номеров (для пакетного режима). */
    Plan build(ApiCaller.Issued i, String outcome, String message, String body, String dump) {
        if (i.vin().isBlank() || i.cacheId().isBlank() || i.pool().isBlank() || i.account().isBlank()) {
            log.warn("План изменений не построен: пустые vin, cache_id, pool или account");
            return null;
        }
        int delay;
        synchronized (store) {
            Model.Settings s = store.data().settings;
            delay = switch (outcome) {
                case "401" -> s.delay401;
                case "402" -> s.delay402;
                case "403" -> s.delay403;
                default -> 0;
            };
        }
        long now = System.currentTimeMillis() / 1000;
        String source = i.account() + "@" + i.pool();
        List<Op> ops = new ArrayList<>();

        ops.add(new Op(Kind.ACCOUNT, "Найти или завести суточную запись аккаунта", "AccountPool::getAccountByName",
                "account",
                "INSERT INTO account(pool, name, used_amount, last_used, use_after, max_usage, date) "
                        + "VALUES (?, ?, 0, 0, 0, ?, now()::date) RETURNING account_id",
                List.of(i.pool(), i.account(), i.maxUsage()),
                "pool = ? AND name = ? AND date = current_date", List.of(i.pool(), i.account())));
        ops.add(account("Отметить использование аккаунта", "AccountPool::markAccount",
                "last_used = ?, use_after = ?", now, i.useAfter()));
        ops.add(queue(i, Kind.UPDATE, "Увеличить счётчик попыток VIN", "VinQueue::startParsing",
                "try_count = try_count + 1, try_after = now() + interval '300 second'"));
        ops.add(new Op(Kind.PARSE_LOG, "Открыть запись в журнале разбора", "ParseLog::markUsage", "parse_log",
                "INSERT INTO parse_log(vin, catalog, account_name, account_pool) VALUES (?, ?, ?, ?) RETURNING parse_log_id",
                List.of(i.vin(), i.catalog(), i.account(), i.pool()), null, List.of()));

        int result = switch (outcome) {
            case "ok" -> 0;
            case "404", "406" -> 1;
            case "401", "402", "403" -> 3;
            default -> 2;
        };
        String note = switch (outcome) {
            case "ok" -> "";
            case "404" -> "Not found";
            case "406" -> "Vin not supported";
            case "401", "402", "403" -> "Access denied (" + outcome + ")";
            default -> message.length() > 250 ? message.substring(0, 250) : message;
        };
        ops.add(new Op(Kind.UPDATE, "Закрыть запись в журнале", "ParseLog::markUsageResult", "parse_log",
                "result = ?, note = ?, finished = now(), dump = ?", List.of(result, note, dump),
                "parse_log_id = ?", List.of(Ref.PARSE_LOG_ID)));

        switch (outcome) {
            case "ok" -> {
                ops.add(new Op(Kind.INSERT_IF_ABSENT, "Записать результат по VIN (если его ещё нет)", "Cache::put",
                        "vin_cache", "INSERT INTO vin_cache(cache_id, vin, data, format, source) VALUES (?, ?, ?, ?, ?)",
                        List.of(i.cacheId(), i.vin(), body, FORMAT, source),
                        "cache_id = ? AND vin = ?", List.of(i.cacheId(), i.vin())));
                ops.add(queue(i, Kind.DELETE, "Удалить VIN из очереди", "VinQueue::remove", ""));
                ops.add(counter("success", "AccountPool::markSuccess"));
            }
            case "404" -> {
                ops.add(counter("not_found", "AccountPool::markNotFound"));
                ops.add(queue(i, Kind.DELETE, "Удалить VIN из очереди", "VinQueue::remove", ""));
                ops.add(new Op(Kind.INSERT_IF_ABSENT, "Заблокировать VIN (если ещё не заблокирован)", "Ban::blockVin",
                        "vin_ban", "INSERT INTO vin_ban(catalog, brand, vin, cache_id, source) VALUES (?, ?, ?, ?, ?)",
                        List.of(i.catalog(), i.brand(), i.vin(), i.cacheId(), source),
                        "cache_id = ? AND vin = ?", List.of(i.cacheId(), i.vin())));
            }
            case "406" -> {
                ops.add(counter("not_found", "AccountPool::markNotFound"));
                ops.add(queue(i, Kind.DELETE, "Удалить VIN из очереди", "VinQueue::remove", ""));
            }
            case "401", "402", "403" -> {
                ops.add(counter("access_denied", "AccountPool::markAccessDenied"));
                ops.add(account("Отправить аккаунт на паузу", "AccountPool::freeAccount", "use_after = ?", now + delay));
            }
            default -> ops.add(counter("error", "AccountPool::markError"));
        }

        boolean denied = outcome.equals("401") || outcome.equals("402") || outcome.equals("403");
        return new Plan(i, List.copyOf(ops),
                new Fast(outcome, result, note, body, dump, now, denied ? now + delay : i.useAfter()));
    }

    /** VIN уже есть в кэше или в бане: удалить только его строку из очереди. */
    void removeFromQueue(ApiCaller.Issued i) throws SQLException {
        execute(new Plan(i, List.of(queue(i, Kind.DELETE, "Удалить VIN из очереди", "VinQueue::remove", "")), null));
    }

    private static Op account(String title, String source, String set, Object... args) {
        return new Op(Kind.UPDATE, title, source, "account", set, List.of(args),
                "account_id = ?", List.of(Ref.ACCOUNT_ID));
    }

    private static Op counter(String column, String source) {
        return account("Обновить статистику аккаунта", source,
                "used_amount = used_amount + 1, " + column + " = " + column + " + 1");
    }

    private static Op queue(ApiCaller.Issued i, Kind kind, String title, String source, String set) {
        return new Op(kind, title, source, "vin_queue", set, List.of(),
                "vin_queue_id = ? AND vin = ? AND cache_id = ?", List.of(i.queueId(), i.vin(), i.cacheId()));
    }

    /** Выполняет план один раз. */
    public String apply(String id) throws SQLException {
        Plan plan;
        synchronized (plans) {
            plan = plans.remove(id);
        }
        if (plan == null) throw new IllegalArgumentException("Эти изменения уже внесены или устарели");

        try {
            execute(plan);
        } catch (CommitUnknownException e) {
            log.error("Изменения для VIN {}: результат неизвестен", plan.info().vin(), e);
            throw e;
        } catch (SQLException e) {
            log.error("Изменения для VIN {} не внесены", plan.info().vin(), e);
            synchronized (plans) {
                plans.put(id, plan); // ничего не изменено, можно повторить
            }
            throw e;
        }
        return "Изменения внесены в базу";
    }

    /** Одна транзакция на весь план. */
    void execute(Plan plan) throws SQLException {
        synchronized (locks[Math.floorMod((plan.info().pool() + "|" + plan.info().account()).hashCode(), locks.length)]) {
            boolean commitStarted = false;
            try {
                Model.Db config;
                synchronized (store) {
                    config = store.data().settings.db;
                }
                if (!DbService.identity(config).equals(plan.info().database())) {
                    throw new SQLException("Настройки базы изменились после получения VIN");
                }
                try (Connection c = db.openForWrite(config)) {
                    try {
                        try (Statement s = c.createStatement()) {
                            s.execute("SET LOCAL lock_timeout = '10s'");
                            s.execute("SET LOCAL statement_timeout = '30s'");
                        }
                        Map<Ref, Object> refs = new LinkedHashMap<>();
                        for (Op op : plan.ops()) run(c, op, refs);
                        commitStarted = true;
                        c.commit();
                    } finally {
                        if (!commitStarted) c.rollback();
                    }
                }
            } catch (SQLException | RuntimeException e) {
                if (commitStarted) {
                    throw new CommitUnknownException("Ошибка при commit, результат неизвестен - проверьте базу. " + e.getMessage(), e);
                }
                throw new SQLException("Всё отменено, база не изменена. " + e.getMessage(), e);
            }
        }
        log.info("Изменения для VIN {} внесены, операций: {}", plan.info().vin(), plan.ops().size());
    }

    // ---- быстрая запись ----

    /**
     * Постоянное соединение, все изменения одним пакетом, commit без ожидания диска.
     * При любой ошибке до commit транзакция отменяется и план выполняется обычным способом.
     *
     * @return false, если пришлось писать обычным способом
     */
    boolean executeFast(Plan plan) throws SQLException {
        if (plan.fast() == null) {
            execute(plan);
            return true;
        }
        try {
            synchronized (locks[Math.floorMod((plan.info().pool() + "|" + plan.info().account()).hashCode(), locks.length)]) {
                fast(plan);
            }
            return true;
        } catch (CommitUnknownException e) {
            throw e;
        } catch (SQLException | RuntimeException e) {
            log.warn("VIN {}: быстрая запись не прошла, пишем обычным способом", plan.info().vin(), e);
            execute(plan);
            return false;
        }
    }

    private void fast(Plan plan) throws SQLException {
        ApiCaller.Issued i = plan.info();
        Model.Db config;
        synchronized (store) {
            config = store.data().settings.db;
        }
        if (!DbService.identity(config).equals(i.database())) {
            throw new SQLException("Настройки базы изменились после получения VIN");
        }
        Session session = session(config);
        String accountKey = i.database() + "|" + i.pool() + "|" + i.account();
        boolean commitStarted = false;
        boolean reusable = false;
        try {
            Connection c = session.connection();
            Object accountId = accountIds.get(accountKey);
            if (accountId == null) {
                Map<Ref, Object> refs = new LinkedHashMap<>();
                run(c, plan.ops().get(0), refs); // найти или завести запись account
                accountId = refs.get(Ref.ACCOUNT_ID);
            }
            pipeline(c, i, plan.fast(), accountId);
            commitStarted = true;
            c.commit();
            reusable = true;
            accountIds.put(accountKey, accountId);
        } catch (SQLException | RuntimeException e) {
            accountIds.remove(accountKey);
            if (commitStarted) {
                throw new CommitUnknownException("Ошибка при commit, результат неизвестен - проверьте базу. " + e.getMessage(), e);
            }
            throw e;
        } finally {
            if (reusable) sessions.push(session);
            else close(session); // незавершённую транзакцию сервер отменит
        }
    }

    /** Все запросы уходят на сервер за один проход по сети. */
    private static void pipeline(Connection c, ApiCaller.Issued i, Fast f, Object accountId) throws SQLException {
        String column = switch (f.outcome()) {
            case "ok" -> "success";
            case "404", "406" -> "not_found";
            case "401", "402", "403" -> "access_denied";
            default -> "error";
        };
        StringBuilder sql = new StringBuilder("UPDATE account SET last_used = ?, use_after = ?, used_amount = used_amount + 1, ")
                .append(column).append(" = ").append(column).append(" + 1 WHERE account_id = ? AND date = current_date");
        List<Object> args = new ArrayList<>(List.of(f.now(), f.accountUseAfter(), accountId));

        boolean remove = f.outcome().equals("ok") || f.outcome().equals("404") || f.outcome().equals("406");
        sql.append(remove ? "; DELETE FROM vin_queue"
                : "; UPDATE vin_queue SET try_count = try_count + 1, try_after = now() + interval '300 second'");
        sql.append(" WHERE vin_queue_id = ? AND vin = ? AND cache_id = ?");
        args.addAll(List.of(i.queueId(), i.vin(), i.cacheId()));

        sql.append("; INSERT INTO parse_log(vin, catalog, account_name, account_pool, result, note, finished, dump) "
                + "VALUES (?, ?, ?, ?, ?, ?, now(), ?)");
        args.addAll(List.of(i.vin(), i.catalog(), i.account(), i.pool(), f.result(), f.note(), f.dump()));

        String source = i.account() + "@" + i.pool();
        if (f.outcome().equals("ok")) {
            sql.append("; INSERT INTO vin_cache(cache_id, vin, data, format, source) SELECT ?, ?, ?, ?, ? "
                    + "WHERE NOT EXISTS (SELECT 1 FROM vin_cache WHERE cache_id = ? AND vin = ?)");
            args.addAll(List.of(i.cacheId(), i.vin(), f.body(), FORMAT, source, i.cacheId(), i.vin()));
        } else if (f.outcome().equals("404")) {
            sql.append("; INSERT INTO vin_ban(catalog, brand, vin, cache_id, source) SELECT ?, ?, ?, ?, ? "
                    + "WHERE NOT EXISTS (SELECT 1 FROM vin_ban WHERE cache_id = ? AND vin = ?)");
            args.addAll(List.of(i.catalog(), i.brand(), i.vin(), i.cacheId(), source, i.cacheId(), i.vin()));
        }

        try (PreparedStatement s = statement(c, sql.toString(), args, Map.of())) {
            s.execute();
            // account, vin_queue и parse_log: ровно по одной строке
            for (int n = 0; n < 3; n++) {
                if (n > 0) s.getMoreResults();
                int count = s.getUpdateCount();
                if (count != 1) throw new SQLException("Запрос " + (n + 1) + ": затронуто строк " + count + " вместо 1");
            }
            if (s.getMoreResults() || s.getUpdateCount() > 1) throw new SQLException("Неожиданный результат вставки");
        }
    }

    private Session session(Model.Db config) throws SQLException {
        String key = DbService.identity(config) + "|" + config.user + "|" + config.password;
        for (Session s; (s = sessions.poll()) != null; ) {
            if (s.key().equals(key)) return s;
            close(s);
        }
        Connection c = db.openForWrite(config);
        try (Statement s = c.createStatement()) {
            s.execute("SET synchronous_commit = off");
            s.execute("SET lock_timeout = '10s'");
            s.execute("SET statement_timeout = '30s'");
            c.commit();
        } catch (SQLException e) {
            c.close();
            throw e;
        }
        return new Session(key, c);
    }

    void closeSessions() {
        for (Session s; (s = sessions.poll()) != null; ) close(s);
        accountIds.clear();
    }

    private static void close(Session s) {
        try {
            s.connection().close();
        } catch (SQLException e) {
            log.debug("Соединение не закрылось", e);
        }
    }

    private void run(Connection c, Op op, Map<Ref, Object> refs) throws SQLException {
        switch (op.kind()) {
            case ACCOUNT -> {
                Object accountId = value(c, "SELECT account_id FROM account WHERE " + op.where() + " LIMIT 1 FOR UPDATE",
                        op.whereArgs(), refs);
                if (accountId == null) accountId = value(c, op.sql(), op.args(), refs);
                if (accountId == null) throw new SQLException("Не получен account_id");
                refs.put(Ref.ACCOUNT_ID, accountId);
            }
            case PARSE_LOG -> {
                Object logId = value(c, op.sql(), op.args(), refs);
                if (logId == null) throw new SQLException("Не получен parse_log_id");
                refs.put(Ref.PARSE_LOG_ID, logId);
            }
            case INSERT_IF_ABSENT -> {
                if (value(c, "SELECT 1 FROM " + op.table() + " WHERE " + op.where() + " LIMIT 1",
                        op.whereArgs(), refs) == null) {
                    one(c, op.sql(), op.args(), refs, op.title());
                }
            }
            case UPDATE, DELETE -> {
                String tableOid;
                String ctid;
                try (PreparedStatement s = statement(c, lockSql(op), op.whereArgs(), refs);
                     ResultSet rs = s.executeQuery()) {
                    if (!rs.next()) throw new SQLException(op.title() + ": строка не найдена в " + op.table());
                    tableOid = rs.getString(1);
                    ctid = rs.getString(2);
                }
                List<Object> args = new ArrayList<>(op.kind() == Kind.UPDATE ? op.args() : List.of());
                args.add(tableOid);
                args.add(ctid);
                one(c, changeSql(op, "?::oid", "?::tid"), args, refs, op.title());
            }
        }
    }

    private static String lockSql(Op op) {
        return "SELECT tableoid::text, ctid::text FROM " + op.table() + " WHERE " + op.where() + " LIMIT 1 FOR UPDATE";
    }

    private static String changeSql(Op op, String tableOid, String ctid) {
        String head = op.kind() == Kind.DELETE ? "DELETE FROM " + op.table() : "UPDATE " + op.table() + " SET " + op.sql();
        return head + " WHERE tableoid = " + tableOid + " AND ctid = " + ctid;
    }

    private static PreparedStatement statement(Connection c, String sql, List<Object> args, Map<Ref, Object> refs)
            throws SQLException {
        PreparedStatement s = c.prepareStatement(sql);
        try {
            for (int n = 0; n < args.size(); n++) {
                Object v = args.get(n);
                if (v instanceof Ref ref) v = refs.get(ref);
                if (v == null) throw new SQLException("Нет значения параметра");
                s.setObject(n + 1, v);
            }
        } catch (SQLException e) {
            s.close();
            throw e;
        }
        return s;
    }

    private static Object value(Connection c, String sql, List<Object> args, Map<Ref, Object> refs) throws SQLException {
        try (PreparedStatement s = statement(c, sql, args, refs); ResultSet rs = s.executeQuery()) {
            return rs.next() ? rs.getObject(1) : null;
        }
    }

    private static void one(Connection c, String sql, List<Object> args, Map<Ref, Object> refs, String title)
            throws SQLException {
        try (PreparedStatement s = statement(c, sql, args, refs)) {
            int count = s.executeUpdate();
            if (count != 1) throw new SQLException(title + ": затронуто строк " + count + " вместо 1");
        }
    }

    // ---- показ плана: те же строки SQL, что и при выполнении, с подставленными значениями ----

    private static QueryBuilder.Step preview(Op op) {
        String sql = switch (op.kind()) {
            case ACCOUNT -> fill("SELECT account_id FROM account WHERE " + op.where() + " LIMIT 1 FOR UPDATE", op.whereArgs())
                    + ";\n-- только если записи нет:\n" + fill(op.sql(), op.args()) + ";";
            case PARSE_LOG -> fill(op.sql(), op.args()) + ";";
            case INSERT_IF_ABSENT -> fill("SELECT 1 FROM " + op.table() + " WHERE " + op.where() + " LIMIT 1", op.whereArgs())
                    + ";\n-- только если записи нет:\n" + fill(op.sql(), op.args()) + ";";
            case UPDATE, DELETE -> fill(lockSql(op), op.whereArgs()) + ";\n-- ровно эта одна строка:\n"
                    + fill(changeSql(op, "<tableoid>", "<ctid>"), op.kind() == Kind.UPDATE ? op.args() : List.of()) + ";";
        };
        return new QueryBuilder.Step(op.title(), op.source(), sql);
    }

    private static String fill(String sql, List<Object> args) {
        String[] parts = sql.split("\\?", -1);
        StringBuilder out = new StringBuilder(parts[0]);
        for (int n = 1; n < parts.length; n++) {
            Object v = args.get(n - 1);
            if (v instanceof Ref ref) out.append(ref == Ref.ACCOUNT_ID ? "<account_id>" : "<parse_log_id>");
            else if (v instanceof Number) out.append(v);
            else {
                String s = v.toString();
                out.append(Sql.quote(s.length() > 200 ? s.substring(0, 200) + "… всего символов: " + s.length() : s));
            }
            out.append(parts[n]);
        }
        return out.toString();
    }
}
