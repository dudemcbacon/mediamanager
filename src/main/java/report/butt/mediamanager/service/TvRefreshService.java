package report.butt.mediamanager.service;

import com.google.errorprone.annotations.Var;
import com.newrelic.api.agent.Trace;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Function;
import java.util.stream.Collectors;
import org.jobrunr.scheduling.JobRequestScheduler;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import report.butt.mediamanager.client.MetadataResult;
import report.butt.mediamanager.client.OmbiClient;
import report.butt.mediamanager.client.PlexClient;
import report.butt.mediamanager.client.SonarrClient;
import report.butt.mediamanager.config.NewRelicTokenExecutorService;
import report.butt.mediamanager.exceptions.RequestNotFoundException;
import report.butt.mediamanager.job.FfprobeScanJobRequest;
import report.butt.mediamanager.model.TvChildRequest;
import report.butt.mediamanager.model.TvEpisodeRequest;
import report.butt.mediamanager.model.TvRequest;
import report.butt.mediamanager.model.TvSeasonRequest;
import report.butt.mediamanager.model.ombi.OmbiTvChildRequest;
import report.butt.mediamanager.model.ombi.OmbiTvEpisode;
import report.butt.mediamanager.model.ombi.OmbiTvRequest;
import report.butt.mediamanager.model.ombi.OmbiTvSearchResult;
import report.butt.mediamanager.model.ombi.OmbiTvSeasonRequest;
import report.butt.mediamanager.model.plex.EpisodeKey;
import report.butt.mediamanager.model.plex.PlexEpisodeData;
import report.butt.mediamanager.model.plex.PlexMetadata;
import report.butt.mediamanager.model.plex.PlexMetadataSupport;
import report.butt.mediamanager.model.sonarr.Episode;
import report.butt.mediamanager.model.sonarr.EpisodeFile;
import report.butt.mediamanager.model.sonarr.Series;
import report.butt.mediamanager.repository.TvChildRequestRepository;
import report.butt.mediamanager.repository.TvEpisodeRequestRepository;
import report.butt.mediamanager.repository.TvRequestRepository;
import report.butt.mediamanager.repository.TvSeasonRequestRepository;
import report.butt.mediamanager.util.DateTimeUtils;
import report.butt.mediamanager.util.LocalFileInspector;

@Service
@NullMarked
public class TvRefreshService {

    private static final Logger log = LoggerFactory.getLogger(TvRefreshService.class);

    /**
     * Upper bound on concurrent Sonarr episode lookups during a full refresh; one HTTP call is made per matched show.
     */
    private static final int SONARR_FETCH_CONCURRENCY = 8;

    private final TvRequestRepository repository;
    private final TvChildRequestRepository childRepository;
    private final TvSeasonRequestRepository seasonRepository;
    private final TvEpisodeRequestRepository episodeRepository;
    private final OmbiClient ombiClient;
    private final SonarrClient sonarrClient;
    private final PlexClient plexClient;
    private final PlexCacheService plexCacheService;

    /** Prepended to Sonarr episode file paths before the local-filesystem existence/size check. Empty = check as-is. */
    private final String localFileSystemPrefix;

    private final JobRequestScheduler jobRequestScheduler;
    private final FfprobeScanService ffprobeScanService;

    // Spring constructor injection; the parameter count reflects injected collaborators, not a design smell.
    @SuppressWarnings("TooManyParameters")
    public TvRefreshService(
            TvRequestRepository repository,
            TvChildRequestRepository childRepository,
            TvSeasonRequestRepository seasonRepository,
            TvEpisodeRequestRepository episodeRepository,
            OmbiClient ombiClient,
            SonarrClient sonarrClient,
            PlexClient plexClient,
            PlexCacheService plexCacheService,
            @Value("${mediamanager.local-file-system-prefix:}") String localFileSystemPrefix,
            JobRequestScheduler jobRequestScheduler,
            FfprobeScanService ffprobeScanService) {
        this.repository = repository;
        this.childRepository = childRepository;
        this.seasonRepository = seasonRepository;
        this.episodeRepository = episodeRepository;
        this.ombiClient = ombiClient;
        this.sonarrClient = sonarrClient;
        this.plexClient = plexClient;
        this.plexCacheService = plexCacheService;
        this.localFileSystemPrefix = localFileSystemPrefix;
        this.jobRequestScheduler = jobRequestScheduler;
        this.ffprobeScanService = ffprobeScanService;
    }

