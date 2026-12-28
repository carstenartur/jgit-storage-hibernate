/*
 * Copyright (C) 2026, Carsten Hammer and contributors.
 * SPDX-License-Identifier: BSD-3-Clause
 */
package io.github.carstenartur.lucene.benchmark;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.util.concurrent.atomic.AtomicLong;

import javax.net.SocketFactory;

import org.hibernate.cfg.Configuration;
import org.hibernate.resource.jdbc.spi.StatementInspector;

import com.zaxxer.hikari.HikariConfig;

/**
 * Optional benchmark-only pgjdbc socket factory. One fork owns one pool. Count incoming
 * wire bytes (including protocol overhead) separately from Hibernate SQL statements.
 */
public final class PostgresReadMeter extends SocketFactory {
    static final boolean ENABLED = Boolean.parseBoolean(System.getenv("LUCENE_TRACE_POSTGRES"));
    private static final AtomicLong BYTES = new AtomicLong();
    private static final AtomicLong STATEMENTS = new AtomicLong();

    static void configure(HikariConfig pool, Configuration orm) {
        if (ENABLED) {
            pool.addDataSourceProperty("socketFactory", PostgresReadMeter.class.getName());
            orm.getProperties().put("hibernate.session_factory.statement_inspector",
                    (StatementInspector) sql -> {
                        STATEMENTS.incrementAndGet();
                        return sql;
                    });
        }
    }

    static void reset() {
        STATEMENTS.set(0);
        BYTES.set(0);
    }

    static void report(String phase) {
        System.out.printf("LUCENE_IO phase=%s statements=%d receivedBytes=%d%n",
                phase, STATEMENTS.get(), BYTES.get());
    }

    private static final class MeteredSocket extends Socket {
        @Override
        public InputStream getInputStream() throws IOException {
            return new FilterInputStream(super.getInputStream()) {
                @Override
                public int read() throws IOException {
                    int value = in.read();
                    if (value >= 0) {
                        BYTES.incrementAndGet();
                    }
                    return value;
                }

                @Override
                public int read(byte[] buffer, int offset, int length) throws IOException {
                    int count = in.read(buffer, offset, length);
                    if (count > 0) {
                        BYTES.addAndGet(count);
                    }
                    return count;
                }
            };
        }
    }

    @Override
    public Socket createSocket() {
        return new MeteredSocket();
    }

    // pgjdbc currently requests an unconnected socket. Cover the connected overloads too.
    private Socket connect(InetSocketAddress remote, InetSocketAddress local)
            throws IOException {
        Socket socket = createSocket();
        try {
            if (local != null) {
                socket.bind(local);
            }
            socket.connect(remote);
            return socket;
        } catch (IOException | RuntimeException e) {
            try {
                socket.close();
            } catch (IOException cleanup) {
                e.addSuppressed(cleanup);
            }
            throw e;
        }
    }

    @Override
    public Socket createSocket(String host, int port) throws IOException {
        return connect(new InetSocketAddress(host, port), null);
    }

    @Override
    public Socket createSocket(InetAddress host, int port) throws IOException {
        return connect(new InetSocketAddress(host, port), null);
    }

    @Override
    public Socket createSocket(String host, int port, InetAddress local, int localPort) throws IOException {
        return connect(new InetSocketAddress(host, port), new InetSocketAddress(local, localPort));
    }

    @Override
    public Socket createSocket(InetAddress host, int port, InetAddress local, int localPort) throws IOException {
        return connect(new InetSocketAddress(host, port), new InetSocketAddress(local, localPort));
    }
}
