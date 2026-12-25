package org.toltec.vinman;

import com.fasterxml.jackson.annotation.JsonProperty;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Всё, что сохраняется на диск. Публичные поля - чтобы не писать геттеры. */
public final class Model {
    private Model() {
    }

    public static final String DEFAULT_FORMAT = "json-2026-01";

    public static class Data {
        public Settings settings = new Settings();
        public List<Profile> profiles = new ArrayList<>();
        /** ключ - id аккаунта */
        public Map<String, Usage> usage = new LinkedHashMap<>();
    }

    public static class Settings {
        public Db db = new Db();
        public Api api = new Api();
        /** Задержки из vinner config.php (VinDelay), секунды */
        public int delay401 = 7200;
        public int delay402 = 86400;
        public int delay403 = 7200;
    }

    public static class Db {
        public String host = "localhost";
        public int port = 5433;
        public String database = "WSC.Vinner";
        public String user = "postgres";
        public String password = "";
    }

    public static class Api {
        public String host = "localhost";
        public int port = 18701;
        public String path = "/partslink";
        public String locale = "en-EN";
        public String headless = "1";
        public String keep = "1";
        /** Шаблон параметра account: {login} - логин без дефисов, {name}, {postfix} */
        public String accountTemplate = "{login}-{name}{postfix}";
    }

    public static class Rules {
        public List<String> allowWmi = new ArrayList<>();
        public List<String> denyWmi = new ArrayList<>();
        public List<String> allowBrand = new ArrayList<>();
        public List<String> denyBrand = new ArrayList<>();
    }

    public static class Profile {
        public String id;
        public String name = "Новая конфигурация";
        /** pool в терминах vinner: VAG, BMW, Renault ... */
        public String pool = "VAG";
        /** cache_id таблиц vin_queue / vin_cache / vin_ban */
        public String cacheId = "etka_xml";
        /** Идентификатор формата JSON: пишется в vin_cache.format */
        public String jsonFormat = DEFAULT_FORMAT;
        public boolean respectPause = false;
        public Rules rules = new Rules();
        public List<Account> accounts = new ArrayList<>();
    }

    public static class Account {
        public String id;
        public String login = "";
        public String accountName = "";
        public String password = "";
        public String proxy = "";
        public String postfix = "";
        public boolean enabled = true;
        /** Кодов за календарный час (время сервера); 0 - без лимита */
        public int hourlyLimit = 3;
        /** Дневной лимит из старых версий: только читается и пересчитывается в часовой */
        @JsonProperty(value = "dailyLimit", access = JsonProperty.Access.WRITE_ONLY)
        public Integer legacyDailyLimit;
        public String workFrom = "08:00";
        public String workTo = "20:00";
        /** 1 = понедельник ... 7 = воскресенье */
        public List<Integer> workDays = new ArrayList<>(List.of(1, 2, 3, 4, 5, 6, 7));
        public Rules rules = new Rules();
    }

    public static class Usage {
        /** Час, за который посчитан used: yyyy-MM-ddTHH */
        public String hour = "";
        public int used;
        public long lastUsed;
        public long useAfter;
        /** Бренд аккаунта для режима «ассоциировать аккаунт с брендом» */
        public String brand = "";
    }
}