    @Transactional
    @Trace
    public void refreshAll() {
        // Phase 1 — Fetch: four external calls plus four flat preload queries, all independent of
        // the show count.
        List<OmbiTvRequest> ombiTvRequests = Objects.requireNonNullElse(ombiClient.getTvRequests(), List.of());
        List<Series> sonarrSeries = Objects.requireNonNullElse(sonarrClient.getAllSeries(), List.of());
        Map<Integer, PlexMetadata> showsByTvdb = plexClient.getAllShowsIndexedByTvdb();
        Map<String, Map<EpisodeKey, PlexEpisodeData>> episodesByShow = plexClient.getAllEpisodesIndexedByShow();

        Map<Integer, Series> sonarrByTvdb = sonarrSeries.stream()
                .filter(s -> s.getTvdbId() != null)
                .collect(Collectors.toMap(Series::getTvdbId, Function.identity(), (a, b) -> a));
        // Re-cache quality profiles so renamed/added Sonarr profiles are reflected without an app restart.
        sonarrClient.cacheQualityProfiles();
        Map<Integer, String> qualityProfilesById = sonarrClient.getQualityProfilesById();

        // Sonarr has no bulk episode-file endpoint, so each matched show needs its own call. Fetch them all up front
        // with bounded parallelism instead of serially inside the per-show loop, keyed by Sonarr series id.
        Map<Integer, Series> matchedSeriesById = new HashMap<>();
        for (OmbiTvRequest ombiTv : ombiTvRequests) {
            Series series = ombiTv.getTvDbId() == null ? null : sonarrByTvdb.get(ombiTv.getTvDbId());
            if (series != null && series.getId() != null) {
                matchedSeriesById.putIfAbsent(series.getId(), series);
            }
        }
        Map<Integer, SonarrEpisodes> sonarrEpisodesBySeriesId = prefetchSonarrEpisodes(matchedSeriesById.values());

        List<Integer> parentOmbiIds = ombiTvRequests.stream()
                .map(OmbiTvRequest::getId)
                .filter(Objects::nonNull)
                .toList();
        Map<Integer, TvRequest> existingByOmbiId = parentOmbiIds.isEmpty()
                ? Map.of()
                : repository.findByOmbiRequestIdIn(parentOmbiIds).stream()
                        .collect(Collectors.toMap(TvRequest::getOmbiRequestId, Function.identity(), (a, b) -> a));

        List<Integer> childOmbiIds = ombiTvRequests.stream()
                .filter(t -> t.getChildRequests() != null)
                .flatMap(t -> t.getChildRequests().stream())
                .map(OmbiTvChildRequest::getId)
                .filter(Objects::nonNull)
                .toList();
        Map<Integer, TvChildRequest> existingChildrenByOmbiId = childOmbiIds.isEmpty()
                ? Map.of()
                : childRepository.findByOmbiRequestIdIn(childOmbiIds).stream()
                        .collect(Collectors.toMap(TvChildRequest::getOmbiRequestId, Function.identity(), (a, b) -> a));

        List<Long> childIds = existingChildrenByOmbiId.values().stream()
                .map(TvChildRequest::getId)
                .filter(Objects::nonNull)
                .toList();
        Map<Long, Map<Integer, TvSeasonRequest>> seasonsByChild = new HashMap<>();
        List<TvSeasonRequest> preloadedSeasons =
                childIds.isEmpty() ? List.of() : seasonRepository.findByTvChildRequestIdIn(childIds);
        for (TvSeasonRequest season : preloadedSeasons) {
            Long childId = season.getTvChildRequest() == null
                    ? null
                    : season.getTvChildRequest().getId();
            if (childId == null || season.getOmbiSeasonNumber() == null) {
                continue;
            }
            seasonsByChild.computeIfAbsent(childId, k -> new HashMap<>()).put(season.getOmbiSeasonNumber(), season);
        }

        List<Long> seasonIds = preloadedSeasons.stream()
                .map(TvSeasonRequest::getId)
                .filter(Objects::nonNull)
                .toList();
        Map<Long, Map<Integer, TvEpisodeRequest>> episodesBySeason = new HashMap<>();
        List<TvEpisodeRequest> preloadedEpisodes =
                seasonIds.isEmpty() ? List.of() : episodeRepository.findByTvSeasonRequestIdIn(seasonIds);
        for (TvEpisodeRequest episode : preloadedEpisodes) {
            Long seasonId = episode.getTvSeasonRequest() == null
                    ? null
                    : episode.getTvSeasonRequest().getId();
            if (seasonId == null || episode.getOmbiEpisodeNumber() == null) {
                continue;
            }
            episodesBySeason
                    .computeIfAbsent(seasonId, k -> new HashMap<>())
                    .put(episode.getOmbiEpisodeNumber(), episode);
        }

        // Phases 2 & 3 — Match (in-memory join) and Apply + change-detect.
        List<TvRequest> toSaveRequests = new ArrayList<>();
        List<TvChildRequest> toSaveChildren = new ArrayList<>();
        List<TvSeasonRequest> toSaveSeasons = new ArrayList<>();
        List<TvEpisodeRequest> toSaveEpisodes = new ArrayList<>();
        Set<String> validCacheKeys = new HashSet<>();
        @Var int unchanged = 0;

        for (OmbiTvRequest ombiTv : ombiTvRequests) {
            OmbiTvChildRequest firstChild = firstChild(ombiTv);
            TvRequest existing = existingByOmbiId.get(ombiTv.getId());
            TvRequest tvRequest = existing != null
                    ? existing
                    : new TvRequest(
                            ombiTv.getTitle(),
                            ombiTv.getTvDbId(),
                            firstChild == null ? null : firstChild.getAvailable(),
                            ombiTv.getId(),
                            firstChild == null ? null : firstChild.getRequestStatus());

            Series series = ombiTv.getTvDbId() == null ? null : sonarrByTvdb.get(ombiTv.getTvDbId());

            SonarrEpisodes sonarrEpisodes = series == null || series.getId() == null
                    ? SonarrEpisodes.UNKNOWN
                    : sonarrEpisodesBySeriesId.getOrDefault(series.getId(), SonarrEpisodes.UNKNOWN);

            Integer beforeHash = existing == null ? null : tvRequest.hashCode();
            applyUpdates(tvRequest, ombiTv, series, showsByTvdb, qualityProfilesById);
            applyUnmonitoredCount(tvRequest, sonarrEpisodes);
            if (series != null && series.getTvdbId() != null) {
                validCacheKeys.add(PlexClient.tvCacheKey(series.getTvdbId()));
            }
            if (beforeHash == null || beforeHash != tvRequest.hashCode()) {
                toSaveRequests.add(tvRequest);
                log.info("Refreshed {}", tvRequest);
            } else {
                unchanged++;
            }

            unchanged += applyChildren(
                    tvRequest,
                    ombiTv,
                    existingChildrenByOmbiId,
                    seasonsByChild,
                    episodesBySeason,
                    resolveEpisodePaths(tvRequest, episodesByShow),
                    sonarrEpisodes.byKey(),
                    toSaveChildren,
                    toSaveSeasons,
                    toSaveEpisodes);
        }

        // Phase 4 — Persist changed rows in FK dependency order, then prune stale cache files.
        if (!toSaveRequests.isEmpty()) {
            repository.saveAll(toSaveRequests);
        }
        if (!toSaveChildren.isEmpty()) {
            childRepository.saveAll(toSaveChildren);
        }
        if (!toSaveSeasons.isEmpty()) {
            seasonRepository.saveAll(toSaveSeasons);
        }
        if (!toSaveEpisodes.isEmpty()) {
            episodeRepository.saveAll(toSaveEpisodes);
        }

        plexCacheService.cleanExcept("tv-", validCacheKeys);
        log.info(
                "TV refresh complete: {}/{}/{}/{} saved, {} unchanged",
                toSaveRequests.size(),
                toSaveChildren.size(),
                toSaveSeasons.size(),
                toSaveEpisodes.size(),
                unchanged);

        queueMissingEpisodeScans();
    }

