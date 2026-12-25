/**
 * BSD 3-Clause License
 *
 * Copyright (c) 2025, Riccardo Balbo
 *
 * Redistribution and use in source and binary forms, with or without modification, are permitted provided that the
 * conditions in the project LICENSE file are met.
 */
package org.ngengine.nostrads.delegate.storage.sqlite;

import static java.nio.file.StandardOpenOption.*;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.sql.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Single owner of the ledger. Only completed commits are visible to callers. */
public final class Database implements AutoCloseable {

    @FunctionalInterface
    interface Operation<T> {
        T run(Connection connection) throws Exception;
    }

    @FunctionalInterface
    interface Mapper<T> {
        T map(ResultSet row) throws SQLException;
    }

    private final Path path;

    public long freeBytes() throws IOException {
        return Files.getFileStore(path.getParent()).getUsableSpace();
    }

    public String statistics() throws IOException {
        Path wal = Path.of(path + "-wal");
        return (
            "commits=" +
            commits +
            " writerQueue=" +
            writer.getQueue().size() +
            " busy=" +
            busy +
            " writerWaitUs=" +
            waitNanos.sum() /
            1000 +
            " transactionUs=" +
            transactionNanos.sum() /
            1000 +
            " dbBytes=" +
            Files.size(path) +
            " walBytes=" +
            (Files.exists(wal) ? Files.size(wal) : 0) +
            " freeBytes=" +
            freeBytes()
        );
    }

    private final ThreadPoolExecutor writer = new ThreadPoolExecutor(
        1,
        1,
        0,
        TimeUnit.SECONDS,
        new ArrayBlockingQueue<>(2048),
        Thread.ofPlatform().name("ledger-writer").factory()
    );
    private final BlockingQueue<Connection> readers = new ArrayBlockingQueue<>(3);
    private Connection connection;
    private FileChannel channel;
    private FileLock lock;
    private volatile boolean closed;
    final LongAdder commits = new LongAdder(), waitNanos = new LongAdder(), transactionNanos = new LongAdder(), busy =
        new LongAdder();

    public Database(Path file, String owner) throws Exception {
        path = file.toAbsolutePath().normalize();
        Path parent = path.getParent();
        Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")));
        try {
            channel = FileChannel.open(parent.resolve(".nostrads.lock"), CREATE, WRITE, LinkOption.NOFOLLOW_LINKS);
            lock = channel.tryLock();
            if (lock == null) throw new IOException("Delegate volume is in use");
            boolean fresh = Files.notExists(path, LinkOption.NOFOLLOW_LINKS);
            if (
                !fresh && (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) || Files.size(path) == 0)
            ) throw new IOException("Invalid ledger file");
            if (fresh) {
                for (String suffix : List.of("-wal", "-shm", "-journal")) if (
                    Files.exists(Path.of(path + suffix))
                ) throw new IOException("Missing ledger with sidecar files");
                Files.createFile(path, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
            }
            connection = open(false);
            write(c -> {
                long schema = number(c, "PRAGMA user_version");
                if (fresh) {
                    migrate(c, "001");
                    update(c, "INSERT INTO instance(id,pubkey) VALUES(1,?)", owner);
                    update(c, "PRAGMA user_version=1");
                } else if (
                    (schema < 1 || schema > 3) || !owner.equals(string(c, "SELECT pubkey FROM instance WHERE id=1"))
                ) throw new IllegalStateException("Ledger schema or delegate identity mismatch");
                if (schema < 2) {
                    migrate(c, "002");
                    update(c, "PRAGMA user_version=2");
                }
                if (schema < 3) {
                    migrate(c, "003");
                    update(c, "PRAGMA user_version=3");
                }
                return null;
            });
            for (int i = 0; i < 3; i++) readers.add(open(true));
        } catch (Exception e) {
            close();
            throw e;
        }
    }

    private static void migrate(Connection c, String version) throws Exception {
        try (
            java.io.InputStream stream = Objects.requireNonNull(
                Database.class.getResourceAsStream("/sqlite/" + version + ".sql")
            )
        ) {
            String sql = new String(stream.readAllBytes(), StandardCharsets.UTF_8);
            for (String statement : sql.split(";")) if (!statement.isBlank()) update(c, statement);
        }
    }

    private Connection open(boolean reader) throws Exception {
        Connection c = DriverManager.getConnection("jdbc:sqlite:" + path);
        try (Statement st = c.createStatement()) {
            st.execute("PRAGMA busy_timeout=5000");
            if (!"wal".equalsIgnoreCase(string(c, "PRAGMA journal_mode=WAL"))) throw new SQLException("WAL required");
            st.execute("PRAGMA foreign_keys=ON");
            st.execute("PRAGMA synchronous=FULL");
            if (reader) st.execute("PRAGMA query_only=ON");
            return c;
        } catch (Exception e) {
            c.close();
            throw e;
        }
    }

    static PreparedStatement prepare(Connection c, String sql, Object... args) throws SQLException {
        PreparedStatement st = c.prepareStatement(sql);
        try {
            for (int i = 0; i < args.length; i++) st.setObject(i + 1, args[i]);
            return st;
        } catch (SQLException e) {
            st.close();
            throw e;
        }
    }

