package com.safjnest.database.sql;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.safjnest.config.DatabaseSettings;
import com.safjnest.config.Settings;
import com.safjnest.observability.Observability;
import com.safjnest.observability.health.ComponentHealth.Component;
import com.safjnest.observability.health.ComponentHealth.State;
import com.safjnest.observability.metrics.MariaDbMetrics;


// TheAllHandler che gestisce connessioni e quuery a livello query e cose varie

// abstract class DBHandler che ha il nome del database a cui si deve connettere

// N classi che estendono DBHandler e implementano i metodi per le query


public class DatabaseHandler {
    private static HikariDataSource dataSource; // shared pool

    static {

        try {
            Class.forName("org.mariadb.jdbc.Driver");
        } catch (ClassNotFoundException e) {
            e.printStackTrace();
        }

        DatabaseSettings settings = Settings.get().services().getDatabase();

        HikariConfig config = new HikariConfig();
        config.setJdbcUrl("jdbc:mariadb://" + settings.getHost() + "/?autoReconnect=true");
        config.setUsername(settings.getUsername());
        config.setPassword(settings.getPassword());
        config.setAutoCommit(false);

        config.setMaximumPoolSize(500);
        config.setMinimumIdle(2);
        config.setIdleTimeout(30000);
        config.setConnectionTimeout(10000);
        config.setMaxLifetime(1800000);

        MariaDbMetrics metrics = Observability.mariaDb();
        if (metrics != null)
            metrics.bindPool(config);

        try {
            dataSource = new HikariDataSource(config);
            Observability.health().record(Component.MARIADB, State.UP);
        } catch (RuntimeException failure) {
            Observability.health().record(Component.MARIADB, State.DOWN);
            throw failure;
        }
    }

    protected static Connection getConnection(String db) throws SQLException {
        if (dataSource == null) {
            throw new IllegalStateException("Call initialize() first!");
        }
        Connection conn;
        try {
            conn = dataSource.getConnection();
            if (Observability.mariaDb() != null)
                Observability.health().confirmAvailable(Component.MARIADB);
        } catch (SQLException failure) {
            if (Observability.mariaDb() != null)
                Observability.health().record(Component.MARIADB, State.DEGRADED);
            throw failure;
        }

        // Switch to subclass database
        try (Statement stmt = conn.createStatement()) {
            stmt.execute("USE " + db);
        }
        return conn;
    }

}
