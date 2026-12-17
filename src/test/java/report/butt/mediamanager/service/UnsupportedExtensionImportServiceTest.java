package report.butt.mediamanager.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.junit.jupiter.api.Test;
import report.butt.mediamanager.client.SonarrClient;
import report.butt.mediamanager.model.TvRequest;
import report.butt.mediamanager.model.sonarr.Episode;
import report.butt.mediamanager.model.sonarr.SonarrQueue;
import report.butt.mediamanager.model.sonarr.SonarrQueueRecord;
import report.butt.mediamanager.model.sonarr.SonarrStatusMessage;
import report.butt.mediamanager.repository.TvEpisodeRequestRepository;
import report.butt.mediamanager.repository.TvRequestRepository;
import report.butt.mediamanager.service.UnsupportedExtensionImportService.StuckImport;

@NullMarked
class UnsupportedExtensionImportServiceTest {

    private static final String UNSUPPORTED = "Invalid video file, unsupported extension: '.lnk'";

    private final SonarrClient sonarrClient = mock(SonarrClient.class);
    private final TvRequestRepository tvRequestRepository = mock(TvRequestRepository.class);
    private final TvEpisodeRequestRepository tvEpisodeRequestRepository = mock(TvEpisodeRequestRepository.class);
    private final SearchTrackingService searchTrackingService = mock(SearchTrackingService.class);

    private final UnsupportedExtensionImportService service = new UnsupportedExtensionImportService(
            sonarrClient, tvRequestRepository, tvEpisodeRequestRepository, searchTrackingService);

    private static SonarrQueueRecord record(
            int queueId, @Nullable String downloadId, String state, String message, int episodeId, int episodeNumber) {
        var status = new SonarrStatusMessage();
        status.setTitle("file.lnk");
        status.setMessages(List.of(message));
        var episode = new Episode();
        episode.setId(episodeId);
        episode.setSeasonNumber(1);
        episode.setEpisodeNumber(episodeNumber);
        var record = new SonarrQueueRecord();
        record.setId(queueId);
        record.setSeriesId(42);
        record.setDownloadId(downloadId);
        record.setTrackedDownloadState(state);
        record.setTitle("Show.S01.1080p");
        record.setStatusMessages(List.of(status));
        record.setEpisode(episode);
        return record;
    }

    private void queue(SonarrQueueRecord... records) {
        var queue = new SonarrQueue();
        queue.setRecords(List.of(records));
        when(sonarrClient.getQueue()).thenReturn(queue);
        when(tvRequestRepository.findBySonarrSeriesId(42))
                .thenReturn(List.of(new TvRequest("The Show", 1, false, 1, "Common.Approved")));
    }

    @Test
    void findsOnlyWaitingToImportItemsRejectedForUnsupportedExtension() {
        queue(
                record(1, "a", "importPending", UNSUPPORTED, 100, 1),
                // Right reason, wrong state: "Unable to Import Automatically" is not "Waiting to Import".
                record(2, "b", "importBlocked", UNSUPPORTED, 101, 2),
                // Right state, different reason.
                record(3, "c", "importPending", "Not an upgrade for existing episode file(s)", 102, 3));

        List<StuckImport> found = service.find();

        assertEquals(1, found.size());
        assertEquals(
                new StuckImport(1, "The Show", "S01E01", "Show.S01.1080p", UNSUPPORTED, List.of(100)), found.get(0));
    }

    @Test
    void reportsASeasonPackOnceWithAllItsEpisodes() {
        queue(
                record(1, "pack", "importPending", UNSUPPORTED, 100, 1),
                record(2, "pack", "importPending", UNSUPPORTED, 101, 2));

        List<StuckImport> found = service.find();

        assertEquals(1, found.size());
        assertEquals(1, found.get(0).queueId());
        assertEquals("S01E01, S01E02", found.get(0).episodes());
        assertEquals(List.of(100, 101), found.get(0).sonarrEpisodeIds());
    }

    @Test
    void matchesTheReasonRegardlessOfCase() {
        queue(record(1, "a", "importPending", "invalid video file, UNSUPPORTED extension: '.exe'", 100, 1));

        assertEquals(1, service.find().size());
    }

    @Test
    void findsNothingWhenTheQueueIsEmpty() {
        assertEquals(List.of(), service.find());
    }

    @Test
    void keepsRemovingAfterAFailureAndCountsBoth() {
        var ok = new StuckImport(1, "The Show", "S01E01", "r1", UNSUPPORTED, List.of(100));
        var bad = new StuckImport(2, "The Show", "S01E02", "r2", UNSUPPORTED, List.of(101));
        doThrow(new RuntimeException("404")).when(sonarrClient).deleteQueueItem(2);

        var result = service.remove(List.of(bad, ok));

        verify(sonarrClient).deleteQueueItem(1);
        assertEquals(new UnsupportedExtensionImportService.RemovalResult(1, 1), result);
        // Only the episodes actually removed get a recorded search.
        verify(tvEpisodeRequestRepository).findBySonarrEpisodeIdIn(List.of(100));
    }

    @Test
    void recordsNoSearchWhenNothingWasRemoved() {
        doThrow(new RuntimeException("down")).when(sonarrClient).deleteQueueItem(1);

        service.remove(List.of(new StuckImport(1, "s", "e", "r", UNSUPPORTED, List.of(100))));

        verify(searchTrackingService, never()).recordEpisodeSearches(anyCollection());
    }
}
