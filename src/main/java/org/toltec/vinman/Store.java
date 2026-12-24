package org.toltec.vinman;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.UUID;

/** Хранение в data/vinman.json. Все изменения - под монитором этого объекта. */
@Component
public class Store {
    private final ObjectMapper mapper = new ObjectMapper()
            .enable(SerializationFeature.INDENT_OUTPUT)
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private final Path file;
    private final Model.Data data;

    public Store(@Value("${vinman.data-dir:data}") String dir) {
        this.file = Path.of(dir, "vinman.json");
        try {
            this.data = Files.exists(file)
                    ? mapper.readValue(file.toFile(), Model.Data.class)
                    : new Model.Data();
            for (Model.Profile p : data.profiles) {
                for (Model.Account a : p.accounts) {
                    if (a.legacyDailyLimit == null) continue;
                    ScheduleSupport.migrateDailyLimit(a, a.legacyDailyLimit);
                    a.legacyDailyLimit = null;
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось прочитать " + file.toAbsolutePath(), e);
        }
    }

    public Model.Data data() {
        return data;
    }

    public synchronized void save() {
        try {
            Files.createDirectories(file.getParent());
            Path tmp = file.resolveSibling("vinman.json.tmp");
            mapper.writeValue(tmp.toFile(), data);
            Files.move(tmp, file, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException e) {
            throw new UncheckedIOException("Не удалось сохранить " + file.toAbsolutePath(), e);
        }
    }

    public synchronized Model.Profile profile(String id) {
        return data.profiles.stream().filter(p -> p.id.equals(id)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Конфигурация не найдена"));
    }

    public static String newId() {
        return UUID.randomUUID().toString().substring(0, 12);
    }
}
