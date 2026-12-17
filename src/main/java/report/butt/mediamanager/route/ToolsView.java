package report.butt.mediamanager.route;

import com.google.errorprone.annotations.Var;
import com.vaadin.flow.component.UI;
import com.vaadin.flow.component.button.Button;
import com.vaadin.flow.component.button.ButtonVariant;
import com.vaadin.flow.component.grid.Grid;
import com.vaadin.flow.component.html.Anchor;
import com.vaadin.flow.component.html.H2;
import com.vaadin.flow.component.html.H3;
import com.vaadin.flow.component.html.Span;
import com.vaadin.flow.component.icon.VaadinIcon;
import com.vaadin.flow.component.notification.Notification;
import com.vaadin.flow.component.notification.NotificationVariant;
import com.vaadin.flow.component.orderedlayout.HorizontalLayout;
import com.vaadin.flow.component.orderedlayout.VerticalLayout;
import com.vaadin.flow.component.progressbar.ProgressBar;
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
import java.util.List;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import report.butt.mediamanager.security.SecurityUtils;
import report.butt.mediamanager.service.DatabaseDumpService;
import report.butt.mediamanager.service.UnsupportedExtensionImportService;
import report.butt.mediamanager.service.UnsupportedExtensionImportService.StuckImport;

/** Admin-only maintenance tools. Sonarr calls run off the UI thread (see CLAUDE.md), with a spinner while they do. */
@Route("tools")
@PageTitle("Tools")
@RolesAllowed("ADMIN")
@NullMarked
public class ToolsView extends VerticalLayout {

    private static final Logger log = LoggerFactory.getLogger(ToolsView.class);

    private static final DateTimeFormatter FILE_TIMESTAMP = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private final DatabaseDumpService databaseDumpService;
    private final UnsupportedExtensionImportService unsupportedExtensionImportService;
    private final ExecutorService uiTaskExecutor;
    private final @Nullable String username = SecurityUtils.currentUsername();

    private final Button findStuckImports =
            new Button("Find unsupported-extension imports", VaadinIcon.SEARCH.create());
    private final Button removeSelected = new Button("Remove selected", VaadinIcon.TRASH.create());
    private final ProgressBar stuckImportsProgress = RequestViewSupport.indeterminateBar();
    private final Span stuckImportsStatus = new Span();
    private final Grid<StuckImport> stuckImportsGrid = RequestViewSupport.compactGrid();

    public ToolsView(
            DatabaseDumpService databaseDumpService,
            UnsupportedExtensionImportService unsupportedExtensionImportService,
            ExecutorService uiTaskExecutor) {
        this.databaseDumpService = databaseDumpService;
        this.unsupportedExtensionImportService = unsupportedExtensionImportService;
        this.uiTaskExecutor = uiTaskExecutor;
        setWidthFull();

        // The handler runs on the download's own HTTP request, not the UI thread, so a slow dump doesn't block the UI;
        // the browser shows the download once pg_dump finishes and the file starts streaming.
        var download = new Anchor(this::downloadDump, "");
        download.add(new Button("Download database dump", VaadinIcon.DOWNLOAD.create()));

        add(new H2("Tools"), download, stuckImportsSection());
    }

    /**
     * Sonarr downloads stuck at "Waiting to Import" over an unsupported extension: a button to find them, and a
     * selectable table to remove them (remove from download client, blocklist and search).
     */
    private VerticalLayout stuckImportsSection() {
        stuckImportsGrid.setSelectionMode(Grid.SelectionMode.MULTI);
        stuckImportsGrid
                .addColumn(StuckImport::series)
                .setHeader("Series")
                .setAutoWidth(true)
                .setSortable(true);
        stuckImportsGrid.addColumn(StuckImport::episodes).setHeader("Episodes").setAutoWidth(true);
        stuckImportsGrid
                .addColumn(StuckImport::release)
                .setHeader("Release")
                .setFlexGrow(1)
                .setSortable(true);
        stuckImportsGrid.addColumn(StuckImport::reason).setHeader("Reason").setAutoWidth(true);
        stuckImportsGrid.setVisible(false);
        stuckImportsGrid.addSelectionListener(
                e -> removeSelected.setEnabled(!e.getAllSelectedItems().isEmpty()));

        stuckImportsProgress.setVisible(false);
        removeSelected.addThemeVariants(ButtonVariant.ERROR);
        removeSelected.setEnabled(false);
        removeSelected.setTooltipText(
                "Remove from download client, blocklist the release, and search for a replacement");
        findStuckImports.addClickListener(
                e -> findStuckImports(e.getSource().getUI().orElseThrow()));
        removeSelected.addClickListener(
                e -> removeSelected(e.getSource().getUI().orElseThrow()));

        var section = new VerticalLayout(
                new H3("Sonarr imports blocked by unsupported extension"),
                new HorizontalLayout(findStuckImports, removeSelected),
                stuckImportsProgress,
                stuckImportsStatus,
                stuckImportsGrid);
        section.setPadding(false);
        return section;
    }

