package com.safjnest.database.sql;

import java.sql.Connection;
import java.sql.SQLException;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.metrics.micrometer.MicrometerMetricsTrackerFactory;
import com.safjnest.observability.Observability;
import com.safjnest.config.DatabaseSettings;
import com.safjnest.config.Settings;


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

        if (Observability.enabled()) {
            config.setMetricsTrackerFactory(new MicrometerMetricsTrackerFactory(Observability.registry()));
        }
        dataSource = new HikariDataSource(config);
    }

    protected static Connection getConnection(String db) throws SQLException {
        if (dataSource == null) {
            throw new IllegalStateException("Call initialize() first!");
        }
        if (db == null || db.isBlank())
            throw new SQLException("Database catalog is required");

        Connection conn = dataSource.getConnection();
        try {
            conn.setCatalog(db);
            return conn;
        } catch (SQLException failure) {
            try {
                conn.close();
            } catch (SQLException closeFailure) {
                failure.addSuppressed(closeFailure);
            }
            throw failure;
        }
    }

}
