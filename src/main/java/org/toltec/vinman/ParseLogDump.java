package org.toltec.vinman;

import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.List;

/** Поле parse_log.dump в формате vinner: base64(serialize(массив ParseLogSubItem)). */
public final class ParseLogDump {
    private ParseLogDump() {
    }

    private static final String CLASS = "vinner2\\core\\vinner\\ParseLogSubItem";

    public record Item(String date, String level, String subject) {
        static Item of(String level, String subject) {
            return new Item(LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")),
                    level, subject);
        }
    }

    public static String encode(List<Item> items) {
        StringBuilder out = new StringBuilder("a:").append(items.size()).append(":{");
        for (int i = 0; i < items.size(); i++) {
            Item item = items.get(i);
            out.append("i:").append(i).append(";O:").append(length(CLASS)).append(":\"").append(CLASS).append("\":5:{");
            property(out, "date");
            string(out, item.date());
            property(out, "level");
            string(out, item.level());
            property(out, "subject");
            string(out, item.subject());
            property(out, "headers");
            out.append("N;");
            property(out, "body");
            string(out, "");
            out.append('}');
        }
        out.append('}');
        return Base64.getEncoder().encodeToString(out.toString().getBytes(StandardCharsets.UTF_8));
    }

    /** Имя protected-свойства PHP: \0*\0name. */
    private static void property(StringBuilder out, String name) {
        string(out, "\0*\0" + name);
    }

    /** Длина строки в serialize считается в байтах UTF-8. */
    private static void string(StringBuilder out, String value) {
        out.append("s:").append(length(value)).append(":\"").append(value).append("\";");
    }

    private static int length(String s) {
        return s.getBytes(StandardCharsets.UTF_8).length;
    }
}