    /** Queues an ffprobe scan for the given TV episode request. */
    private void queueEpisodeScan(Long episodeId) {
        jobRequestScheduler.enqueue(new FfprobeScanJobRequest(FfprobeScanJobRequest.MediaType.EPISODE, episodeId));
    }

    /**
     * Bulk-refresh follow-up: queues a scan for every episode that has a local file but no ffprobe scan yet, so a full
     * refresh backfills missing scans without re-scanning the whole library each run.
     */
    private void queueMissingEpisodeScans() {
        var scanned = ffprobeScanService.scannedEpisodeRequestIds();
        for (Long episodeId : episodeRepository.findAllScannableEpisodeIds()) {
            if (!scanned.contains(episodeId)) {
                queueEpisodeScan(episodeId);
            }
        }
    }

    private static Map<EpisodeKey, PlexEpisodeData> resolveEpisodePaths(
            TvRequest tvRequest, Map<String, Map<EpisodeKey, PlexEpisodeData>> episodesByShow) {
        String ratingKey = tvRequest.getPlexMetadataId();
        if (ratingKey == null) {
            return Map.of();
        }
        return episodesByShow.getOrDefault(ratingKey, Map.of());
    }

    /**
     * The Sonarr-sourced fields recorded per episode: Sonarr's own episode id, the media file path, and the last search
     * time. The id is what Sonarr's EpisodeSearch command keys off, so persisting it lets a later search skip
     * re-fetching the series' episode list.
     */
    private record SonarrEpisodeData(
            @Nullable Integer sonarrEpisodeId,
            @Nullable String path,
            @Nullable Instant lastSearchTime) {}

    /**
     * One series' Sonarr episodes: per-episode data keyed by season/episode number, and how many non-special episodes
     * Sonarr isn't monitoring — null when the episode list couldn't be fetched, so a failed lookup doesn't read as
     * "all monitored" or overwrite the last known count.
     */
    // Internal data carrier; its map is built once per lookup and never mutated afterwards.
    @SuppressWarnings("ImmutableMemberCollection")
    private record SonarrEpisodes(Map<EpisodeKey, SonarrEpisodeData> byKey, @Nullable Integer unmonitoredCount) {
        static final SonarrEpisodes UNKNOWN = new SonarrEpisodes(Map.of(), null);
    }

