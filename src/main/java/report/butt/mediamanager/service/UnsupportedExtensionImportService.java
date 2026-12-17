package report.butt.mediamanager.service;

import com.google.errorprone.annotations.Var;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.stream.Collectors;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import report.butt.mediamanager.client.SonarrClient;
import report.butt.mediamanager.model.TvEpisodeRequest;
import report.butt.mediamanager.model.TvRequest;
import report.butt.mediamanager.model.sonarr.Episode;
import report.butt.mediamanager.model.sonarr.SonarrQueue;
import report.butt.mediamanager.model.sonarr.SonarrQueueRecord;
import report.butt.mediamanager.model.sonarr.SonarrStatusMessage;
import report.butt.mediamanager.repository.TvEpisodeRequestRepository;
import report.butt.mediamanager.repository.TvRequestRepository;

/**
 * Finds Sonarr downloads stuck at "Downloaded - Waiting to Import" because the file isn't a video Sonarr will import
 * ("Invalid video file, unsupported extension"), and removes them: deleted from the download client, release
 * blocklisted, and a replacement searched for.
 *
 * <p>Results are one per download, not per queue record. Sonarr lists a season pack once per episode, but removal acts
 * on the whole download, so deleting every record would fail on all but the first.
 */
@Service
@NullMarked
public class UnsupportedExtensionImportService {

    private static final Logger log = LoggerFactory.getLogger(UnsupportedExtensionImportService.class);

    /** Sonarr's {@code trackedDownloadState} for "Downloaded - Waiting to Import". */
    static final String WAITING_TO_IMPORT = "importPending";

    /** Prefix of Sonarr's rejection, which goes on to name the extension, e.g. {@code : '.lnk'}. */
    static final String UNSUPPORTED_EXTENSION = "invalid video file, unsupported extension";

    private final SonarrClient sonarrClient;
    private final TvRequestRepository tvRequestRepository;
    private final TvEpisodeRequestRepository tvEpisodeRequestRepository;
    private final SearchTrackingService searchTrackingService;

    public UnsupportedExtensionImportService(
            SonarrClient sonarrClient,
            TvRequestRepository tvRequestRepository,
            TvEpisodeRequestRepository tvEpisodeRequestRepository,
            SearchTrackingService searchTrackingService) {
        this.sonarrClient = sonarrClient;
        this.tvRequestRepository = tvRequestRepository;
        this.tvEpisodeRequestRepository = tvEpisodeRequestRepository;
        this.searchTrackingService = searchTrackingService;
    }

    /**
     * A stuck download. {@code queueId} is the Sonarr queue record removal is issued against; {@code sonarrEpisodeIds}
     * are the episodes it covers, for recording the replacement search.
     */
    // Internal data carrier; its list is never mutated after construction.
    @SuppressWarnings("ImmutableMemberCollection")
    public record StuckImport(
            int queueId,
            String series,
            String episodes,
            String release,
            String reason,
            List<Integer> sonarrEpisodeIds) {}

    /** How a removal went, for reporting back to the UI. */
    public record RemovalResult(int removed, int failed) {}

