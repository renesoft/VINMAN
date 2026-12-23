package org.toltec.vinman;

import java.time.Duration;
import java.time.LocalTime;
import java.time.ZonedDateTime;

/** Рабочее окно аккаунта и расчёт темпа: лимит равномерно растягивается на окно. */
public final class ScheduleSupport {
    private ScheduleSupport() {
    }

    public static boolean isWorkingTime(Model.Account a, ZonedDateTime now) {
        if (!a.workDays.contains(now.getDayOfWeek().getValue())) return false;
        LocalTime from = LocalTime.parse(a.workFrom);
        LocalTime to = LocalTime.parse(a.workTo);
        LocalTime t = now.toLocalTime();
        if (from.equals(to)) return true; // круглосуточно
        if (from.isBefore(to)) return !t.isBefore(from) && t.isBefore(to);
        return !t.isBefore(from) || t.isBefore(to); // окно через полночь
    }

    public static long windowSeconds(Model.Account a) {
        long s = Duration.between(LocalTime.parse(a.workFrom), LocalTime.parse(a.workTo)).getSeconds();
        return s <= 0 ? s + 86400 : s;
    }

    public static long intervalSeconds(Model.Account a) {
        return a.dailyLimit <= 0 ? 0 : windowSeconds(a) / a.dailyLimit;
    }
}
