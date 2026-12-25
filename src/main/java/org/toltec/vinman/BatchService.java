package org.toltec.vinman;

import jakarta.annotation.PreDestroy;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.SQLException;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAccumulator;
import java.util.concurrent.atomic.LongAdder;

/**
 * Пакетная обработка в один или много потоков.
 * <p>
 * Устройство (чтобы не захлебнуться на тысячах аккаунтов):
 * - всем состоянием владеет один поток-диспетчер, остальные присылают ему события;
 * - "поток" - это место для одного одновременного запроса к API; запросы асинхронные;
 * - в базу пишут не больше WRITERS соединений; если запись отстаёт, отправка притормаживает;
 * - у аккаунта не бывает двух запросов одновременно.
 */
@Service
public class BatchService {
    private static final Logger log = LoggerFactory.getLogger(BatchService.class);
    private static final int WRITERS = 8;
    private static final int MAX_WRITE_BACKLOG = 200;
    private static final int MAX_ACCOUNT_ERRORS = 6;       // как parse_list в vinner
    private static final int API_DOWN_LIMIT = 5;
    private static final int DB_FAIL_LIMIT = 3;
    private static final int RECONNECT_SECONDS = 15;
    private static final int EVENT_LINES = 100;

    public static class Options {
        /** Одновременных запросов; 0 - по числу аккаунтов. */
        public int threads = 1;
        /** Принудительная пауза потока после ответа, сек. */
        public double delaySeconds;
        /** Пауза между соседними отправками, мс (плавный разгон). */
        public int rampMillis = 10;
        /** Брать следующие пачки, пока в очереди есть VIN. */
        public boolean continuous;
        public boolean writeDb = true;
        /** Быстрая запись: постоянные соединения и один пакет запросов на результат. */
        public boolean fastDb;
        /** Ассоциировать аккаунт с брендом последнего успешного VIN. */
        public boolean stickyBrand;
        /** При потере связи с базой пробовать снова через RECONNECT_SECONDS. */
        public boolean reconnectDb;
        /** То же для API. */
        public boolean reconnectApi;
    }

    public record Status(String state, String message, String profileId, int threads, int accounts, int accountsOff,
                         int queued, int inFlight, int writing, int unwritten, long sent, long ok, long notFound,
                         long denied, long errors, long skipped, long written, List<String> events,
                         List<LoginStat> logins, Perf perf) {
        static Status idle() {
            return new Status("idle", "", null, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, List.of(), List.of(), null);
        }
    }

    /** Сводка по одному login. Лимит -1 = без ограничения. */
    public record LoginStat(String login, int accounts, long hourUsed, long hourLimit, long dayUsed, long dayLimit,
                            long ok, long notFound, long errors, int inFlight, String status) {
    }

    /**
     * Замеры и прогноз. -1: ещё нет данных (для лимитов - без ограничения).
     * dbShare - доля записи в базу в полном времени запроса, writerLoad - загрузка потоков записи, %.
     */
    public record Perf(long writes, double writeAvgMs, double writeMaxMs, double writeLastMs, double selectMs,
                       double apiAvgMs, double dbShare, double writerLoad, long techHour, long techDay,
                       long limitHour, long limitDay, long dbDay, String bottleneck, long fallbacks) {
    }

    private final Store store;
    private final DbService db;
    private final RunService run;
    private final ApiCaller api;
    private final DbWriter writer;
    private volatile Run current;

    public BatchService(Store store, DbService db, RunService run, ApiCaller api, DbWriter writer) {
        this.store = store;
        this.db = db;
        this.run = run;
        this.api = api;
        this.writer = writer;
    }

    public boolean active() {
        Run r = current;
        return r != null && r.thread.isAlive();
    }

    public Status status() {
        Run r = current;
        return r == null ? Status.idle() : r.status;
    }

    public synchronized Status start(String profileId, Options options) throws SQLException {
        if (active()) throw new IllegalArgumentException("Обработка уже запущена");
        if (options.threads < 0 || !(options.delaySeconds >= 0 && options.delaySeconds <= 86400)
                || options.rampMillis < 0 || options.rampMillis > 60000) {
            throw new IllegalArgumentException("Проверьте число потоков и задержки");
        }
        Run r = new Run(profileId, options);
        r.publish();
        current = r;
        r.thread.start();
        return r.status;
    }

    public synchronized Status control(String action) {
        Run r = current;
        if (r == null || !r.thread.isAlive()) throw new IllegalArgumentException("Обработка не запущена");
        switch (action) {
            case "pause" -> {
                r.paused = true;
                r.events.add(() -> {
                    r.retryAt = 0; // пользователь остановил - автопереподключение отменяется
                    if (r.paused) r.message = "Остановлено пользователем";
                });
            }
            case "resume" -> r.events.add(r::resume);
            case "abort" -> r.abort = true;
            default -> throw new IllegalArgumentException("Неизвестная команда");
        }
        r.events.add(() -> { }); // разбудить диспетчер
        return r.status;
    }

