package org.toltec.vinman;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * Правила WMI/BRAND. Запрет сильнее разрешения. Пустой список разрешённых = разрешено всё.
 * Если заполнены и WMI, и BRAND - должны пройти оба.
 * WMI: префикс VIN (1-3 символа), ? - любой символ, % - любая последовательность.
 */
public final class RuleMatcher {
    private RuleMatcher() {
    }

    public static boolean matches(Model.Rules r, String vin, String brand) {
        String v = vin.toUpperCase(Locale.ROOT);
        String wmi = v.substring(0, Math.min(3, v.length()));
        String b = brand == null ? "" : brand.trim();
        if (r.denyWmi.stream().anyMatch(p -> wmiMatches(p, wmi))) return false;
        if (r.denyBrand.stream().anyMatch(x -> x.equalsIgnoreCase(b))) return false;
        if (!r.allowWmi.isEmpty() && r.allowWmi.stream().noneMatch(p -> wmiMatches(p, wmi))) return false;
        return r.allowBrand.isEmpty() || r.allowBrand.stream().anyMatch(x -> x.equalsIgnoreCase(b));
    }

    private static boolean wmiMatches(String pattern, String wmi) {
        StringBuilder re = new StringBuilder();
        for (char c : pattern.toUpperCase(Locale.ROOT).toCharArray()) {
            if (c == '?') re.append('.');
            else if (c == '%') re.append(".*");
            else re.append(Pattern.quote(String.valueOf(c)));
        }
        return wmi.matches(re + ".*");
    }

    /** SQL-условие для vin_queue (аналог Criteria::build в vinner). null - ограничений нет. */
    public static String toSql(Model.Rules r) {
        List<String> parts = new ArrayList<>();
        if (!r.allowWmi.isEmpty()) parts.add("(" + wmiSql(r.allowWmi) + ")");
        if (!r.denyWmi.isEmpty()) parts.add("not (" + wmiSql(r.denyWmi) + ")");
        if (!r.allowBrand.isEmpty()) parts.add("lower(trim(coalesce(brand, ''))) in (" + brandList(r.allowBrand) + ")");
        if (!r.denyBrand.isEmpty()) parts.add("lower(trim(coalesce(brand, ''))) not in (" + brandList(r.denyBrand) + ")");
        return parts.isEmpty() ? null : String.join(" and ", parts);
    }

    private static String wmiSql(List<String> patterns) {
        return String.join(" or ", patterns.stream()
                .map(p -> "upper(substr(vin, 1, 3)) like " + Sql.quote(p.toUpperCase(Locale.ROOT).replace('?', '_') + "%"))
                .toList());
    }

    private static String brandList(List<String> brands) {
        return String.join(", ", brands.stream().map(x -> Sql.quote(x.toLowerCase(Locale.ROOT))).toList());
    }
}
