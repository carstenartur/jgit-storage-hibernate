package io.github.carstenartur.lucene.hibernate;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.io.PrintWriter;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.SQLException;
import java.sql.SQLFeatureNotSupportedException;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.logging.Logger;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.hibernate.SessionFactory;
import org.hibernate.cfg.AvailableSettings;
import org.hibernate.cfg.Configuration;

/** Counts application connection requests. Bound physical connections on external databases. */
final class TestDatabase implements DataSource, AutoCloseable {

    private final String label;
    private final String url;
    private final String user;
    private final String password;
    private final HikariDataSource pool;
    private final AtomicInteger connections = new AtomicInteger();
    private final AtomicBoolean failOnce = new AtomicBoolean();

    private TestDatabase(String label, String url, String user, String password) {
        this.label = label;
        this.url = url;
        this.user = user;
        this.password = password;
        if ("external".equals(label)) {
            HikariConfig config = new HikariConfig();
            config.setJdbcUrl(url);
            config.setUsername(user);
            config.setPassword(password);
            config.setMinimumIdle(1);
            config.setMaximumPoolSize(6);
            pool = new HikariDataSource(config);
        } else {
            pool = null;
        }
    }

    @Override
    public void close() {
        // JUnit closes AutoCloseable arguments after each parameterized invocation.
        if (pool != null) {
            pool.close();
        }
    }

    static TestDatabase h2() {
        return new TestDatabase("H2", "jdbc:h2:mem:" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1", "sa", "");
    }

    static Stream<TestDatabase> databases() {
        String url = System.getenv("LUCENE_JDBC_URL");
        boolean externalOnly = Boolean.getBoolean("lucene.test.externalOnly");
        Stream<TestDatabase> local = externalOnly ? Stream.empty() : Stream.of(
                h2(),
                new TestDatabase("HSQLDB", "jdbc:hsqldb:mem:lucene", "SA", ""));
        if (url == null || url.isBlank()) {
            if (externalOnly) {
                throw new IllegalStateException("Set LUCENE_JDBC_URL for the external database tests");
            }
            return local;
        }
        return Stream.concat(local, Stream.of(new TestDatabase("external", url,
                Objects.requireNonNull(System.getenv("LUCENE_JDBC_USER"), "LUCENE_JDBC_USER"),
                Objects.requireNonNullElse(System.getenv("LUCENE_JDBC_PASSWORD"), ""))));
    }

    /** The optional external URL must point to a dedicated, disposable test database. */
    SessionFactory openFactory() {
        return openFactory("create-drop", true);
    }

    SessionFactory openReplica() {
        return openFactory("none", true);
    }

    SessionFactory openUnmappedFactory() {
        return openFactory("none", false);
    }

    @SuppressWarnings("deprecation") // Native Hibernate bootstrap uses the ConnectionProvider setting.
    private SessionFactory openFactory(String ddl, boolean registerMappings) {
        Configuration configuration = new Configuration();
        configuration.getProperties().put(AvailableSettings.DATASOURCE, this);
        configuration.setProperty(AvailableSettings.HBM2DDL_AUTO, ddl);
        if (registerMappings) {
            HibernateDirectory.mappedClasses().forEach(configuration::addAnnotatedClass);
        }
        return configuration.buildSessionFactory();
    }

    void failNextConnection() {
        failOnce.set(true);
    }

    int connections() {
        return connections.get();
    }

    @Override
    public String toString() {
        return label;
    }

    @Override
    public Connection getConnection() throws SQLException {
        return getConnection(user, password);
    }

    @Override
    public Connection getConnection(String username, String secret) throws SQLException {
        if (failOnce.compareAndSet(true, false)) {
            throw new java.sql.SQLTransientConnectionException("Injected test connection failure", "08001");
        }
        connections.incrementAndGet();
        if (pool != null && user.equals(username) && password.equals(secret)) {
            return pool.getConnection();
        }
        return DriverManager.getConnection(url, username, secret);
    }

    @Override
    public <T> T unwrap(Class<T> type) throws SQLException {
        if (type.isInstance(this)) {
            return type.cast(this);
        }
        throw new SQLException("Not a wrapper for " + type.getName());
    }

    @Override
    public boolean isWrapperFor(Class<?> type) {
        return type.isInstance(this);
    }

    @Override
    public PrintWriter getLogWriter() {
        return null;
    }

    @Override
    public void setLogWriter(PrintWriter writer) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public void setLoginTimeout(int seconds) throws SQLException {
        throw new SQLFeatureNotSupportedException();
    }

    @Override
    public int getLoginTimeout() {
        return 0;
    }

    @Override
    public Logger getParentLogger() throws SQLFeatureNotSupportedException {
        throw new SQLFeatureNotSupportedException();
    }
}
