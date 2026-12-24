package org.toltec.vinman;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** CSV: login,account_name,password,proxy[,postfix,hourly_limit,work_from,work_to,allow_wmi,deny_wmi,allow_brand,deny_brand] */
public final class CsvImport {
    private static final org.slf4j.Logger log = org.slf4j.LoggerFactory.getLogger(CsvImport.class);

    private CsvImport() {
    }

    private static final List<String> DEFAULT_COLUMNS = List.of("login", "account_name", "password", "proxy",
            "postfix", "hourly_limit", "work_from", "work_to", "allow_wmi", "deny_wmi", "allow_brand", "deny_brand");

    public record Result(int added, int updated, List<String> errors) {
    }

    public static Result apply(Model.Profile profile, String csv) {
        List<String> lines = csv.replace("\uFEFF", "").lines().filter(l -> !l.isBlank()).toList();
        int added = 0, updated = 0;
        List<String> errors = new ArrayList<>();
        if (lines.isEmpty()) return new Result(0, 0, List.of("Пустой CSV"));

        String head = lines.get(0);
        char delimiter = count(head, ';') > count(head, ',') ? ';' : ',';
        boolean hasHeader = head.toLowerCase(Locale.ROOT).replace("\"", "").startsWith("login" + delimiter);
        List<String> columns = hasHeader
                ? split(head, delimiter).stream().map(s -> s.trim().toLowerCase(Locale.ROOT)).toList()
                : DEFAULT_COLUMNS;

        for (int i = hasHeader ? 1 : 0; i < lines.size(); i++) {
            List<String> cells = split(lines.get(i), delimiter);
            Map<String, String> row = new HashMap<>();
            for (int j = 0; j < Math.min(cells.size(), columns.size()); j++) {
                row.put(columns.get(j), "password".equals(columns.get(j)) ? cells.get(j) : cells.get(j).trim());
            }
            String login = row.getOrDefault("login", "");
            String name = row.getOrDefault("account_name", "");
            if (login.isEmpty() || name.isEmpty() || row.getOrDefault("password", "").isEmpty()) {
                errors.add("Строка " + (i + 1) + ": нужны login, account_name и password");
                continue;
            }
            Model.Account a = profile.accounts.stream()
                    .filter(x -> x.login.equals(login) && x.accountName.equals(name)).findFirst().orElse(null);
            boolean isNew = a == null;
            if (isNew) {
                a = new Model.Account();
                a.id = Store.newId();
                a.login = login;
                a.accountName = name;
            }
            // сначала разбор всех значений: строка с ошибкой не должна менять аккаунт
            Integer hourly = null;
            Integer daily = null;
            String from = null;
            String to = null;
            try {
                String limit = row.getOrDefault("hourly_limit", "");
                if (!limit.isEmpty()) hourly = Math.max(0, Integer.parseInt(limit));
                String value = row.getOrDefault("work_from", "");
                if (!value.isEmpty()) from = java.time.LocalTime.parse(value).toString();
                value = row.getOrDefault("work_to", "");
                if (!value.isEmpty()) to = java.time.LocalTime.parse(value).toString();
                value = row.getOrDefault("daily_limit", ""); // CSV старого формата
                if (limit.isEmpty() && !value.isEmpty()) daily = Integer.parseInt(value);
            } catch (RuntimeException e) {
                log.warn("Импорт CSV: ошибка в строке {}", i + 1, e);
                errors.add("Строка " + (i + 1) + ": неверный лимит или время (формат 08:00)");
                continue;
            }
            if (hourly != null) a.hourlyLimit = hourly;
            if (from != null) a.workFrom = from;
            if (to != null) a.workTo = to;
            if (daily != null) ScheduleSupport.migrateDailyLimit(a, daily);
            a.password = row.get("password");
            if (row.containsKey("proxy")) a.proxy = row.get("proxy");
            if (row.containsKey("postfix")) a.postfix = row.get("postfix");
            if (!row.getOrDefault("allow_wmi", "").isEmpty()) a.rules.allowWmi = list(row.get("allow_wmi"));
            if (!row.getOrDefault("deny_wmi", "").isEmpty()) a.rules.denyWmi = list(row.get("deny_wmi"));
            if (!row.getOrDefault("allow_brand", "").isEmpty()) a.rules.allowBrand = list(row.get("allow_brand"));
            if (!row.getOrDefault("deny_brand", "").isEmpty()) a.rules.denyBrand = list(row.get("deny_brand"));
            if (isNew) {
                profile.accounts.add(a);
                added++;
            } else {
                updated++;
            }
        }
        return new Result(added, updated, errors);
    }

    private static List<String> list(String cell) {
        return new ArrayList<>(Arrays.stream(cell.split("[|\\s]+")).filter(s -> !s.isBlank()).toList());
    }

    private static long count(String s, char c) {
        return s.chars().filter(x -> x == c).count();
    }

    private static List<String> split(String line, char delimiter) {
        List<String> out = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        boolean quoted = false;
        for (int i = 0; i < line.length(); i++) {
            char c = line.charAt(i);
            if (quoted) {
                if (c == '"' && i + 1 < line.length() && line.charAt(i + 1) == '"') {
                    cell.append('"');
                    i++;
                } else if (c == '"') {
                    quoted = false;
                } else {
                    cell.append(c);
                }
            } else if (c == '"' && cell.isEmpty()) {
                quoted = true;
            } else if (c == delimiter) {
                out.add(cell.toString());
                cell.setLength(0);
            } else {
                cell.append(c);
            }
        }
        out.add(cell.toString());
        return out;
    }
}
