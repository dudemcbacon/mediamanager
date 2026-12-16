package report.butt.mediamanager.route;

import com.google.errorprone.annotations.Var;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.notification.NotificationVariant;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.router.PageTitle;
import com.vaadin.flow.router.Route;
import com.vaadin.flow.server.streams.DownloadEvent;
import jakarta.annotation.security.RolesAllowed;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import report.butt.mediamanager.security.SecurityUtils;
import report.butt.mediamanager.service.DatabaseDumpService;

/** Admin-only maintenance tools. */
@Route("tools")
@PageTitle("Tools")
@RolesAllowed("ADMIN")
@NullMarked
public class ToolsView extends VerticalLayout {

    private static final Logger log = LoggerFactory.getLogger(ToolsView.class);

    private static final DateTimeFormatter FILE_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final DatabaseDumpService databaseDumpService;
    private final @Nullable String username = SecurityUtils.currentUsername();

    public ToolsView(DatabaseDumpService databaseDumpService) {
        this.databaseDumpService = databaseDumpService;
        setWidthFull();

        // The handler runs on the download's own HTTP request, not the UI thread, so a slow dump doesn't block the UI;
        // the browser shows the download once pg_dump finishes and the file starts streaming.
        var download = new Anchor(this::downloadDump, "");
        download.add(new Button("Download database dump", VaadinIcon.DOWNLOAD.create()));

        add(new H2("Tools"), download);
    }

    // The notification future is fire-and-forget; awaiting it from the download request would gain nothing.
    @SuppressWarnings("FutureReturnValueIgnored")
    private void downloadDump(DownloadEvent event) {
        log.info("Database dump requested by {}", username);
        @Var @Nullable Path dump = null;
        try {
            dump = databaseDumpService.dump();
            var timestamp = FILE_TIMESTAMP.format(LocalDateTime.now(ZoneId.systemDefault()));
            event.setFileName("mediamanager-" + timestamp + ".dump");
            event.setContentType("application/octet-stream");
            event.setContentLength(Files.size(dump));
            Files.copy(dump, event.getOutputStream());
            log.info("Database dump downloaded by {} ({} bytes)", username, Files.size(dump));
        } catch (IOException e) {
            log.error("Database dump failed", e);
            event.getResponse().setStatus(500);
            event.getUI()
                    .access(() -> Notification.show("Database dump failed; see the server log")
                            .addThemeVariants(NotificationVariant.ERROR));
        } finally {
            if (dump != null) {
                try {
                    Files.deleteIfExists(dump);
                } catch (IOException e) {
                    log.warn("Failed to delete temporary dump file {}", dump, e);
                }
            }
        }
    }
}