    /** Reads the Sonarr queue off the UI thread and shows what it finds. */
    // Fire-and-forget: results come back via UI#access, and awaiting the future would block the UI thread.
    @SuppressWarnings("FutureReturnValueIgnored")
    private void findStuckImports(UI ui) {
        setStuckImportsBusy(true);
        RequestViewSupport.nameTransaction(log, "Find unsupported-extension imports");
        CompletableFuture.supplyAsync(unsupportedExtensionImportService::find, uiTaskExecutor)
                .whenComplete((found, throwable) -> ui.access(() -> {
                    setStuckImportsBusy(false);
                    if (throwable != null) {
                        log.warn("Failed to read the Sonarr queue", throwable);
                        showStuckImports(List.of());
                        stuckImportsStatus.setText("Couldn't read the Sonarr queue; see the server log.");
                        return;
                    }
                    showStuckImports(found);
                }));
    }

    /** Removes the selected downloads off the UI thread, then re-reads the queue so the table reflects it. */
    // Fire-and-forget: results come back via UI#access, and awaiting the future would block the UI thread.
    @SuppressWarnings("FutureReturnValueIgnored")
    private void removeSelected(UI ui) {
        Set<StuckImport> selected = Set.copyOf(stuckImportsGrid.getSelectedItems());
        if (selected.isEmpty()) {
            return;
        }
        setStuckImportsBusy(true);
        RequestViewSupport.nameTransaction(log, "Remove unsupported-extension imports");
        log.info("{} requested removal of {} Sonarr queue item(s)", username, selected.size());
        CompletableFuture.supplyAsync(() -> unsupportedExtensionImportService.remove(selected), uiTaskExecutor)
                .whenComplete((result, throwable) -> ui.access(() -> {
                    if (throwable != null) {
                        log.warn("Failed to remove Sonarr queue items", throwable);
                        Notification.show("Removal failed; see the server log.")
                                .addThemeVariants(NotificationVariant.ERROR);
                    } else if (result.failed() > 0) {
                        Notification.show("Removed " + result.removed() + "; " + result.failed()
                                        + " failed (see the server log).")
                                .addThemeVariants(NotificationVariant.WARNING);
                    } else {
                        Notification.show("Removed " + result.removed() + " download(s); Sonarr is searching for"
                                        + " replacements.")
                                .addThemeVariants(NotificationVariant.SUCCESS);
                    }
                    findStuckImports(ui);
                }));
    }

    private void showStuckImports(List<StuckImport> found) {
        stuckImportsGrid.deselectAll();
        stuckImportsGrid.setItems(found);
        stuckImportsGrid.setVisible(!found.isEmpty());
        stuckImportsStatus.setText(
                found.isEmpty()
                        ? "No Sonarr downloads are waiting to import because of an unsupported extension."
                        : found.size() + " download(s) found.");
    }

    /** Shows the spinner and disables both buttons while a Sonarr call is in flight. */
    private void setStuckImportsBusy(boolean busy) {
        stuckImportsProgress.setVisible(busy);
        findStuckImports.setEnabled(!busy);
        removeSelected.setEnabled(!busy && !stuckImportsGrid.getSelectedItems().isEmpty());
    }

    // The notification future is fire-and-forget; awaiting it from the download request would gain nothing.
    @SuppressWarnings("FutureReturnValueIgnored")
    private void downloadDump(DownloadEvent event) {
        log.info("Database dump requested by {}", username);
        @Var
        @Nullable Path dump = null;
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
            event.getUI().access(() -> Notification.show("Database dump failed; see the server log")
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