    /**
     * Fetches per-episode Sonarr data for many series concurrently (bounded by {@link #SONARR_FETCH_CONCURRENCY}),
     * keyed by Sonarr series id. Each series is one HTTP call; running them in parallel turns the per-show lookups from
     * a serial chain into a single bounded burst. Individual failures degrade to an empty map via
     * {@link #resolveSonarrEpisodes(Series)}.
     */
    private Map<Integer, SonarrEpisodes> prefetchSonarrEpisodes(Collection<Series> series) {
        List<Series> matched =
                series.stream().filter(s -> s != null && s.getId() != null).toList();
        if (matched.isEmpty()) {
            return Map.of();
        }
        // Token-propagating so each parallel Sonarr call stays in the enclosing refresh trace rather than running
        // off-transaction on a pool thread.
        ExecutorService pool = new NewRelicTokenExecutorService(
                Executors.newFixedThreadPool(Math.min(matched.size(), SONARR_FETCH_CONCURRENCY)));
        try {
            Map<Integer, CompletableFuture<SonarrEpisodes>> futures = new HashMap<>(matched.size());
            for (Series s : matched) {
                futures.put(s.getId(), CompletableFuture.supplyAsync(() -> resolveSonarrEpisodes(s), pool));
            }
            Map<Integer, SonarrEpisodes> result = new HashMap<>(futures.size());
            futures.forEach((id, future) -> result.put(id, future.join()));
            return result;
        } finally {
            pool.shutdown();
        }
    }

    /**
     * Fetches per-episode media file paths and last-search times from Sonarr for one series, keyed by season/episode
     * number, plus the unmonitored-episode count. Sonarr has no bulk episode-file endpoint, so this is one call per
     * matched series. Degrades to {@link SonarrEpisodes#UNKNOWN} when the series is unmatched or the lookup fails.
     */
    private SonarrEpisodes resolveSonarrEpisodes(@Nullable Series series) {
        if (series == null || series.getId() == null) {
            return SonarrEpisodes.UNKNOWN;
        }
        try {
            List<Episode> episodes = Objects.requireNonNullElse(sonarrClient.getEpisodes(series.getId()), List.of());
            Map<EpisodeKey, SonarrEpisodeData> result = new HashMap<>();
            @Var int unmonitored = 0;
            for (Episode episode : episodes) {
                if (episode.getSeasonNumber() == null || episode.getEpisodeNumber() == null) {
                    continue;
                }
                // Specials (season 0) are left unmonitored by default, so counting them would fail nearly every show.
                if (episode.getSeasonNumber() > 0 && !Objects.equals(episode.getMonitored(), true)) {
                    unmonitored++;
                }
                EpisodeFile file = episode.getEpisodeFile();
                String path = file == null ? null : file.getPath();
                Instant lastSearchTime = DateTimeUtils.parseInstant(episode.getLastSearchTime(), "Sonarr");
                // Keep the entry whenever Sonarr's episode id is known, even with no file and no search history: those
                // never-searched episodes are exactly the ones the automatic re-search needs to find, and dropping them
                // here would leave them invisible to it.
                if (episode.getId() == null && path == null && lastSearchTime == null) {
                    continue;
                }
                result.put(
                        new EpisodeKey(episode.getSeasonNumber(), episode.getEpisodeNumber()),
                        new SonarrEpisodeData(episode.getId(), path, lastSearchTime));
            }
            return new SonarrEpisodes(result, unmonitored);
        } catch (RuntimeException e) {
            log.warn("Sonarr episode lookup failed for seriesId {}", series.getId(), e);
            return SonarrEpisodes.UNKNOWN;
        }
    }

    /**
     * Applies and change-detects the child/season/episode hierarchy for one show using preloaded rows, appending
     * changed entities to the supplied save lists. Returns the number of unchanged entities skipped.
     */
    private int applyChildren(
            TvRequest tvRequest,
            OmbiTvRequest ombiTv,
            Map<Integer, TvChildRequest> existingChildrenByOmbiId,
            Map<Long, Map<Integer, TvSeasonRequest>> seasonsByChild,
            Map<Long, Map<Integer, TvEpisodeRequest>> episodesBySeason,
            Map<EpisodeKey, PlexEpisodeData> episodePaths,
            Map<EpisodeKey, SonarrEpisodeData> sonarrEpisodes,
            List<TvChildRequest> toSaveChildren,
            List<TvSeasonRequest> toSaveSeasons,
            List<TvEpisodeRequest> toSaveEpisodes) {
        if (ombiTv.getChildRequests() == null) {
            return 0;
        }
        @Var int unchanged = 0;
        for (OmbiTvChildRequest ombiChild : ombiTv.getChildRequests()) {
            TvChildRequest existingChild = existingChildrenByOmbiId.get(ombiChild.getId());
            TvChildRequest child = existingChild != null
                    ? existingChild
                    : new TvChildRequest(
                            tvRequest,
                            ombiChild.getTitle(),
                            ombiTv.getTvDbId(),
                            ombiChild.getAvailable(),
                            ombiChild.getId(),
                            ombiChild.getRequestStatus());

            Integer beforeHash = existingChild == null ? null : child.hashCode();
            applyChildUpdates(child, tvRequest, ombiTv, ombiChild);
            if (beforeHash == null || beforeHash != child.hashCode()) {
                toSaveChildren.add(child);
            } else {
                unchanged++;
            }

            Map<Integer, TvSeasonRequest> existingSeasons =
                    existingChild == null ? Map.of() : seasonsByChild.getOrDefault(existingChild.getId(), Map.of());
            unchanged += applySeasons(
                    child,
                    ombiChild,
                    existingSeasons,
                    episodesBySeason,
                    episodePaths,
                    sonarrEpisodes,
                    toSaveSeasons,
                    toSaveEpisodes);
        }
        return unchanged;
    }

