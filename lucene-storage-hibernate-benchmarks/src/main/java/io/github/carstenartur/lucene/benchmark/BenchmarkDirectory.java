package io.github.carstenartur.lucene.benchmark;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Objects;
import java.util.UUID;

import org.apache.lucene.store.ByteBuffersDirectory;
import org.apache.lucene.store.Directory;
import org.apache.lucene.store.MMapDirectory;
import org.apache.lucene.store.NIOFSDirectory;
import org.hibernate.SessionFactory;
import org.hibernate.cfg.AvailableSettings;
import org.hibernate.cfg.Configuration;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;

import io.github.carstenartur.lucene.hibernate.HibernateDirectory;

/** Owns one isolated location for the lifetime of a JMH trial. */
record BenchmarkDirectory(Directory directory, Path path, HikariDataSource pool, SessionFactory factory)
        implements AutoCloseable {

    static BenchmarkDirectory open(String backend, int blockSize, long cacheBytes) throws IOException {
        return switch (backend) {
            case "H2", "POSTGRES", "MSSQL" -> database(backend, blockSize, cacheBytes);
            case "MMAP", "NIO" -> filesystem(backend);
            case "HEAP" -> new BenchmarkDirectory(new ByteBuffersDirectory(), null, null, null);
            default -> throw new IllegalArgumentException("Unknown backend " + backend);
        };
    }

    private static BenchmarkDirectory filesystem(String backend) throws IOException {
        Path path = Files.createTempDirectory("lucene-jmh-");
        try {
            Directory directory = backend.equals("MMAP") ? new MMapDirectory(path) : new NIOFSDirectory(path);
            return new BenchmarkDirectory(directory, path, null, null);
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(path);
            throw e;
        }
    }

    private static BenchmarkDirectory database(String backend, int blockSize, long cacheBytes) throws IOException {
        TrialEvidence.storageJar();
        String namespace = "jmh_" + UUID.randomUUID().toString().replace("-", "");
        HikariConfig config = new HikariConfig();
        config.setMinimumIdle(1);
        config.setMaximumPoolSize(8);
        if (backend.equals("H2")) {
            config.setJdbcUrl("jdbc:h2:mem:" + namespace);
            config.setUsername("sa");
        } else {
            String prefix = backend.equals("MSSQL") ? "LUCENE_MSSQL_" : "LUCENE_PG_";
            config.setJdbcUrl(required(prefix + "URL"));
            config.setUsername(required(prefix + "USER"));
            config.setPassword(required(prefix + "PASSWORD"));
        }
        Configuration orm = new Configuration();
        HibernateDirectory.mappedClasses().forEach(orm::addAnnotatedClass);
        orm.setProperty(AvailableSettings.HBM2DDL_AUTO, backend.equals("H2") ? "create-drop" : "update");
        orm.setProperty(AvailableSettings.STATEMENT_BATCH_SIZE, 32);
        if (backend.equals("POSTGRES")) {
            PostgresReadMeter.configure(config, orm);
        }
        HikariDataSource pool = new HikariDataSource(config);
        try {
            if (!backend.equals("H2")) {
                TrialEvidence.latency(pool);
            }
            // The native Configuration bootstrap looks up the connection provider by this key.
            orm.getProperties().put("hibernate.connection.datasource", pool);
            SessionFactory factory = orm.buildSessionFactory();
            try {
                return new BenchmarkDirectory(new HibernateDirectory(factory, namespace, blockSize, cacheBytes),
                        null, pool, factory);
            } catch (IOException | RuntimeException e) {
                factory.close();
                throw e;
            }
        } catch (IOException | RuntimeException e) {
            pool.close();
            throw e;
        }
    }

    private static String required(String key) {
        return Objects.requireNonNull(System.getenv(key), "Set " + key + " for a disposable database");
    }

    @Override
    public void close() throws IOException {
        try (pool; factory; directory) {
            for (String file : directory.listAll()) {
                directory.deleteFile(file);
            }
        }
        if (path != null) {
            // FSDirectory retains the native writer lock file after release.
            Files.deleteIfExists(path.resolve("write.lock"));
            Files.deleteIfExists(path);
        }
    }
}