    @PreDestroy
    void shutdown() {
        Run r = current;
        if (r == null || !r.thread.isAlive()) return;
        r.abort = true;
        try {
            r.thread.join(15_000);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        store.save();
    }

    private static final class Acc {
        Model.Account a;
        String key;
        String ruleKey;
        long readyAt; // мс
        String brand = ""; // запомненный бренд (в нижнем регистре), "" - нет
        int errors;
        boolean off;
        boolean busy;
        // за сегодня: из таблицы account плюс ответы этого запуска
        long dayUsed, ok, notFound, failed;
    }

    private record Vin(long queueId, String vin, String brand, String catalog) {
    }

    private record Job(Acc acc, Vin vin, ApiCaller.Issued info, long sentAt) {
    }

    private record Unwritten(String vin, DbWriter.Plan plan, boolean connectionLost) {
    }

    /** Один запуск. Поля без volatile меняет только поток диспетчера. */
    private final class Run {
        final Thread thread = new Thread(this::loop, "vin-dispatch");
        final BlockingQueue<Runnable> events = new LinkedBlockingQueue<>();
        final ExecutorService writers = Executors.newFixedThreadPool(WRITERS, task -> {
            Thread t = new Thread(task, "vin-db");
            t.setDaemon(true);
            return t;
        });
        final AtomicInteger writing = new AtomicInteger();
        volatile boolean paused;
        volatile boolean abort;
        volatile Status status;

        final Options opt;
        final Model.Profile profile;
        final Model.Settings settings;
        final String database;
        final int threads;
        final ArrayDeque<Acc> idle = new ArrayDeque<>();
        final List<Acc> accounts = new ArrayList<>();
        /** Свободные потоки: значение - когда поток можно использовать, мс. */
        final PriorityQueue<Long> free = new PriorityQueue<>();
        final ArrayDeque<Vin> queue = new ArrayDeque<>();
        /** VIN, взятые в работу и ещё не записанные: повторно из базы не берутся. */
        final Set<String> held = new HashSet<>();
        final Map<String, Boolean> matchCache = new HashMap<>();
        final List<Unwritten> unwritten = new ArrayList<>();
        final ArrayDeque<String> lines = new ArrayDeque<>();
        String message = "Запуск";
        int inFlight;
        int apiDown;
        int dbFails;
        long sent, ok, notFound, denied, errors, skipped, written;
        long nextSend, lastSelect, lastSave;
        int lastAdded;
        final LongAdder fallbacks = new LongAdder();
        boolean loaded;
        boolean exhausted;
        boolean dirty;
        boolean done;
        /** Когда пробовать переподключиться, мс; 0 - не запланировано. */
        long retryAt;
        /** Перед продолжением проверить базу. */
        boolean dbLost;
        LocalDate day = LocalDate.now();
        List<LoginStat> logins = List.of();
        long lastStats;
        Perf perf;
        // замеры, нс; пишутся из потоков записи и HTTP
        final LongAdder writeNanos = new LongAdder();
        final LongAdder writeCount = new LongAdder();
        final LongAccumulator writeMax = new LongAccumulator(Math::max, 0);
        final LongAdder apiNanos = new LongAdder();
        final LongAdder apiCount = new LongAdder();
        volatile long writeLast;
        // только диспетчер
        long cycleNanos, cycleCount, activeNanos, selectNanos;
        long lastTick = System.nanoTime();

        Run(String profileId, Options opt) {
            this.opt = opt;
            if (!opt.writeDb) opt.continuous = false; // без записи те же VIN выбирались бы снова
            long now = System.currentTimeMillis();
            synchronized (store) {
                profile = store.profile(profileId);
                settings = store.data().settings;
                database = DbService.identity(settings.db);
                Set<String> keys = new HashSet<>();
                List<Model.Account> list = new ArrayList<>(profile.accounts);
                java.util.Collections.shuffle(list);
                list.sort(java.util.Comparator.comparingLong(
                        a -> run.usage(a, ZonedDateTime.now()).lastUsed));
                for (Model.Account a : list) {
                    String key = run.accountKey(a);
                    if (!a.enabled || !keys.add(key)) continue;
                    Acc acc = new Acc();
                    acc.a = a;
                    acc.key = key;
                    Model.Rules r = a.rules;
                    acc.ruleKey = r.allowWmi + "|" + r.denyWmi + "|" + r.allowBrand + "|" + r.denyBrand;
                    Model.Usage u = run.usage(a, ZonedDateTime.now());
                    if (a.hourlyLimit > 0) acc.readyAt = u.useAfter * 1000;
                    if (opt.stickyBrand) acc.brand = brandKey(u.brand);
                    accounts.add(acc);
                }
            }
            if (accounts.isEmpty()) throw new IllegalArgumentException("Нет включённых аккаунтов");
            idle.addAll(accounts);
            threads = opt.threads == 0 ? accounts.size() : Math.min(opt.threads, accounts.size());
            for (int i = 0; i < threads; i++) free.add(now);
        }

        // ---- диспетчер ----

        void loop() {
            event("Старт: потоков " + threads + ", аккаунтов " + accounts.size()
                    + (opt.writeDb ? "" : ", БЕЗ записи в базу"));
            try {
                while (!done) {
                    try {
                        step();
                    } catch (RuntimeException e) {
                        log.error("Ошибка диспетчера", e);
                        pause("Внутренняя ошибка: " + e);
                    }
                    publish();
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            } finally {
                writers.shutdown();
                writer.closeSessions();
                save(true);
                publish();
            }
        }

        private void step() throws InterruptedException {
            long wait = 200;
            long tick = System.nanoTime();
            if (!paused) activeNanos += tick - lastTick; // время на паузе не считается
            lastTick = tick;
            long now = System.currentTimeMillis();
            if (!paused && !abort && nextSend > now) wait = Math.max(1, Math.min(wait, nextSend - now));
            Runnable event = events.poll(wait, TimeUnit.MILLISECONDS);
            while (event != null) {
                event.run();
                event = events.poll();
            }
            save(false);
            boolean quiet = inFlight == 0 && writing.get() == 0;
            if (abort) {
                message = "Завершаем: ждём ответы на отправленные запросы (" + inFlight + ")";
                if (quiet) finish("Обработка завершена пользователем"
                        + (unwritten.isEmpty() ? "" : ", не записано результатов: " + unwritten.size()));
                return;
            }
            if (paused && retryAt > 0 && System.currentTimeMillis() >= retryAt) reconnect();
            if (paused) return;

            // пока выборка даёт VIN - почти сразу, впустую - не чаще раза в 5 секунд
            if (System.currentTimeMillis() - lastSelect > (lastAdded > 0 ? 200 : 5000)
                    && (!loaded || opt.continuous && queue.size() < threads)) {
                select();
                if (paused || done) return;
            }
            dispatch();

            quiet = inFlight == 0 && writing.get() == 0;
            if (quiet && loaded && accounts.stream().allMatch(a -> a.off)) {
                finish("Все аккаунты отключены из-за ошибок подряд");
            } else if (quiet && loaded && queue.isEmpty() && (!opt.continuous || exhausted)) {
                if (unwritten.isEmpty()) finish("Готово: подходящие VIN обработаны");
                else pause("Остались незаписанные результаты: «Продолжить» повторит запись, «Завершить» отбросит их");
            }
        }

        private void finish(String text) {
            done = true;
            message = text;
            event(text);
        }

        private void pause(String reason) {
            paused = true;
            message = reason;
            event("Пауза: " + reason);
        }

        /** Связь потеряна: пауза с автоматическим продолжением. Остановку по другой причине не отменяет. */
        private void lose(boolean database, String reason) {
            if (paused && retryAt == 0) return;
            if (database) dbLost = true;
            if (retryAt > 0) return; // попытка уже запланирована
            retryAt = System.currentTimeMillis() + RECONNECT_SECONDS * 1000L;
            pause(reason + ". Переподключение через " + RECONNECT_SECONDS + " сек");
        }

        private void reconnect() {
            if (dbLost) {
                try (Connection c = db.open(settings.db)) {
                    event("Связь с базой восстановлена");
                } catch (SQLException e) {
                    log.warn("Переподключение к базе не удалось: {}", e.getMessage());
                    retryAt = System.currentTimeMillis() + RECONNECT_SECONDS * 1000L;
                    message = "Нет связи с базой. Следующая попытка через " + RECONNECT_SECONDS + " сек";
                    event(message);
                    return;
                }
            }
            resume(); // API проверяется самими запросами
        }

        private boolean connectionLost(Throwable error) {
            for (Throwable t = error; t != null; t = t.getCause()) {
                if (t instanceof java.io.IOException) return true;
                if (t instanceof SQLException s && s.getSQLState() != null
                        && (s.getSQLState().startsWith("08") || s.getSQLState().startsWith("57P")
                        || s.getSQLState().equals("53300"))) return true;
            }
            return false;
        }

        void resume() {
            paused = false;
            retryAt = 0;
            dbLost = false;
            apiDown = 0;
            dbFails = 0;
            exhausted = false;
            message = "Работает";
            event("Продолжаем");
            List<Unwritten> again = new ArrayList<>(unwritten);
            unwritten.clear();
            for (Unwritten u : again) {
                writing.incrementAndGet();
                writers.execute(() -> {
                    Unwritten failed = write(u.vin(), u.plan());
                    events.add(() -> {
                        saved(u.vin(), failed);
                        writing.decrementAndGet();
                    });
                });
            }
        }

        private void dispatch() {
            if (opt.stickyBrand) dispatchByBrand();
            else dispatchAny();
            if (paused) return; // не затирать причину паузы
            if (!queue.isEmpty() && inFlight == 0) message = "Ожидание свободных аккаунтов или задержки";
            else if (inFlight > 0) message = "Работает";
        }

        private void dispatchAny() {
            long now = System.currentTimeMillis();
            ZonedDateTime time = ZonedDateTime.now();
            Set<String> noVin = new HashSet<>();
            int look = idle.size();
            while (look > 0 && !queue.isEmpty() && !paused && !abort && writing.get() < MAX_WRITE_BACKLOG
                    && !free.isEmpty() && free.peek() <= now && nextSend <= now) {
                look--;
                Acc acc = idle.poll();
                if (acc == null) return;
                if (acc.off) continue;
                if (acc.readyAt > now || noVin.contains(acc.ruleKey)) {
                    idle.add(acc);
                    continue;
                }
                boolean canSend;
                synchronized (store) {
                    canSend = available(acc, time);
                }
                if (!canSend) {
                    acc.readyAt = now + 5000; // проверим позже, не перебирая на каждом круге
                    idle.add(acc);
                    continue;
                }
                Vin vin = take(acc);
                if (vin == null) {
                    noVin.add(acc.ruleKey);
                    idle.add(acc);
                    continue;
                }
                send(acc, vin, time);
                if (opt.rampMillis > 0) nextSend = Math.max(nextSend + opt.rampMillis, now - 100);
            }
        }

        // ---- привязка аккаунтов к брендам ----

        private boolean canDispatch(long now) {
            return !queue.isEmpty() && !paused && !abort && writing.get() < MAX_WRITE_BACKLOG
                    && !free.isEmpty() && free.peek() <= now && nextSend <= now;
        }

        /** Раздача с учётом запомненных брендов: VIN идут по порядку очереди, аккаунт подбирается под VIN. */
        private void dispatchByBrand() {
            long now = System.currentTimeMillis();
            if (!canDispatch(now)) return;
            ZonedDateTime time = ZonedDateTime.now();
            List<Acc> ready = new ArrayList<>(); // в порядке простоя
            synchronized (store) {
                for (Acc acc : idle) {
                    if (acc.off || acc.readyAt > now) continue;
                    if (available(acc, time)) ready.add(acc);
                    else acc.readyAt = now + 5000;
                }
            }
            /* есть ли в очереди VIN запомненного бренда, подходящий аккаунту; действительно до следующей отправки */
            Map<Acc, Boolean> ownWork = new HashMap<>();
            for (Vin v : new ArrayList<>(queue)) {
                if (ready.isEmpty() || !canDispatch(now)) return;
                Acc acc = pick(v, ready, ownWork);
                if (acc == null) continue;
                String brand = brandKey(v.brand());
                if (!brand.isEmpty() && !acc.brand.isEmpty() && !brand.equals(acc.brand)) remember(acc, brand);
                ready.remove(acc);
                idle.remove(acc);
                queue.remove(v);
                ownWork.clear();
                send(acc, v, time);
                if (opt.rampMillis > 0) nextSend = Math.max(nextSend + opt.rampMillis, now - 100);
            }
        }

        /**
         * Аккаунт для VIN: 1) свободный с этим брендом; 2) свободный без бренда;
         * 3) свободный с другим брендом, для которого в очереди нет VIN, - его бренд заменяется.
         */
        private Acc pick(Vin v, List<Acc> ready, Map<Acc, Boolean> ownWork) {
            String brand = brandKey(v.brand());
            Acc unbound = null;
            Acc other = null;
            for (Acc acc : ready) {
                if (!matches(acc, v)) continue;
                if (!brand.isEmpty() && brand.equals(acc.brand)) return acc;
                if (acc.brand.isEmpty()) {
                    if (unbound == null) unbound = acc;
                } else if (other == null && !ownWork.computeIfAbsent(acc, this::hasOwnWork)) {
                    other = acc;
                }
            }
            return unbound != null ? unbound : other;
        }

        private boolean hasOwnWork(Acc acc) {
            return queue.stream().anyMatch(v -> acc.brand.equals(brandKey(v.brand())) && matches(acc, v));
        }

        private String brandKey(String brand) {
            return brand == null ? "" : brand.trim().toLowerCase(Locale.ROOT);
        }

        /** Запоминает бренд аккаунта; сохраняется в vinman.json вместе со счётчиками. */
        private void remember(Acc acc, String brand) {
            if (brand.equals(acc.brand)) return;
            acc.brand = brand;
            synchronized (store) {
                run.usage(acc.a, ZonedDateTime.now()).brand = brand;
            }
            dirty = true;
        }

        /** График, часовой и дневной лимит. Вызывать под блокировкой store. */
        private boolean available(Acc acc, ZonedDateTime time) {
            return ScheduleSupport.isWorkingTime(acc.a, time)
                    && !ScheduleSupport.limitReached(acc.a, run.usage(acc.a, time).used)
                    && !dayReached(acc);
        }

        private boolean dayReached(Acc acc) {
            return acc.a.hourlyLimit > 0 && acc.dayUsed >= RunService.maxUsage(acc.a);
        }

        private void newDay() {
            LocalDate today = LocalDate.now();
            if (today.equals(day)) return;
            day = today;
            for (Acc a : accounts) a.dayUsed = a.ok = a.notFound = a.failed = 0;
        }

        private boolean matches(Acc acc, Vin v) {
            String wmi = v.vin().substring(0, Math.min(3, v.vin().length()));
            return matchCache.computeIfAbsent(acc.ruleKey + "|" + wmi + "|" + v.brand(),
                    k -> RuleMatcher.matches(acc.a.rules, v.vin(), v.brand()));
        }

        private Vin take(Acc acc) {
            for (Iterator<Vin> i = queue.iterator(); i.hasNext(); ) {
                Vin v = i.next();
                if (matches(acc, v)) {
                    i.remove();
                    return v;
                }
            }
            return null;
        }

        private void send(Acc acc, Vin v, ZonedDateTime time) {
            long epoch = time.toEpochSecond();
            long useAfter;
            synchronized (store) {
                Model.Usage u = run.usage(acc.a, time);
                u.used++;
                u.lastUsed = epoch;
                u.useAfter = epoch + Math.round(ScheduleSupport.intervalSeconds(acc.a)
                        * ThreadLocalRandom.current().nextDouble(1.0, 1.05)); // не раньше, чем 1 час / лимит
                useAfter = u.useAfter;
            }
            dirty = true;
            if (acc.a.hourlyLimit > 0) acc.readyAt = useAfter * 1000;
            ApiCaller.Issued info = new ApiCaller.Issued(v.vin(), v.catalog(), acc.key, acc.a.proxy, v.brand(),
                    profile.cacheId, profile.pool, v.queueId(), RunService.maxUsage(acc.a), useAfter, database, profile.jsonFormat);
            Job job = new Job(acc, v, info, System.nanoTime());
            free.poll();
            acc.busy = true;
            inFlight++;
            sent++;
            try {
                api.callAsync(run.apiUrl(settings.api, acc.a, v.vin()), info).whenComplete((d, error) -> {
                    if (error == null && !d.apiDown()) {
                        apiNanos.add(System.nanoTime() - job.sentAt());
                        apiCount.increment();
                    }
                    writing.incrementAndGet();
                    writers.execute(() -> process(job, d, error));
                });
            } catch (RuntimeException e) {
                log.error("Не удалось отправить запрос для VIN {}", v.vin(), e);
                release(job);
                synchronized (store) { // запроса не было: лимит возвращается
                    Model.Usage u = run.usage(acc.a, ZonedDateTime.now());
                    if (u.used > 0) u.used--;
                    u.useAfter = 0;
                }
                acc.readyAt = 0;
                queue.addFirst(v);
                sent--;
                pause("Не удалось отправить запрос, проверьте настройки API: " + e.getMessage());
            }
        }

        // ---- потоки записи ----

        /** Выполняется в пуле записи. Диспетчер получает событие в любом случае. */
        private void process(Job job, ApiCaller.Done d, Throwable error) {
            Unwritten failed = null;
            try {
                if (error == null && !d.apiDown() && opt.writeDb) {
                    ApiCaller.Result r = d.result();
                    DbWriter.Plan plan = writer.build(job.info(), r.outcome(), r.message(), r.body(), d.dump());
                    if (plan != null) failed = write(job.vin().vin(), plan);
                }
            } catch (RuntimeException e) {
                log.error("Ошибка обработки ответа по VIN {}", job.vin().vin(), e);
                error = e;
            } finally {
                Unwritten result = failed;
                Throwable broken = error;
                events.add(() -> received(job, d, broken, result));
                writing.decrementAndGet();
            }
        }

        /** Запись с повторами. Возвращает план, если записать не удалось и его можно повторить. */
        private Unwritten write(String vin, DbWriter.Plan plan) {
            SQLException last = null;
            for (int attempt = 0; attempt < 3; attempt++) {
                try {
                    if (attempt > 0) Thread.sleep(2000L * attempt);
                    long from = System.nanoTime();
                    if (!opt.fastDb) writer.execute(plan);
                    else if (!writer.executeFast(plan)) fallbacks.increment();
                    long spent = System.nanoTime() - from;
                    writeNanos.add(spent);
                    writeCount.increment();
                    writeMax.accumulate(spent);
                    writeLast = spent;
                    return null;
                } catch (DbWriter.CommitUnknownException e) {
                    log.error("VIN {}: результат записи неизвестен", vin, e);
                    events.add(() -> event(vin + ": " + e.getMessage()));
                    return null;
                } catch (SQLException e) {
                    last = e;
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            log.error("VIN {}: не записано в базу", vin, last);
            String text = last == null ? "прервано" : last.getMessage();
            events.add(() -> event(vin + ": не записано. " + text));
            return new Unwritten(vin, plan, connectionLost(last));
        }

        // ---- события ----

        private void release(Job job) {
            inFlight--;
            job.acc().busy = false;
            free.add(System.currentTimeMillis() + Math.round(opt.delaySeconds * 1000));
            idle.add(job.acc());
        }

        private void saved(String vin, Unwritten failed) {
            if (failed == null) {
                written++;
                dbFails = 0;
                held.remove(vin);
            } else {
                unwritten.add(failed);
                dbFails++;
                if (opt.reconnectDb && failed.connectionLost()) lose(true, "Нет связи с базой");
                else if (dbFails >= DB_FAIL_LIMIT && !paused) pause("База не принимает записи, проверьте PostgreSQL");
            }
        }

        private void received(Job job, ApiCaller.Done d, Throwable error, Unwritten failed) {
            release(job);
            Acc acc = job.acc();
            if (error != null) {
                errors++;
                event(job.vin().vin() + ": " + error);
                return;
            }
            if (d.apiDown()) {
                // запрос не дошёл: VIN и лимит возвращаются, в базу ничего не пишется
                synchronized (store) {
                    Model.Usage u = run.usage(acc.a, ZonedDateTime.now());
                    if (u.used > 0) u.used--;
                    u.useAfter = 0; // запроса не было - паузы по лимиту тоже
                }
                sent--;
                queue.addFirst(job.vin());
                acc.readyAt = System.currentTimeMillis() + 5000;
                apiDown++;
                if (opt.reconnectApi) lose(false, d.result().message());
                else if (apiDown >= API_DOWN_LIMIT && !paused) pause(d.result().message());
                return;
            }
            apiDown = 0;
            cycleNanos += System.nanoTime() - job.sentAt(); // поток занят: ответ API + очередь и запись в базу
            cycleCount++;
            newDay();
            acc.dayUsed++;
            switch (d.result().outcome()) {
                case "ok" -> acc.ok++;
                case "404", "406" -> acc.notFound++;
                default -> acc.failed++;
            }
            if (opt.writeDb) saved(job.vin().vin(), failed);
            String outcome = d.result().outcome();
            long rest = 0;
            switch (outcome) {
                case "ok" -> {
                    ok++;
                    String brand = brandKey(job.vin().brand());
                    if (opt.stickyBrand && !brand.isEmpty()) remember(acc, brand);
                }
                case "404", "406" -> notFound++;
                case "401" -> rest = settings.delay401;
                case "402" -> rest = settings.delay402;
                case "403" -> rest = settings.delay403;
                default -> {
                    errors++;
                    if (d.result().message().contains("Too many requests")) rest = 600;
                }
            }
            if ("401".equals(outcome) || "402".equals(outcome) || "403".equals(outcome)) denied++;
            if (!"err".equals(outcome)) acc.errors = 0;
            else if (++acc.errors >= MAX_ACCOUNT_ERRORS) {
                acc.off = true;
                // VIN, которые больше некому отдать, убираются из пачки
                queue.removeIf(v -> accounts.stream().noneMatch(a -> !a.off && matches(a, v)));
                event(acc.key + ": " + MAX_ACCOUNT_ERRORS + " ошибок подряд, отключён до следующего запуска");
            }
            if (rest > 0) acc.readyAt = Math.max(acc.readyAt, System.currentTimeMillis() + rest * 1000);
            if (!"ok".equals(outcome)) event(job.vin().vin() + " · " + acc.key + ": " + d.result().message());
        }

        // ---- выбор пачки ----

        private void select() {
            lastSelect = System.currentTimeMillis();
            lastAdded = 0;
            ZonedDateTime time = ZonedDateTime.now();
            try (Connection c = db.open(settings.db)) {
                if (!loaded) loadPauses(c);
                List<Model.Rules> rules = new ArrayList<>();
                synchronized (store) {
                    for (Acc a : accounts) {
                        if (!a.off && a.readyAt <= lastSelect && available(a, time)) {
                            rules.add(a.a.rules);
                        }
                    }
                }
                if (rules.isEmpty()) {
                    message = "Ожидание свободных аккаунтов";
                    if (!loaded && !opt.continuous) pause("Сейчас нет свободных аккаунтов (график, лимит или пауза)");
                    return;
                }
                int target = 2 * rules.size();
                if (queue.size() >= target) return;
                long from = System.nanoTime();
                List<Map<String, Object>> rows = db.all(c, run.queueSql(profile, rules, target + held.size()));
                selectNanos = System.nanoTime() - from;
                List<Vin> fresh = new ArrayList<>();
                for (Map<String, Object> row : rows) {
                    if (queue.size() + fresh.size() >= target) break;
                    String vin = String.valueOf(row.get("vin")).trim();
                    if (!held.add(vin)) continue;
                    Object brand = row.get("brand");
                    Object catalog = row.get("catalog");
                    fresh.add(new Vin(((Number) row.get("vin_queue_id")).longValue(), vin,
                            brand == null ? "" : brand.toString().trim(),
                            catalog == null ? "" : catalog.toString().trim()));
                }
                Set<String> known;
                try {
                    known = known(c, fresh);
                } catch (SQLException e) {
                    fresh.forEach(v -> held.remove(v.vin())); // выберутся снова после восстановления
                    throw e;
                }
                int added = 0;
                for (Vin v : fresh) {
                    if (known.contains(v.vin())) drop(v);
                    else if (accounts.stream().anyMatch(a -> !a.off && matches(a, v))) {
                        queue.add(v);
                        added++;
                    } // без подходящего аккаунта VIN остаётся в held и больше не выбирается
                }
                loaded = true;
                lastAdded = added;
                exhausted = fresh.isEmpty();
                if (added > 0) event("Выбрано из очереди VIN: " + added);
            } catch (SQLException e) {
                log.error("Не удалось выбрать VIN", e);
                if (opt.reconnectDb && connectionLost(e)) lose(true, "Нет связи с базой: " + e.getMessage());
                else pause("Ошибка PostgreSQL: " + e.getMessage());
            }
        }

        /** Паузы и счётчики за сегодня из таблицы account. */
        private void loadPauses(Connection c) throws SQLException {
            Map<String, Long> pauses = new HashMap<>();
            Map<String, Map<String, Object>> today = new HashMap<>();
            for (Map<String, Object> row : db.all(c, "select name, max(use_after) as use_after,"
                    + " sum(used_amount) as used, sum(success) as ok, sum(not_found) as not_found,"
                    + " sum(error) as error, sum(access_denied) as denied from account where pool = "
                    + Sql.quote(profile.pool) + " and date = current_date group by name")) {
                String name = String.valueOf(row.get("name"));
                today.put(name, row);
                pauses.put(name, number(row, "use_after"));
            }
            day = LocalDate.now();
            for (Acc a : accounts) {
                a.readyAt = Math.max(a.readyAt, pauses.getOrDefault(a.key, 0L) * 1000);
                Map<String, Object> row = today.getOrDefault(a.key, Map.of());
                a.dayUsed = number(row, "used");
                a.ok = number(row, "ok");
                a.notFound = number(row, "not_found");
                a.failed = number(row, "error") + number(row, "denied");
            }
        }

        /** VIN пачки, уже лежащие в vin_cache или vin_ban. */
        private Set<String> known(Connection c, List<Vin> batch) throws SQLException {
            Set<String> found = new HashSet<>();
            for (int from = 0; from < batch.size(); from += 1000) {
                String in = String.join(", ", batch.subList(from, Math.min(batch.size(), from + 1000)).stream()
                        .map(v -> Sql.quote(v.vin())).toList());
                String where = " where cache_id = " + Sql.quote(profile.cacheId) + " and vin in (" + in + ")";
                for (Map<String, Object> row : db.all(c, "select vin from vin_cache" + where
                        + " union select vin from vin_ban" + where)) {
                    found.add(String.valueOf(row.get("vin")).trim());
                }
            }
            return found;
        }

        private void drop(Vin v) {
            skipped++;
            if (!opt.writeDb) return;
            ApiCaller.Issued info = new ApiCaller.Issued(v.vin(), v.catalog(), "-", "", v.brand(), profile.cacheId,
                    profile.pool, v.queueId(), 0, 0, database, profile.jsonFormat);
            writing.incrementAndGet();
            writers.execute(() -> {
                try {
                    writer.removeFromQueue(info);
                    events.add(() -> {
                        held.remove(v.vin());
                        writing.decrementAndGet();
                    });
                } catch (SQLException | RuntimeException e) {
                    log.warn("VIN {} не удалён из очереди", v.vin(), e);
                    writing.decrementAndGet();
                }
            });
        }

        // ---- статистика по login ----

        private List<LoginStat> loginStats() {
            newDay();
            ZonedDateTime time = ZonedDateTime.now();
            Map<String, List<Acc>> groups = new TreeMap<>();
            for (Acc a : accounts) groups.computeIfAbsent(a.a.login, k -> new ArrayList<>()).add(a);
            List<LoginStat> result = new ArrayList<>();
            synchronized (store) {
                groups.forEach((login, list) -> result.add(loginStat(login, list, time)));
            }
            return List.copyOf(result);
        }

        private LoginStat loginStat(String login, List<Acc> list, ZonedDateTime time) {
            long now = System.currentTimeMillis();
            long hourUsed = 0, hourLimit = 0, dayUsed = 0, dayLimit = 0, okCount = 0, missing = 0, failed = 0;
            boolean noHourLimit = false, noDayLimit = false;
            int busy = 0, alive = 0, ready = 0, byHour = 0, byDay = 0, byPause = 0;
            long until = Long.MAX_VALUE;
            for (Acc a : list) {
                int used = run.usage(a.a, time).used;
                boolean working = ScheduleSupport.isWorkingTime(a.a, time);
                hourUsed += used;
                dayUsed += a.dayUsed;
                okCount += a.ok;
                missing += a.notFound;
                failed += a.failed;
                if (a.busy) busy++;
                // в лимит часа входят те, кто сейчас в рабочем окне или уже работал в этот час
                if (working || used > 0) {
                    if (a.a.hourlyLimit <= 0) noHourLimit = true;
                    else hourLimit += a.a.hourlyLimit;
                }
                if (a.a.workDays.contains(time.getDayOfWeek().getValue())) {
                    if (a.a.hourlyLimit <= 0) noDayLimit = true;
                    else dayLimit += RunService.maxUsage(a.a);
                }
                if (a.off) continue;
                alive++;
                if (!working) continue;
                if (dayReached(a)) byDay++;
                else if (ScheduleSupport.limitReached(a.a, used)) byHour++;
                else if (a.readyAt > now + 5000) {
                    byPause++;
                    until = Math.min(until, a.readyAt);
                } else ready++;
            }
            String text;
            if (busy > 0) text = "работает";
            else if (done) text = "запуск закончен";
            else if (paused || abort) text = "остановлен";
            else if (alive == 0) text = "отключён: ошибки";
            else if (ready > 0) text = queue.isEmpty() ? "ждёт VIN" : "работает";
            else if (byHour > 0) text = "пауза: часовой лимит";
            else if (byDay > 0) text = "пауза: дневной лимит";
            else if (byPause > 0) text = "пауза до " + Instant.ofEpochMilli(until).atZone(ZoneId.systemDefault())
                    .format(DateTimeFormatter.ofPattern("dd.MM HH:mm"));
            else text = "вне рабочего времени";
            return new LoginStat(login, list.size(), hourUsed, noHourLimit ? -1 : hourLimit, dayUsed,
                    noDayLimit ? -1 : dayLimit, okCount, missing, failed, busy, text);
        }

        private long number(Map<String, Object> row, String column) {
            return row.get(column) instanceof Number n ? n.longValue() : 0;
        }

        // ---- замеры и прогноз ----

        private Perf measure() {
            long writes = writeCount.sum();
            long responses = apiCount.sum();
            double writeAvg = writes == 0 ? -1 : writeNanos.sum() / 1e6 / writes;
            double apiAvg = responses == 0 ? -1 : apiNanos.sum() / 1e6 / responses;
            double share = -1;
            double load = -1;
            double rate = -1; // запросов в секунду
            String bottleneck = "";
            if (cycleCount > 0) {
                double cycle = cycleNanos / 1e9 / cycleCount;
                if (writeAvg >= 0) share = Math.min(100, writeAvg / 10 / cycle);
                long alive = accounts.stream().filter(a -> !a.off).count();
                rate = Math.min(threads, alive) / Math.max(0.001, cycle + opt.delaySeconds);
                bottleneck = threads < alive ? "число потоков и время ответа" : "число аккаунтов и время ответа";
                if (opt.rampMillis > 0 && 1000.0 / opt.rampMillis < rate) {
                    rate = 1000.0 / opt.rampMillis;
                    bottleneck = "пауза между отправками";
                }
                if (writeAvg > 0 && WRITERS * 1000.0 / writeAvg < rate) {
                    rate = WRITERS * 1000.0 / writeAvg;
                    bottleneck = "запись в базу";
                }
            }
            if (writes > 0 && activeNanos > 0) {
                load = Math.min(100, 100.0 * writeNanos.sum() / ((double) activeNanos * WRITERS));
            }

            long limitHour = 0;
            long limitDay = 0;
            boolean freeHour = false;
            boolean freeDay = false;
            ZonedDateTime time = ZonedDateTime.now();
            for (Acc acc : accounts) {
                if (acc.off) continue;
                if (ScheduleSupport.isWorkingTime(acc.a, time)) {
                    if (acc.a.hourlyLimit <= 0) freeHour = true;
                    else limitHour += acc.a.hourlyLimit;
                }
                if (acc.a.workDays.contains(time.getDayOfWeek().getValue())) {
                    if (acc.a.hourlyLimit <= 0) freeDay = true;
                    else limitDay += RunService.maxUsage(acc.a);
                }
            }
            return new Perf(writes, writeAvg, writes == 0 ? -1 : writeMax.get() / 1e6,
                    writes == 0 ? -1 : writeLast / 1e6, selectNanos == 0 ? -1 : selectNanos / 1e6, apiAvg, share, load,
                    rate < 0 ? -1 : Math.round(rate * 3600), rate < 0 ? -1 : Math.round(rate * 86400),
                    freeHour ? -1 : limitHour, freeDay ? -1 : limitDay,
                    writeAvg > 0 ? Math.round(WRITERS * 86_400_000.0 / writeAvg) : -1, bottleneck, fallbacks.sum());
        }

        // ---- служебное ----

        /** vinman.json большой: сохраняется не на каждый запрос, а раз в 5 секунд. */
        private void save(boolean now) {
            if (!dirty || (!now && System.currentTimeMillis() - lastSave < 5000)) return;
            lastSave = System.currentTimeMillis();
            try {
                store.save();
                dirty = false;
            } catch (RuntimeException e) {
                log.error("Не удалось сохранить счётчики", e);
            }
        }

        private void event(String text) {
            lines.addFirst(LocalDateTime.now().format(DateTimeFormatter.ofPattern("HH:mm:ss")) + " " + text);
            while (lines.size() > EVENT_LINES) lines.removeLast();
        }

        void publish() {
            String state = done ? "finished" : abort ? "stopping" : paused && retryAt > 0 ? "reconnect" : paused ? "paused" : "running";
            // сводка по тысячам аккаунтов считается не чаще раза в секунду
            if (done || System.currentTimeMillis() - lastStats >= 1000) {
                lastStats = System.currentTimeMillis();
                logins = loginStats();
                perf = measure();
            }
            status = new Status(state, message, profile.id, threads, accounts.size(),
                    (int) accounts.stream().filter(a -> a.off).count(), queue.size(), inFlight, writing.get(),
                    unwritten.size(), sent, ok, notFound, denied, errors, skipped, written, List.copyOf(lines), logins, perf);
        }
    }
}
