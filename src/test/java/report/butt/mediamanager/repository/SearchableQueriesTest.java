package report.butt.mediamanager.repository;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import jakarta.persistence.EntityManager;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.domain.Limit;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.transaction.annotation.Transactional;
import report.butt.mediamanager.client.PlexClient;
import report.butt.mediamanager.model.MovieRequest;
import report.butt.mediamanager.model.TvChildRequest;
import report.butt.mediamanager.model.TvEpisodeRequest;
import report.butt.mediamanager.model.TvRequest;
import report.butt.mediamanager.model.TvSeasonRequest;

/**
 * The download-queue exclusion in the auto-search queries, run against the real database: an empty queue must exclude
 * nothing (an empty {@code NOT IN} list is the easy thing to get wrong), and a queued id must drop its item.
 */
// Same bootstrap/test properties as TvHierarchyServiceTest; see there for why each is needed.
@SpringBootTest(
        properties = {
            "mediamanager.bootstrap.username=test",
            "mediamanager.bootstrap.password=test-admin-pw",
            "mediamanager.validate-required-config=false",
            "jobrunr.background-job-server.enabled=false",
            "jobrunr.dashboard.enabled=false"
        })
@Transactional
@NullMarked
class SearchableQueriesTest {

    private static final int RADARR_ID = 9_990_001;
    private static final int SONARR_EPISODE_ID = 9_990_002;

    @Autowired
    private MovieRequestRepository movieRequestRepository;

    @Autowired
    private TvRequestRepository tvRequestRepository;

    @Autowired
    private TvChildRequestRepository tvChildRequestRepository;

    @Autowired
    private TvSeasonRequestRepository tvSeasonRequestRepository;

    @Autowired
    private TvEpisodeRequestRepository tvEpisodeRequestRepository;

    @Autowired
    private EntityManager entityManager;

    // PlexClient's @PostConstruct makes live Plex calls; mocked so the context boots without Plex.
    @MockitoBean
    private PlexClient plexClient;

    @Test
    void movieQueryExcludesOnlyQueuedMovies() {
        var movie = new MovieRequest("Queued Movie", 999_001, false, 999_001, "Common.ProcessingRequest");
        movie.setRadarrRequestId(RADARR_ID);
        movieRequestRepository.save(movie);
        entityManager.flush();

        var now = Instant.now();
        assertTrue(movieRequestRepository.findSearchable(now, Set.of(), Limit.unlimited()).stream()
                .anyMatch(m -> Objects.equals(m.getRadarrRequestId(), RADARR_ID)));
        assertFalse(movieRequestRepository.findSearchable(now, Set.of(RADARR_ID), Limit.unlimited()).stream()
                .anyMatch(m -> Objects.equals(m.getRadarrRequestId(), RADARR_ID)));
    }

    @Test
    void episodeQueryExcludesOnlyQueuedEpisodes() {
        TvRequest parent =
                tvRequestRepository.save(new TvRequest("Queued Show", 999_002, false, 999_002, "Common.Approved"));
        TvChildRequest child = tvChildRequestRepository.save(
                new TvChildRequest(parent, "Queued Show", 999_002, false, 999_003, "Common.Approved"));
        TvSeasonRequest season = tvSeasonRequestRepository.save(new TvSeasonRequest(child, 999_004, 1, false));
        var episode = new TvEpisodeRequest(season, 999_005, 1);
        episode.setSonarrEpisodeId(SONARR_EPISODE_ID);
        tvEpisodeRequestRepository.save(episode);
        entityManager.flush();

        var now = Instant.now();
        assertTrue(tvEpisodeRequestRepository.findSearchable(now, Set.of(), Limit.unlimited()).stream()
                .anyMatch(e -> Objects.equals(e.getSonarrEpisodeId(), SONARR_EPISODE_ID)));
        assertFalse(
                tvEpisodeRequestRepository.findSearchable(now, Set.of(SONARR_EPISODE_ID), Limit.unlimited()).stream()
                        .anyMatch(e -> Objects.equals(e.getSonarrEpisodeId(), SONARR_EPISODE_ID)));
    }
}