    private int applySeasons(
            TvChildRequest child,
            OmbiTvChildRequest ombiChild,
            Map<Integer, TvSeasonRequest> existingSeasons,
            Map<Long, Map<Integer, TvEpisodeRequest>> episodesBySeason,
            Map<EpisodeKey, PlexEpisodeData> episodePaths,
            Map<EpisodeKey, SonarrEpisodeData> sonarrEpisodes,
            List<TvSeasonRequest> toSaveSeasons,
            List<TvEpisodeRequest> toSaveEpisodes) {
        if (ombiChild.getSeasonRequests() == null) {
            return 0;
        }
        @Var int unchanged = 0;
        for (OmbiTvSeasonRequest ombiSeason : ombiChild.getSeasonRequests()) {
            boolean allEpisodesAvailable = allEpisodesAvailable(ombiSeason);
            TvSeasonRequest existingSeason =
                    ombiSeason.getSeasonNumber() == null ? null : existingSeasons.get(ombiSeason.getSeasonNumber());
            TvSeasonRequest season = existingSeason != null
                    ? existingSeason
                    : new TvSeasonRequest(
                            child, ombiSeason.getId(), ombiSeason.getSeasonNumber(), allEpisodesAvailable);

            Integer beforeHash = existingSeason == null ? null : season.hashCode();
            season.setTvChildRequest(child);
            season.setOmbiSeasonRequestId(ombiSeason.getId());
            season.setOmbiSeasonNumber(ombiSeason.getSeasonNumber());
            season.setOmbiSeasonAvailable(allEpisodesAvailable);
            if (beforeHash == null || beforeHash != season.hashCode()) {
                toSaveSeasons.add(season);
            } else {
                unchanged++;
            }

            Map<Integer, TvEpisodeRequest> existingEpisodes =
                    existingSeason == null ? Map.of() : episodesBySeason.getOrDefault(existingSeason.getId(), Map.of());
            unchanged +=
                    refreshEpisodes(season, ombiSeason, episodePaths, sonarrEpisodes, existingEpisodes, toSaveEpisodes);
        }
        return unchanged;
    }

    @Transactional
    public void refreshOne(Long id) {
        @Var TvRequest tvRequest = repository.findById(id).orElseThrow(() -> new RequestNotFoundException(id));

        Integer ombiRequestId = tvRequest.getOmbiRequestId();
        OmbiTvRequest ombiTv = ombiRequestId == null
                ? null
                : Objects.requireNonNullElse(ombiClient.getTvRequests(), List.<OmbiTvRequest>of()).stream()
                        .filter(t -> ombiRequestId.equals(t.getId()))
                        .findFirst()
                        .orElse(null);

        Integer tvdbId = ombiTv != null ? ombiTv.getTvDbId() : null;
        @Var Series series = null;
        if (tvdbId != null) {
            List<Series> sonarrSeries = Objects.requireNonNullElse(sonarrClient.getSeriesByTvdbId(tvdbId), List.of());
            if (!sonarrSeries.isEmpty()) {
                series = sonarrSeries.get(0);
            }
        }

        SonarrEpisodes sonarrEpisodes = resolveSonarrEpisodes(series);
        applyUpdates(tvRequest, ombiTv, series, null, sonarrClient.getQualityProfilesById());
        applyUnmonitoredCount(tvRequest, sonarrEpisodes);
        tvRequest = repository.save(tvRequest);
        if (ombiTv != null) {
            refreshChildren(tvRequest, ombiTv, sonarrEpisodes.byKey());
        }
        log.info("Refreshed {} ({})", id, tvRequest.getTitle());
        for (Long episodeId : episodeRepository.findScannableEpisodeIdsByTvRequestId(id)) {
            queueEpisodeScan(episodeId);
        }
    }