    static int update(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement st = prepare(c, sql, args)) {
            return st.executeUpdate();
        }
    }

    static <T> List<T> rows(Connection c, String sql, Mapper<T> mapper, Object... args) throws SQLException {
        try (PreparedStatement st = prepare(c, sql, args); ResultSet rs = st.executeQuery()) {
            List<T> out = new ArrayList<>();
            while (rs.next()) out.add(mapper.map(rs));
            return out;
        }
    }

    static String string(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement st = prepare(c, sql, args); ResultSet rs = st.executeQuery()) {
            return rs.next() ? rs.getString(1) : null;
        }
    }

    static long number(Connection c, String sql, Object... args) throws SQLException {
        try (PreparedStatement st = prepare(c, sql, args); ResultSet rs = st.executeQuery()) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    <T> T read(Operation<T> op) throws Exception {
        if (closed) throw new IllegalStateException("Ledger closed");
        Connection c = readers.poll(5, TimeUnit.SECONDS);
        if (c == null) throw new SQLException("No available ledger reader");
        try {
            return op.run(c);
        } finally {
            readers.add(c);
        }
    }

    <T> T write(Operation<T> op) throws Exception {
        if (closed) throw new IllegalStateException("Ledger closed");
        long submitted = System.nanoTime();
        Future<T> work = writer.submit(() -> {
            long start = System.nanoTime();
            waitNanos.add(start - submitted);
            try (Statement transaction = connection.createStatement()) {
                transaction.execute("BEGIN IMMEDIATE");
                try {
                    T value = op.run(connection);
                    transaction.execute("COMMIT");
                    commits.increment();
                    return value;
                } catch (Throwable failure) {
                    try {
                        transaction.execute("ROLLBACK");
                    } catch (SQLException rollback) {
                        failure.addSuppressed(rollback);
                    }
                    throw failure;
                }
            } catch (SQLException e) {
                if (e.getErrorCode() == 5) busy.increment();
                throw e;
            } finally {
                transactionNanos.add(System.nanoTime() - start);
            }
        });
        // Interrupting a waiter must not turn a committed operation into an apparent failure.
        boolean interrupted = false;
        try {
            for (;;) try {
                return work.get();
            } catch (InterruptedException e) {
                interrupted = true;
            } catch (ExecutionException e) {
                if (e.getCause() instanceof Exception ex) throw ex;
                throw e;
            }
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    public void verify() throws Exception {
        read(c -> {
            if (
                !"ok".equals(string(c, "PRAGMA integrity_check")) || string(c, "PRAGMA foreign_key_check") != null
            ) throw new SQLException("Ledger integrity check failed");
            return null;
        });
    }

    /** Close all SQLite handles before renaming, keeping the exclusive volume lock through activation. */
    void activate(Path target) throws Exception {
        verify();
        for (Connection reader : readers) reader.close();
        readers.clear();
        try (
            Statement statement = connection.createStatement();
            ResultSet result = statement.executeQuery("PRAGMA wal_checkpoint(TRUNCATE)")
        ) {
            if (!result.next() || result.getInt(1) != 0) throw new SQLException("Incomplete checkpoint");
        }
        connection.close();
        connection = null;
        if (!Files.notExists(target, LinkOption.NOFOLLOW_LINKS)) throw new IOException("Target already exists");
        Files.move(path, target, StandardCopyOption.ATOMIC_MOVE);
    }

    public void close() throws Exception {
        if (closed) return;
        closed = true;
        writer.shutdown();
        if (!writer.awaitTermination(25, TimeUnit.SECONDS)) throw new SQLException("Ledger writer still active");
        try {
            if (connection != null) {
                try (Connection owner = connection) {
                    for (int i = 0; i < 3; i++) {
                        Connection c = readers.poll();
                        if (c != null) c.close();
                    }
                }
            }
        } finally {
            if (lock != null) lock.release();
            if (channel != null) channel.close();
        }
    }

    public static void verifyRuntime(Path directory) throws Exception {
        Path dir = Files.createTempDirectory(directory, "runtime-");
        Path file = dir.resolve("probe.db");
        try {
            try (Database db = new Database(file, "runtime")) {
                if (!"3.55.0".equals(db.read(c -> string(c, "SELECT sqlite_version()")))) throw new SQLException(
                    "SQLite 3.55.0 required"
                );
                db.write(c -> update(c, "UPDATE instance SET generation=1"));
                try {
                    db.write(c -> {
                        update(c, "UPDATE instance SET generation=2");
                        throw new IOException("rollback");
                    });
                } catch (IOException expected) {}
            }
            try (Database db = new Database(file, "runtime")) {
                db.verify();
                if (db.read(c -> number(c, "SELECT generation FROM instance")) != 1L) throw new SQLException(
                    "Commit or rollback failed"
                );
            }
        } finally {
            try (DirectoryStream<Path> paths = Files.newDirectoryStream(dir)) {
                for (Path child : paths) Files.delete(child);
            }
            Files.delete(dir);
        }
    }
}
