package report.butt.mediamanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;

@NullMarked
class DatabaseDumpServiceTest {

    private final DatabaseDumpService service =
            new DatabaseDumpService("jdbc:postgresql://db:5432/mediamanager", "mm", "secret");

    @Test
    void stripsJdbcPrefixForPgDump() {
        assertEquals("postgresql://db:5432/mediamanager", service.libpqUrl());
    }

    @Test
    void buildsCustomFormatCommandWithoutThePassword() {
        List<String> command = service.command();

        assertEquals(
                List.of(
                        "pg_dump",
                        "--format=custom",
                        "--no-password",
                        "--username=mm",
                        "--dbname=postgresql://db:5432/mediamanager"),
                command);
        assertFalse(command.stream().anyMatch(arg -> arg.contains("secret")));
    }

    @Test
    void rejectsNonJdbcUrl() {
        var bad = new DatabaseDumpService("postgresql://db/mediamanager", "mm", "secret");

        assertThrows(IllegalStateException.class, bad::libpqUrl);
    }
}
