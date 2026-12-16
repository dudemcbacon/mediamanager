package report.butt.mediamanager.service;

import com.google.errorprone.annotations.Var;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import report.butt.mediamanager.client.OmbiClient;
import report.butt.mediamanager.model.MovieRequest;
import report.butt.mediamanager.model.TvChildRequest;
import report.butt.mediamanager.model.TvRequest;
import report.butt.mediamanager.model.Validation;
import report.butt.mediamanager.repository.MovieRequestRepository;
import report.butt.mediamanager.repository.TvChildRequestRepository;
import report.butt.mediamanager.repository.TvRequestRepository;
import report.butt.mediamanager.repository.ValidationRepository;
import report.butt.mediamanager.validation.EnglishOrAvailable;
import report.butt.mediamanager.validation.EnglishOrAvailableTv;
import report.butt.mediamanager.validation.OmbiRadarrAlignment;
import report.butt.mediamanager.validation.OmbiSonarrAlignment;
import report.butt.mediamanager.validation.QualityProfileAnyOrAvailable;
import report.butt.mediamanager.validation.SearchedRecently;
import report.butt.mediamanager.validation.SearchedRecentlyTv;

/**
 * Marks a request available in Ombi when the only thing wrong with it is that Ombi doesn't know it's downloaded: the
 * alignment check fails and every other check passes. Language, quality and search are ignored because they always pass
 * once a request is available, so they can fail just because Ombi hasn't been told yet.
 *
 * <p>Runs as a step of the hourly refresh, after validation, and reads the results that step just saved. Nothing is
 * changed locally; the next refresh picks up the new Ombi status.
 */
@Service
// The name sets are built with Set.of, which is already immutable; Guava's ImmutableSet would add nothing.
@SuppressWarnings("ImmutableMemberCollection")
@NullMarked
public class AutoMarkAvailableService {

    private static final Logger log = LoggerFactory.getLogger(AutoMarkAvailableService.class);

    private static final String MOVIE_ALIGNMENT = OmbiRadarrAlignment.class.getSimpleName();
    private static final Set<String> MOVIE_IGNORED = Set.of(
            MOVIE_ALIGNMENT,
            EnglishOrAvailable.class.getSimpleName(),
            QualityProfileAnyOrAvailable.class.getSimpleName(),
            SearchedRecently.class.getSimpleName());

    private static final String TV_ALIGNMENT = OmbiSonarrAlignment.class.getSimpleName();
    private static final Set<String> TV_IGNORED = Set.of(
            TV_ALIGNMENT, EnglishOrAvailableTv.class.getSimpleName(), SearchedRecentlyTv.class.getSimpleName());

    private final MovieRequestRepository movieRequestRepository;
    private final TvRequestRepository tvRequestRepository;
    private final TvChildRequestRepository tvChildRequestRepository;
    private final ValidationRepository validationRepository;
    private final OmbiClient ombiClient;

    public AutoMarkAvailableService(
            MovieRequestRepository movieRequestRepository,
            TvRequestRepository tvRequestRepository,
            TvChildRequestRepository tvChildRequestRepository,
            ValidationRepository validationRepository,
            OmbiClient ombiClient) {
        this.movieRequestRepository = movieRequestRepository;
        this.tvRequestRepository = tvRequestRepository;
        this.tvChildRequestRepository = tvChildRequestRepository;
        this.validationRepository = validationRepository;
        this.ombiClient = ombiClient;
    }

    public void runMovies() {
        Map<Long, Map<String, Validation>> byRequestId = indexValidations();
        @Var var marked = 0;
        for (MovieRequest movie : movieRequestRepository.findAll()) {
            Integer ombiRequestId = movie.getOmbiRequestId();
            if (ombiRequestId == null
                    || !isOnlyMisaligned(
                            byRequestId.getOrDefault(movie.getId(), Map.of()), MOVIE_ALIGNMENT, MOVIE_IGNORED)) {
                continue;
            }
            try {
                ombiClient.markMovieAvailable(ombiRequestId);
                log.info("Marked movie request {} ({}) available in Ombi", movie.getId(), movie.getTitle());
                marked++;
            } catch (RuntimeException e) {
                log.warn("Failed to mark movie request {} ({}) available in Ombi", movie.getId(), movie.getTitle(), e);
            }
        }
        log.info("Auto mark-available marked {} movie(s) available in Ombi", marked);
    }

    /**
     * TV alignment also fails when Sonarr is missing episode files, and no other show check catches that, so a show must
     * additionally have every episode file in Sonarr. Ombi marks TV available per child request, as the manual action
     * does.
     */
    public void runTv() {
        Map<Long, Map<String, Validation>> byRequestId = indexValidations();
        @Var var marked = 0;
        for (TvRequest show : tvRequestRepository.findAll()) {
            if (!hasAllEpisodeFiles(show)
                    || !isOnlyMisaligned(byRequestId.getOrDefault(show.getId(), Map.of()), TV_ALIGNMENT, TV_IGNORED)) {
                continue;
            }
            try {
                for (TvChildRequest child : tvChildRequestRepository.findByParentOrderByIdAsc(show)) {
                    Integer childOmbiRequestId = child.getOmbiRequestId();
                    if (childOmbiRequestId != null) {
                        ombiClient.markTvAvailable(childOmbiRequestId);
                    }
                }
                log.info("Marked tv request {} ({}) available in Ombi", show.getId(), show.getTitle());
                marked++;
            } catch (RuntimeException e) {
                log.warn("Failed to mark tv request {} ({}) available in Ombi", show.getId(), show.getTitle(), e);
            }
        }
        log.info("Auto mark-available marked {} tv show(s) available in Ombi", marked);
    }

    private static boolean hasAllEpisodeFiles(TvRequest show) {
        Integer fileCount = show.getSonarrEpisodeFileCount();
        Integer episodeCount = show.getSonarrEpisodeCount();
        return fileCount != null && episodeCount != null && episodeCount > 0 && fileCount >= episodeCount;
    }

    private static boolean isOnlyMisaligned(
            Map<String, Validation> validations, String alignmentName, Set<String> ignored) {
        Validation alignment = validations.get(alignmentName);
        if (alignment == null || !Objects.equals(alignment.getResult(), false)) {
            return false;
        }
        return validations.values().stream()
                .filter(v -> !ignored.contains(v.getValidationName()))
                .allMatch(v -> Objects.equals(v.getResult(), true));
    }

    /** Request-owned validations keyed by request id, then validator name. Episode-owned rows are skipped. */
    private Map<Long, Map<String, Validation>> indexValidations() {
        Map<Long, Map<String, Validation>> byRequestId = new HashMap<>();
        for (Validation v : validationRepository.findAll()) {
            if (v.getRequest() != null) {
                byRequestId
                        .computeIfAbsent(v.getRequest().getId(), k -> new HashMap<>())
                        .put(v.getValidationName(), v);
            }
        }
        return byRequestId;
    }
}