    private void applyUpdates(
            TvRequest tvRequest,
            @Nullable OmbiTvRequest ombiTv,
            @Nullable Series series,
            @Nullable Map<Integer, PlexMetadata> showsByTvdb,
            @Nullable Map<Integer, String> qualityProfilesById) {
        if (ombiTv != null) {
            backfillTotalSeasons(ombiTv);
            OmbiTvChildRequest firstChild = firstChild(ombiTv);
            String ombiUserName = firstChild == null || firstChild.getRequestedUser() == null
                    ? null
                    : firstChild.getRequestedUser().getUserName();
            tvRequest.setTitle(ombiTv.getTitle());
            tvRequest.setTvdbId(ombiTv.getTvDbId());
            tvRequest.setOmbiAvailable(firstChild == null ? null : firstChild.getAvailable());
            tvRequest.setOmbiRequestStatus(firstChild == null ? null : firstChild.getRequestStatus());
            tvRequest.setOmbiUserName(ombiUserName);
            tvRequest.setOmbiRequestedDate(
                    firstChild == null ? null : DateTimeUtils.parseInstant(firstChild.getRequestedDate(), "Ombi"));
            tvRequest.setOmbiExternalProviderId(ombiTv.getExternalProviderId());
            tvRequest.setOmbiTotalSeasons(ombiTv.getTotalSeasons());
        }

        if (series != null) {
            tvRequest.setSonarrSeriesId(series.getId());
            tvRequest.setSonarrTitleSlug(series.getTitleSlug());
            tvRequest.setSonarrMonitored(series.getMonitored());
            tvRequest.setSonarrMonitoredAll(series.getMonitorNewItems());
            tvRequest.setSonarrPath(series.getPath());
            tvRequest.setSonarrRootFolderPath(series.getRootFolderPath());
            tvRequest.setSonarrOriginalLanguage(
                    series.getOriginalLanguage() == null
                            ? null
                            : series.getOriginalLanguage().getName());
            tvRequest.setSonarrQualityProfile(
                    qualityProfilesById == null ? null : qualityProfilesById.get(series.getQualityProfileId()));
            if (series.getStatistics() != null) {
                tvRequest.setSonarrEpisodeFileCount(series.getStatistics().getEpisodeFileCount());
                tvRequest.setSonarrEpisodeCount(series.getStatistics().getEpisodeCount());
                tvRequest.setSonarrTotalEpisodeCount(series.getStatistics().getTotalEpisodeCount());
            }
            applyPlexUpdates(tvRequest, series, showsByTvdb);
        }
    }

    /** Records the unmonitored-episode count, keeping the last known value when this refresh couldn't fetch it. */
    private static void applyUnmonitoredCount(TvRequest tvRequest, SonarrEpisodes sonarrEpisodes) {
        if (sonarrEpisodes.unmonitoredCount() != null) {
            tvRequest.setSonarrUnmonitoredEpisodeCount(sonarrEpisodes.unmonitoredCount());
        }
    }

    private void refreshChildren(
            TvRequest tvRequest, OmbiTvRequest ombiTv, Map<EpisodeKey, SonarrEpisodeData> sonarrEpisodes) {
        if (ombiTv.getChildRequests() == null) {
            return;
        }
        Map<EpisodeKey, PlexEpisodeData> episodePaths = loadEpisodePaths(tvRequest);
        ombiTv.getChildRequests().forEach(ombiChild -> {
            TvChildRequest child = childRepository
                    .findByOmbiRequestId(Objects.requireNonNull(ombiChild.getId()))
                    .orElseGet(() -> new TvChildRequest(
                            tvRequest,
                            ombiChild.getTitle(),
                            ombiTv.getTvDbId(),
                            ombiChild.getAvailable(),
                            ombiChild.getId(),
                            ombiChild.getRequestStatus()));
            applyChildUpdates(child, tvRequest, ombiTv, ombiChild);
            TvChildRequest savedChild = childRepository.save(child);
            refreshSeasons(savedChild, ombiChild, episodePaths, sonarrEpisodes);
        });
    }

    private Map<EpisodeKey, PlexEpisodeData> loadEpisodePaths(TvRequest tvRequest) {
        String plexMetadataId = tvRequest.getPlexMetadataId();
        if (plexMetadataId == null) {
            return Map.of();
        }
        try {
            List<PlexMetadata> grandchildren = plexClient.getShowGrandchildren(plexMetadataId);
            Map<EpisodeKey, PlexEpisodeData> result = new HashMap<>();
            for (PlexMetadata episode : grandchildren) {
                Integer seasonNumber = episode.getParentIndex();
                Integer episodeNumber = episode.getIndex();
                if (seasonNumber == null || episodeNumber == null) {
                    continue;
                }
                PlexEpisodeData data = PlexMetadataSupport.firstFile(episode);
                if (data != null) {
                    result.put(new EpisodeKey(seasonNumber, episodeNumber), data);
                }
            }
            return result;
        } catch (RuntimeException e) {
            log.warn("Plex grandchildren lookup failed for plexMetadataId {}", plexMetadataId, e);
            return Map.of();
        }
    }

    private static void applyChildUpdates(
            TvChildRequest child, TvRequest tvRequest, OmbiTvRequest ombiTv, OmbiTvChildRequest ombiChild) {
        String ombiUserName = ombiChild.getRequestedUser() == null
                ? null
                : ombiChild.getRequestedUser().getUserName();
        child.setParent(tvRequest);
        child.setOmbiParentRequestId(ombiChild.getParentRequestId());
        child.setTitle(ombiChild.getTitle());
        child.setTvdbId(ombiTv.getTvDbId());
        child.setOmbiRequestId(ombiChild.getId());
        child.setOmbiAvailable(ombiChild.getAvailable());
        child.setOmbiRequestStatus(ombiChild.getRequestStatus());
        child.setOmbiUserName(ombiUserName);
        child.setOmbiTotalSeasons(ombiTv.getTotalSeasons());
    }

