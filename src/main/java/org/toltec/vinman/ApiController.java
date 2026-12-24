package org.toltec.vinman;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;

import java.sql.SQLException;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

@RestController
@RequestMapping("/api")
public class ApiController {
    private static final Logger log = LoggerFactory.getLogger(ApiController.class);

    private final Store store;
    private final DbService db;
    private final RunService run;

    private final ApiCaller caller;
    private final DbWriter writer;

    public ApiController(Store store, DbService db, RunService run, ApiCaller caller, DbWriter writer,
                         BatchService batch) {
        this.batch = batch;
        this.writer = writer;
        this.caller = caller;
        this.store = store;
        this.db = db;
        this.run = run;
    }

    private final BatchService batch;

    public record AccountView(Model.Account account, String key, int used, long intervalSeconds, boolean working) {
    }

    public record ProfileView(Model.Profile profile, List<AccountView> accounts) {
    }

    public record ServerTime(long epochMillis, int offsetSeconds, String zone) {
    }

    public record State(Model.Settings settings, List<ProfileView> profiles, ServerTime server) {
    }

    public static class Bulk {
        public List<String> ids = new ArrayList<>();
        public Integer hourlyLimit;
        public String workFrom;
        public String workTo;
        public List<Integer> workDays;
        public String postfix;
        public Boolean enabled;
        public boolean delete;
        public boolean resetCounters;
    }

    public record Call(String url) {
    }

    public record Apply(String id) {
    }

    public static class Csv {
        public String text = "";
    }

    @GetMapping("/state")
    public State state() {
        synchronized (store) {
            ZonedDateTime now = ZonedDateTime.now();
            List<ProfileView> profiles = store.data().profiles.stream().map(p -> {
                return new ProfileView(p, p.accounts.stream().map(a -> new AccountView(a, run.accountKey(a),
                        run.usage(a, now).used, ScheduleSupport.intervalSeconds(a),
                        ScheduleSupport.isWorkingTime(a, now))).toList());
            }).toList();
            return new State(store.data().settings, profiles, new ServerTime(now.toInstant().toEpochMilli(),
                    now.getOffset().getTotalSeconds(), ZoneId.systemDefault().getId()));
        }
    }

    @PutMapping("/settings")
    public void settings(@RequestBody Model.Settings settings) {
        synchronized (store) {
            store.data().settings = settings;
            store.save();
        }
    }

    @PostMapping("/settings/test-db")
    public Map<String, String> testDb(@RequestBody Model.Db config) throws SQLException {
        return Map.of("message", db.test(config));
    }

    @PostMapping("/profiles")
    public Map<String, String> createProfile(@RequestBody Model.Profile profile) {
        synchronized (store) {
            profile.id = Store.newId();
            profile.jsonFormat = format(profile.jsonFormat);
            profile.accounts = new ArrayList<>();
            store.data().profiles.add(profile);
            store.save();
            return Map.of("id", profile.id);
        }
    }

    /** Параметры конфигурации; аккаунты меняются отдельными запросами. */
    @PutMapping("/profiles/{id}")
    public void updateProfile(@PathVariable("id") String id, @RequestBody Model.Profile in) {
        synchronized (store) {
            Model.Profile p = store.profile(id);
            p.name = in.name;
            p.pool = in.pool;
            p.cacheId = in.cacheId;
            p.jsonFormat = format(in.jsonFormat);
            p.respectPause = in.respectPause;
            p.rules = in.rules;
            store.save();
        }
    }

    private static String format(String s) {
        return s == null || s.isBlank() ? Model.DEFAULT_FORMAT : s.trim();
    }

    /** Копия конфигурации со всеми аккаунтами; у копии свои id и пустые счётчики. */
    @PostMapping("/profiles/{id}/clone")
    public Map<String, String> cloneProfile(@PathVariable("id") String id) throws java.io.IOException {
        synchronized (store) {
            ObjectMapper mapper = new ObjectMapper();
            Model.Profile copy = mapper.readValue(mapper.writeValueAsBytes(store.profile(id)), Model.Profile.class);
            copy.id = Store.newId();
            copy.name = copy.name + " (копия)";
            copy.accounts.forEach(a -> a.id = Store.newId());
            store.data().profiles.add(copy);
            store.save();
            return Map.of("id", copy.id);
        }
    }

    @PostMapping("/profiles/{id}/sample")
    public RunService.Sample sample(@PathVariable("id") String id) throws SQLException {
        return run.sample(id);
    }

    @DeleteMapping("/profiles/{id}")
    public void deleteProfile(@PathVariable("id") String id) {
        synchronized (store) {
            Model.Profile p = store.profile(id);
            p.accounts.forEach(a -> store.data().usage.remove(a.id));
            store.data().profiles.remove(p);
            store.save();
        }
    }

