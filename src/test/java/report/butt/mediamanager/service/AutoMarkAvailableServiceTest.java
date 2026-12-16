package report.butt.mediamanager.service;

import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.ArrayList;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import report.butt.mediamanager.client.OmbiClient;
import report.butt.mediamanager.model.MovieRequest;
import report.butt.mediamanager.model.Request;
import report.butt.mediamanager.model.TvChildRequest;
import report.butt.mediamanager.model.TvRequest;
import report.butt.mediamanager.model.Validation;
import report.butt.mediamanager.repository.MovieRequestRepository;
import report.butt.mediamanager.repository.TvChildRequestRepository;
import report.butt.mediamanager.repository.TvRequestRepository;
import report.butt.mediamanager.repository.ValidationRepository;

@NullMarked
class AutoMarkAvailableServiceTest {

    private static final int OMBI_ID = 42;
    private static final int CHILD_OMBI_ID_1 = 7;
    private static final int CHILD_OMBI_ID_2 = 8;

    private final MovieRequestRepository movieRepository = mock(MovieRequestRepository.class);
    private final TvRequestRepository tvRepository = mock(TvRequestRepository.class);
    private final TvChildRequestRepository childRepository = mock(TvChildRequestRepository.class);
    private final ValidationRepository validationRepository = mock(ValidationRepository.class);
    private final OmbiClient ombiClient = mock(OmbiClient.class);

    private final AutoMarkAvailableService service = new AutoMarkAvailableService(
            movieRepository, tvRepository, childRepository, validationRepository, ombiClient);

    private final List<Validation> validations = new ArrayList<>();

    private void result(Request request, String name, boolean result) {
        validations.add(new Validation(name, result, request));
    }

    @Nested
    class Movies {

        private final MovieRequest movie = movie();

        private static MovieRequest movie() {
            var movie = new MovieRequest("Title", 100, false, OMBI_ID, "Common.ProcessingRequest");
            movie.setId(1L);
            return movie;
        }

        private void run() {
            when(movieRepository.findAll()).thenReturn(List.of(movie));
            when(validationRepository.findAll()).thenReturn(validations);
            service.runMovies();
        }

        @Test
        void marksAvailableWhenOnlyAlignmentFails() {
            result(movie, "OmbiRadarrAlignment", false);
            result(movie, "RadarrHasFile", true);
            result(movie, "AvailableInPlex", true);

            run();

            verify(ombiClient).markMovieAvailable(OMBI_ID);
        }

        @Test
        void ignoresLanguageQualityAndSearchFailures() {
            result(movie, "OmbiRadarrAlignment", false);
            result(movie, "RadarrHasFile", true);
            result(movie, "EnglishOrAvailable", false);
            result(movie, "QualityProfileAnyOrAvailable", false);
            result(movie, "SearchedRecently", false);

            run();

            verify(ombiClient).markMovieAvailable(OMBI_ID);
        }

        @Test
        void skipsWhenAnotherCheckFails() {
            result(movie, "OmbiRadarrAlignment", false);
            result(movie, "RadarrHasFile", true);
            result(movie, "PathsMatch", false);

            run();

            verify(ombiClient, never()).markMovieAvailable(anyInt());
        }

        @Test
        void skipsWhenAlignmentPasses() {
            result(movie, "OmbiRadarrAlignment", true);
            result(movie, "RadarrHasFile", true);

            run();

            verify(ombiClient, never()).markMovieAvailable(anyInt());
        }

        @Test
        void skipsWhenAlignmentNotYetValidated() {
            result(movie, "RadarrHasFile", true);

            run();

            verify(ombiClient, never()).markMovieAvailable(anyInt());
        }
    }

    @Nested
    class Tv {

        private final TvRequest show = show();

        private static TvRequest show() {
            var show = new TvRequest("Show", 200, false, OMBI_ID, "Common.ProcessingRequest");
            show.setId(2L);
            show.setSonarrEpisodeCount(10);
            show.setSonarrEpisodeFileCount(10);
            return show;
        }

        private void run() {
            when(tvRepository.findAll()).thenReturn(List.of(show));
            when(childRepository.findByParentOrderByIdAsc(show))
                    .thenReturn(List.of(
                            new TvChildRequest(show, "Show", 200, false, CHILD_OMBI_ID_1, "Common.ProcessingRequest"),
                            new TvChildRequest(show, "Show", 200, false, CHILD_OMBI_ID_2, "Common.ProcessingRequest")));
            when(validationRepository.findAll()).thenReturn(validations);
            service.runTv();
        }

        @Test
        void marksEveryChildAvailableWhenOnlyAlignmentFails() {
            result(show, "OmbiSonarrAlignment", false);
            result(show, "AvailableInSonarr", true);
            result(show, "SonarrMonitored", true);

            run();

            verify(ombiClient).markTvAvailable(CHILD_OMBI_ID_1);
            verify(ombiClient).markTvAvailable(CHILD_OMBI_ID_2);
        }

        @Test
        void ignoresLanguageAndSearchFailures() {
            result(show, "OmbiSonarrAlignment", false);
            result(show, "EnglishOrAvailableTv", false);
            result(show, "SearchedRecentlyTv", false);

            run();

            verify(ombiClient).markTvAvailable(CHILD_OMBI_ID_1);
        }

        @Test
        void skipsWhenSonarrIsMissingEpisodeFiles() {
            show.setSonarrEpisodeFileCount(9);
            result(show, "OmbiSonarrAlignment", false);
            result(show, "AvailableInSonarr", true);

            run();

            verify(ombiClient, never()).markTvAvailable(anyInt());
        }

        @Test
        void skipsWhenAnotherCheckFails() {
            result(show, "OmbiSonarrAlignment", false);
            result(show, "OmbiSeasonCountAlignment", false);

            run();

            verify(ombiClient, never()).markTvAvailable(anyInt());
        }

        @Test
        void skipsWhenAlignmentPasses() {
            result(show, "OmbiSonarrAlignment", true);

            run();

            verify(ombiClient, never()).markTvAvailable(anyInt());
        }
    }
}