    private void refreshSeasons(
            TvChildRequest child,
            OmbiTvChildRequest ombiChild,
            Map<EpisodeKey, PlexEpisodeData> episodePaths,
            Map<EpisodeKey, SonarrEpisodeData> sonarrEpisodes) {
        if (ombiChild.getSeasonRequests() == null) {
            return;
        }
        ombiChild.getSeasonRequests().forEach(ombiSeason -> {
            boolean allEpisodesAvailable = allEpisodesAvailable(ombiSeason);
            TvSeasonRequest season = seasonRepository
                    .findByTvChildRequestIdAndOmbiSeasonNumber(
                            child.getId(), Objects.requireNonNull(ombiSeason.getSeasonNumber()))
                    .orElseGet(() -> new TvSeasonRequest(
                            child, ombiSeason.getId(), ombiSeason.getSeasonNumber(), allEpisodesAvailable));
            season.setTvChildRequest(child);
            season.setOmbiSeasonRequestId(ombiSeason.getId());
            season.setOmbiSeasonNumber(ombiSeason.getSeasonNumber());
            season.setOmbiSeasonAvailable(allEpisodesAvailable);
            TvSeasonRequest savedSeason = seasonRepository.save(season);
            refreshEpisodes(savedSeason, ombiSeason, episodePaths, sonarrEpisodes);
        });
    }

    private static boolean allEpisodesAvailable(OmbiTvSeasonRequest ombiSeason) {
        List<OmbiTvEpisode> episodes = ombiSeason.getEpisodes();
        // A season with no episodes associated has nothing outstanding, so treat it as available.
        if (episodes == null || episodes.isEmpty()) {
            return true;
        }
        return episodes.stream().allMatch(episode -> Objects.equals(episode.getAvailable(), true));
    }

    private int refreshEpisodes(
            TvSeasonRequest season,
            OmbiTvSeasonRequest ombiSeason,
            Map<EpisodeKey, PlexEpisodeData> episodePaths,
            Map<EpisodeKey, SonarrEpisodeData> sonarrEpisodes,
            Map<Integer, TvEpisodeRequest> existingEpisodes,
            List<TvEpisodeRequest> toSaveEpisodes) {
        if (ombiSeason.getEpisodes() == null) {
            return 0;
        }
        @Var int unchanged = 0;
        for (OmbiTvEpisode ombiEpisode : ombiSeason.getEpisodes()) {
            TvEpisodeRequest existingEpisode = ombiEpisode.getEpisodeNumber() == null
                    ? null
                    : existingEpisodes.get(ombiEpisode.getEpisodeNumber());
            TvEpisodeRequest episode = existingEpisode != null
                    ? existingEpisode
                    : new TvEpisodeRequest(season, ombiEpisode.getId(), ombiEpisode.getEpisodeNumber());

            Integer beforeHash = existingEpisode == null ? null : episode.hashCode();
            applyEpisodeUpdates(episode, season, ombiEpisode, episodePaths, sonarrEpisodes);
            if (beforeHash == null || beforeHash != episode.hashCode()) {
                toSaveEpisodes.add(episode);
            } else {
                unchanged++;
            }
        }
        return unchanged;
    }

    private void refreshEpisodes(
            TvSeasonRequest season,
            OmbiTvSeasonRequest ombiSeason,
            Map<EpisodeKey, PlexEpisodeData> episodePaths,
            Map<EpisodeKey, SonarrEpisodeData> sonarrEpisodes) {
        if (ombiSeason.getEpisodes() == null) {
            return;
        }
        ombiSeason.getEpisodes().forEach(ombiEpisode -> {
            TvEpisodeRequest episode = episodeRepository
                    .findByTvSeasonRequestIdAndOmbiEpisodeNumber(
                            season.getId(), Objects.requireNonNull(ombiEpisode.getEpisodeNumber()))
                    .orElseGet(() -> new TvEpisodeRequest(season, ombiEpisode.getId(), ombiEpisode.getEpisodeNumber()));
            applyEpisodeUpdates(episode, season, ombiEpisode, episodePaths, sonarrEpisodes);
            episodeRepository.save(episode);
        });
    }