    @PostMapping("/profiles/{id}/accounts")
    public void saveAccount(@PathVariable("id") String id, @RequestBody Model.Account account) {
        synchronized (store) {
            Model.Profile p = store.profile(id);
            validate(account);
            if (account.id == null || account.id.isBlank()) {
                account.id = Store.newId();
                p.accounts.add(account);
            } else {
                int i = 0;
                while (i < p.accounts.size() && !p.accounts.get(i).id.equals(account.id)) i++;
                if (i == p.accounts.size()) throw new IllegalArgumentException("Аккаунт не найден");
                p.accounts.set(i, account);
            }
            store.save();
        }
    }

    @PostMapping("/profiles/{id}/bulk")
    public void bulk(@PathVariable("id") String id, @RequestBody Bulk bulk) {
        synchronized (store) {
            Model.Profile p = store.profile(id);
            if (bulk.workFrom != null) LocalTime.parse(bulk.workFrom);
            if (bulk.workTo != null) LocalTime.parse(bulk.workTo);
            for (Model.Account a : new ArrayList<>(p.accounts)) {
                if (!bulk.ids.contains(a.id)) continue;
                if (bulk.delete) {
                    p.accounts.remove(a);
                    store.data().usage.remove(a.id);
                    continue;
                }
                if (bulk.hourlyLimit != null) a.hourlyLimit = Math.max(0, bulk.hourlyLimit);
                if (bulk.workFrom != null) a.workFrom = bulk.workFrom;
                if (bulk.workTo != null) a.workTo = bulk.workTo;
                if (bulk.workDays != null) a.workDays = bulk.workDays;
                if (bulk.postfix != null) a.postfix = bulk.postfix;
                if (bulk.enabled != null) a.enabled = bulk.enabled;
                if (bulk.resetCounters) store.data().usage.remove(a.id);
            }
            store.save();
        }
    }

    @PostMapping("/profiles/{id}/import")
    public CsvImport.Result importCsv(@PathVariable("id") String id, @RequestBody Csv csv) {
        synchronized (store) {
            CsvImport.Result result = CsvImport.apply(store.profile(id), csv.text);
            store.save();
            return result;
        }
    }

    @PostMapping("/profiles/{id}/next-vin")
    public RunService.Response nextVin(@PathVariable("id") String id) throws SQLException {
        if (batch.active()) throw new IllegalArgumentException("Идёт пакетная обработка: сначала завершите её");
        return run.next(id);
    }

    @PostMapping("/profiles/{id}/batch")
    public BatchService.Status startBatch(@PathVariable("id") String id, @RequestBody BatchService.Options options)
            throws SQLException {
        return batch.start(id, options);
    }

    @GetMapping("/batch")
    public BatchService.Status batchStatus() {
        return batch.status();
    }

    /** action: pause, resume, abort */
    @PostMapping("/batch/{action}")
    public BatchService.Status batchControl(@PathVariable("action") String action) {
        return batch.control(action);
    }

    /** Долгий запрос (до 600 с), поэтому без блокировки store. */
    @PostMapping("/call-api")
    public ApiCaller.Result callApi(@RequestBody Call call) {
        return caller.call(call.url());
    }

    /** Единственный путь записи в базу: выполнить ранее показанный план. */
    @PostMapping("/apply")
    public Map<String, String> apply(@RequestBody Apply request) throws SQLException {
        return Map.of("message", writer.apply(request.id()));
    }

    private static void validate(Model.Account a) {
        if (a.login.isBlank() || a.accountName.isBlank() || a.password.isEmpty()) {
            throw new IllegalArgumentException("Заполните login, account_name и password");
        }
        LocalTime.parse(a.workFrom);
        LocalTime.parse(a.workTo);
        a.hourlyLimit = Math.max(0, a.hourlyLimit);
    }

    @ExceptionHandler(SQLException.class)
    @ResponseStatus(HttpStatus.BAD_GATEWAY)
    public Map<String, String> sqlError(SQLException e) {
        log.error("Ошибка PostgreSQL", e);
        return Map.of("message", "PostgreSQL: " + e.getMessage());
    }

    @ExceptionHandler({IllegalArgumentException.class, java.time.DateTimeException.class,
            HttpMessageNotReadableException.class})
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> badRequest(Exception e) {
        log.warn("Неверный запрос", e);
        return Map.of("message", String.valueOf(e.getMessage()));
    }

    @ExceptionHandler(RuntimeException.class)
    @ResponseStatus(HttpStatus.INTERNAL_SERVER_ERROR)
    public Map<String, String> unexpected(RuntimeException e) {
        log.error("Внутренняя ошибка", e);
        return Map.of("message", "Внутренняя ошибка: " + e);
    }
}
