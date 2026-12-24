package org.toltec.vinman;

import org.springframework.stereotype.Service;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/** Подключения к PostgreSQL. Чтение: read-only + rollback. Запись - только в DbWriter. */
@Service
public class DbService {

    public Connection open(Model.Db db) throws SQLException {
        Connection c = connect(db, new Properties());
        c.setReadOnly(true);
        return c;
    }

    /** Только для DbWriter. Строковые параметры без типа - как литералы в запросах vinner. */
    Connection openForWrite(Model.Db db) throws SQLException {
        Properties p = new Properties();
        p.setProperty("stringtype", "unspecified");
        return connect(db, p);
    }

    static String identity(Model.Db db) {
        return db.host + ":" + db.port + "/" + db.database;
    }

    private Connection connect(Model.Db db, Properties p) throws SQLException {
        p.setProperty("user", db.user);
        p.setProperty("password", db.password);
        p.setProperty("connectTimeout", "5");
        p.setProperty("socketTimeout", "60");
        String name = java.net.URLEncoder.encode(db.database, java.nio.charset.StandardCharsets.UTF_8)
                .replace("+", "%20");
        Connection c = DriverManager.getConnection("jdbc:postgresql://" + db.host + ":" + db.port + "/" + name, p);
        c.setAutoCommit(false);
        return c;
    }

    /** Первая строка результата или null. */
    public Map<String, Object> first(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            if (!rs.next()) return null;
            ResultSetMetaData md = rs.getMetaData();
            Map<String, Object> row = new LinkedHashMap<>();
            for (int i = 1; i <= md.getColumnCount(); i++) {
                Object v = rs.getObject(i);
                row.put(md.getColumnLabel(i), v instanceof Number || v == null ? v : v.toString());
            }
            return row;
        } finally {
            c.rollback();
        }
    }

    /** Все строки результата. */
    public List<Map<String, Object>> all(Connection c, String sql) throws SQLException {
        try (Statement s = c.createStatement(); ResultSet rs = s.executeQuery(sql)) {
            ResultSetMetaData md = rs.getMetaData();
            List<Map<String, Object>> rows = new ArrayList<>();
            while (rs.next()) {
                Map<String, Object> row = new LinkedHashMap<>();
                for (int i = 1; i <= md.getColumnCount(); i++) {
                    Object v = rs.getObject(i);
                    row.put(md.getColumnLabel(i), v instanceof Number || v == null ? v : v.toString());
                }
                rows.add(row);
            }
            return rows;
        } finally {
            c.rollback();
        }
    }

    public String test(Model.Db db) throws SQLException {
        try (Connection c = open(db)) {
            Map<String, Object> row = first(c, "select count(*) as n from vin_queue");
            return "Подключение успешно. Записей в vin_queue: " + (row == null ? 0 : row.get("n"));
        }
    }
}
