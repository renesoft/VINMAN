package org.toltec.vinman;

public final class Sql {
    private Sql() {
    }

    public static String quote(String s) {
        return "'" + (s == null ? "" : s.replace("\u0000", "").replace("'", "''")) + "'";
    }
}
