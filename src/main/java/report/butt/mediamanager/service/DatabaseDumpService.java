package report.butt.mediamanager.service;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * Dumps the application database with {@code pg_dump} (custom format, restorable with {@code pg_restore}). The dump is
 * written to a temp file rather than streamed, so a failure surfaces as an exception instead of a silently truncated
 * download. Requires {@code pg_dump} on the PATH at a major version at least the server's (the Docker image installs
 * it).
 */
@Service
@NullMarked
public class DatabaseDumpService {

    private static final Duration TIMEOUT = Duration.ofMinutes(10);

    private final String jdbcUrl;
    private final String username;
    private final String password;

    public DatabaseDumpService(
            @Value("${spring.datasource.url}") String jdbcUrl,
            @Value("${spring.datasource.username}") String username,
            @Value("${spring.datasource.password}") String password) {
        this.jdbcUrl = jdbcUrl;
        this.username = username;
        this.password = password;
    }

    /** Runs {@code pg_dump} and returns the dump file; the caller must delete it. */
    public Path dump() throws IOException {
        Path dumpFile = Files.createTempFile("mediamanager-", ".dump");
        Path errorFile = Files.createTempFile("mediamanager-", ".err");
        try {
            var process = new ProcessBuilder(command())
                    .redirectOutput(dumpFile.toFile())
                    .redirectError(errorFile.toFile());
            // Passed via the environment so the password never appears in the process list.
            process.environment().put("PGPASSWORD", password);
            Process running = process.start();
            if (!running.waitFor(TIMEOUT)) {
                running.destroyForcibly();
                throw new IOException("pg_dump timed out after " + TIMEOUT);
            }
            if (running.exitValue() != 0) {
                throw new IOException("pg_dump exited with " + running.exitValue() + ": "
                        + Files.readString(errorFile, StandardCharsets.UTF_8).strip());
            }
            return dumpFile;
        } catch (IOException | RuntimeException e) {
            Files.deleteIfExists(dumpFile);
            throw e;
        } catch (InterruptedException e) {
            Files.deleteIfExists(dumpFile);
            Thread.currentThread().interrupt();
            throw new IOException("Interrupted while waiting for pg_dump", e);
        } finally {
            Files.deleteIfExists(errorFile);
        }
    }

    List<String> command() {
        return List.of(
                "pg_dump", "--format=custom", "--no-password", "--username=" + username, "--dbname=" + libpqUrl());
    }

    /** {@code jdbc:postgresql://host:port/db} → {@code postgresql://host:port/db}, a URI {@code pg_dump} accepts. */
    String libpqUrl() {
        String prefix = "jdbc:";
        if (!jdbcUrl.startsWith(prefix)) {
            throw new IllegalStateException("Unsupported datasource URL: " + jdbcUrl);
        }
        return jdbcUrl.substring(prefix.length());
    }
}