    /** Reads the Sonarr queue and returns the downloads waiting to import because of an unsupported extension. */
    public List<StuckImport> find() {
        SonarrQueue queue = sonarrClient.getQueue();
        List<SonarrQueueRecord> records = queue == null ? null : queue.getRecords();
        Map<String, List<SonarrQueueRecord>> byDownload = new LinkedHashMap<>();
        for (SonarrQueueRecord record : Objects.requireNonNullElse(records, List.<SonarrQueueRecord>of())) {
            if (record.getId() != null
                    && Objects.equals(record.getTrackedDownloadState(), WAITING_TO_IMPORT)
                    && unsupportedExtensionReason(record) != null) {
                // Records without a download id can't be grouped; key them by queue id so each stays its own row.
                String key = Objects.requireNonNullElse(record.getDownloadId(), "queue:" + record.getId());
                byDownload.computeIfAbsent(key, k -> new ArrayList<>()).add(record);
            }
        }
        Map<Integer, String> seriesTitles = new LinkedHashMap<>();
        List<StuckImport> result = new ArrayList<>(byDownload.size());
        for (List<SonarrQueueRecord> group : byDownload.values()) {
            SonarrQueueRecord first = group.get(0);
            List<Episode> episodes = group.stream()
                    .map(SonarrQueueRecord::getEpisode)
                    .filter(Objects::nonNull)
                    .toList();
            result.add(new StuckImport(
                    Objects.requireNonNull(first.getId()),
                    seriesTitle(first.getSeriesId(), seriesTitles),
                    episodeLabel(episodes),
                    Objects.requireNonNullElse(first.getTitle(), "—"),
                    Objects.requireNonNull(unsupportedExtensionReason(first)),
                    episodes.stream()
                            .map(Episode::getId)
                            .filter(Objects::nonNull)
                            .toList()));
        }
        log.info("Found {} Sonarr download(s) waiting to import with an unsupported extension", result.size());
        return result;
    }

    /**
     * Removes each download from the download client, blocklists its release, and lets Sonarr search for a replacement.
     * One failure doesn't stop the rest; failures are logged and counted.
     */
    public RemovalResult remove(Collection<StuckImport> imports) {
        @Var int removed = 0;
        List<Integer> searchedEpisodeIds = new ArrayList<>();
        for (StuckImport stuck : imports) {
            try {
                log.info("Removing Sonarr queue item {} ({}): {}", stuck.queueId(), stuck.release(), stuck.reason());
                sonarrClient.deleteQueueItem(stuck.queueId());
                removed++;
                searchedEpisodeIds.addAll(stuck.sonarrEpisodeIds());
            } catch (RuntimeException e) {
                log.warn("Failed to remove Sonarr queue item {} ({})", stuck.queueId(), stuck.release(), e);
            }
        }
        if (!searchedEpisodeIds.isEmpty()) {
            // Sonarr runs the replacement search itself, but it is one we asked for, so it counts in the history.
            searchTrackingService.recordEpisodeSearches(
                    tvEpisodeRequestRepository.findBySonarrEpisodeIdIn(searchedEpisodeIds).stream()
                            .map(TvEpisodeRequest::getId)
                            .filter(Objects::nonNull)
                            .toList());
        }
        return new RemovalResult(removed, imports.size() - removed);
    }

    /** The first unsupported-extension message on the record, or null if it has none. */
    static @Nullable String unsupportedExtensionReason(SonarrQueueRecord record) {
        for (SonarrStatusMessage status :
                Objects.requireNonNullElse(record.getStatusMessages(), List.<SonarrStatusMessage>of())) {
            for (String message : Objects.requireNonNullElse(status.getMessages(), List.<String>of())) {
                if (message != null && message.toLowerCase(Locale.ROOT).startsWith(UNSUPPORTED_EXTENSION)) {
                    return message;
                }
            }
        }
        return null;
    }

    /** The series' title from our own requests (the queue doesn't carry it), cached per series. */
    private String seriesTitle(@Nullable Integer sonarrSeriesId, Map<Integer, String> cache) {
        if (sonarrSeriesId == null) {
            return "—";
        }
        return cache.computeIfAbsent(sonarrSeriesId, id -> tvRequestRepository.findBySonarrSeriesId(id).stream()
                .map(TvRequest::getTitle)
                .filter(Objects::nonNull)
                .findFirst()
                .orElse("Sonarr series " + id));
    }

    /** E.g. {@code S01E01, S01E02}; {@code —} when the queue didn't include the episodes. */
    static String episodeLabel(List<Episode> episodes) {
        if (episodes.isEmpty()) {
            return "—";
        }
        return episodes.stream()
                .map(e -> "S" + number(e.getSeasonNumber()) + "E" + number(e.getEpisodeNumber()))
                .collect(Collectors.joining(", "));
    }

    private static String number(@Nullable Integer n) {
        return n == null ? "?" : String.format(Locale.ROOT, "%02d", n);
    }
}