    private void applyEpisodeUpdates(
            TvEpisodeRequest episode,
            TvSeasonRequest season,
            OmbiTvEpisode ombiEpisode,
            Map<EpisodeKey, PlexEpisodeData> episodePaths,
            Map<EpisodeKey, SonarrEpisodeData> sonarrEpisodes) {
        episode.setTvSeasonRequest(season);
        episode.setOmbiEpisodeId(ombiEpisode.getId());
        episode.setOmbiEpisodeNumber(ombiEpisode.getEpisodeNumber());
        episode.setOmbiTitle(ombiEpisode.getTitle());
        episode.setOmbiAvailable(ombiEpisode.getAvailable());
        episode.setOmbiApproved(ombiEpisode.getApproved());
        episode.setOmbiRequested(ombiEpisode.getRequested());
        episode.setOmbiRequestStatus(ombiEpisode.getRequestStatus());
        if (season.getOmbiSeasonNumber() != null && ombiEpisode.getEpisodeNumber() != null) {
            var key = new EpisodeKey(season.getOmbiSeasonNumber(), ombiEpisode.getEpisodeNumber());
            PlexEpisodeData plexData = episodePaths.get(key);
            if (plexData != null) {
                episode.setPlexPath(plexData.path());
                episode.setPlexMediaSize(plexData.size());
            }
            SonarrEpisodeData sonarrData = sonarrEpisodes.get(key);
            if (sonarrData != null) {
                if (sonarrData.sonarrEpisodeId() != null) {
                    episode.setSonarrEpisodeId(sonarrData.sonarrEpisodeId());
                }
                if (sonarrData.path() != null) {
                    episode.setSonarrPath(sonarrData.path());
                }
                if (sonarrData.lastSearchTime() != null) {
                    episode.setSonarrLastSearchTime(sonarrData.lastSearchTime());
                }
            }
        }
        // Check the episode's (possibly just-updated) Sonarr file against the local filesystem.
        LocalFileInspector.Result localFile =
                LocalFileInspector.inspect(localFileSystemPrefix, episode.getSonarrPath());
        episode.setLocalFilePathAvailable(localFile.available());
        episode.setLocalFileSize(localFile.sizeBytes());
        // Tdarr is deliberately not read here — it has no bulk endpoint, so a sweep costs one HTTP call per file.
        // It runs from the "Refresh Tdarr" button, the weekly tdarr.sweep-cron job (both via TdarrRefreshService),
        // or the transcode-complete webhook.
    }

    private void backfillTotalSeasons(OmbiTvRequest ombiTv) {
        if (!Integer.valueOf(0).equals(ombiTv.getTotalSeasons()) || ombiTv.getExternalProviderId() == null) {
            return;
        }
        try {
            @Nullable OmbiTvSearchResult search = ombiClient.searchTv(ombiTv.getExternalProviderId());
            if (search != null && search.getSeasonRequests() != null) {
                ombiTv.setTotalSeasons(search.getSeasonRequests().size());
            }
        } catch (RuntimeException e) {
            // The Ombi search endpoint can return a 500 (e.g. when its upstream metadata provider
            // returns a gzip body Ombi fails to parse). This is external and unfixable here, and
            // totalSeasons is best-effort enrichment, so log concisely and continue rather than
            // dumping a stack trace for an expected, handled condition.
            log.warn(
                    "Ombi TV search lookup failed for externalProviderId {}: {}",
                    ombiTv.getExternalProviderId(),
                    e.getMessage());
        }
    }

    private static @Nullable OmbiTvChildRequest firstChild(@Nullable OmbiTvRequest ombiTv) {
        if (ombiTv == null
                || ombiTv.getChildRequests() == null
                || ombiTv.getChildRequests().isEmpty()) {
            return null;
        }
        return ombiTv.getChildRequests().get(0);
    }

    private void applyPlexUpdates(
            TvRequest tvRequest, Series series, @Nullable Map<Integer, PlexMetadata> showsByTvdb) {
        try {
            Integer tvdbId = series.getTvdbId();
            if (tvdbId == null) {
                return;
            }
            MetadataResult plexResult;
            if (showsByTvdb != null) {
                PlexMetadata prefetched = showsByTvdb.get(tvdbId);
                String cacheUrl = plexClient.cacheTvMetadata(tvdbId, prefetched);
                plexResult = new MetadataResult(cacheUrl, prefetched);
            } else {
                plexResult = plexClient.getShowByTvdbId(tvdbId, series.getTitle(), series.getYear());
            }
            tvRequest.setPlexMetadataUrl(plexResult.url());
            @Nullable PlexMetadata plexMetadata = plexResult.metadata();
            if (plexMetadata != null) {
                log.info("Plex match found for tvdbId {}: {}", series.getTvdbId(), plexMetadata.getTitle());
                tvRequest.setPlexMetadataId(plexMetadata.getRatingKey());
                tvRequest.setPlexAddedAt(plexMetadata.getAddedAt());
                tvRequest.setPlexUpdatedAt(plexMetadata.getUpdatedAt());
                PlexMetadataSupport.parseGuidId(plexMetadata, "tvdb://").ifPresent(tvRequest::setPlexTvdbId);
                PlexMetadataSupport.applyFirstMedia(tvRequest, plexMetadata);
            } else {
                log.info("No Plex match found for tvdbId {}", series.getTvdbId());
            }
        } catch (RuntimeException e) {
            log.warn("Plex lookup failed for tvdbId {}", series.getTvdbId(), e);
        }
    }
}
