package report.butt.mediamanager.service;

import com.newrelic.api.agent.Trace;
import java.util.concurrent.locks.ReentrantLock;
import org.jspecify.annotations.NullMarked;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
@NullMarked
public class ScheduledRefreshJob {

    private static final Logger log = LoggerFactory.getLogger(ScheduledRefreshJob.class);

    private final MovieRefreshService movieRefreshService;
    private final TvRefreshService tvRefreshService;
    private final ValidatorService validatorService;
    private final SeedlessTorrentTracker seedlessTorrentTracker;
    private final NotificationService notificationService;
    private final TdarrRefreshService tdarrRefreshService;
    private final AutoSearchService autoSearchService;
    private final AutoMarkAvailableService autoMarkAvailableService;
    private final boolean notificationsEnabled;

    // Guards against overlapping runs: the refresh sweep can outlast the hourly trigger when an integration is slow,
    // and a second concurrent sweep would mutate the same rows. This app runs as a single instance, so an in-JVM lock
    // is sufficient (a multi-instance deployment would need a shared lock such as ShedLock instead).
    private final ReentrantLock refreshLock = new ReentrantLock();

    // Spring constructor injection; the parameter count reflects injected collaborators, not a design smell.
    @SuppressWarnings("TooManyParameters")
    public ScheduledRefreshJob(
            MovieRefreshService movieRefreshService,
            TvRefreshService tvRefreshService,
            ValidatorService validatorService,
            SeedlessTorrentTracker seedlessTorrentTracker,
            NotificationService notificationService,
            TdarrRefreshService tdarrRefreshService,
            AutoSearchService autoSearchService,
            AutoMarkAvailableService autoMarkAvailableService,
            @Value("${notifications.enabled}") boolean notificationsEnabled) {
        this.movieRefreshService = movieRefreshService;
        this.tvRefreshService = tvRefreshService;
        this.validatorService = validatorService;
        this.seedlessTorrentTracker = seedlessTorrentTracker;
        this.notificationService = notificationService;
        this.tdarrRefreshService = tdarrRefreshService;
        this.autoSearchService = autoSearchService;
        this.autoMarkAvailableService = autoMarkAvailableService;
        this.notificationsEnabled = notificationsEnabled;
    }

    @Scheduled(cron = "0 0 * * * *")
    @Trace(dispatcher = true)
    public void refreshAndValidate() {
        if (!refreshLock.tryLock()) {
            log.warn("Hourly refresh-and-validate still running from a previous trigger; skipping this run");
            return;
        }
        try {
            log.info("Hourly refresh-and-validate job starting");
            // Each step is isolated so a failure in one (e.g. a downed integration) doesn't abort the others.
            runStep("movie refresh", movieRefreshService::refreshAll);
            runStep("tv refresh", tvRefreshService::refreshAll);
            // After the refreshes so it decides off current availability and last-search times, and its own step so a
            // failed search can't abort validation — and so its HTTP calls stay outside tv refresh's transaction.
            runStep("auto search", autoSearchService::run);
            runStep("movie validation", validatorService::validateAllMovies);
            // Each mark-available step runs after its validation because it acts on the results that step just saved.
            runStep("movie auto mark-available", autoMarkAvailableService::runMovies);
            runStep("tv validation", validatorService::validateAllTv);
            runStep("tv auto mark-available", autoMarkAvailableService::runTv);
            runStep("seedless torrent tracking", seedlessTorrentTracker::sweep);
            log.info("Hourly refresh-and-validate job complete");
        } finally {
            refreshLock.unlock();
        }
    }

    private static void runStep(String name, Runnable step) {
        try {
            step.run();
        } catch (RuntimeException e) {
            log.warn("Hourly refresh-and-validate step '{}' failed; continuing with the rest", name, e);
        }
    }

    /**
     * Weekly full Tdarr sweep. Tdarr has no bulk endpoint, so this only enqueues one job per file and lets JobRunr's
     * worker count pace the calls; it deliberately does not take {@link #refreshLock}, since it mutates no rows itself
     * and holding the lock would stall the hourly refresh for the length of the sweep.
     */
    @Scheduled(cron = "${tdarr.sweep-cron}")
    @Trace(dispatcher = true)
    public void runTdarrSweep() {
        log.info("Weekly Tdarr sweep starting");
        int movies = tdarrRefreshService.sweepMovies();
        int episodes = tdarrRefreshService.sweepEpisodes();
        log.info("Weekly Tdarr sweep queued {} movie(s) and {} episode(s)", movies, episodes);
    }

    @Scheduled(cron = "${notifications.cron}")
    @Trace(dispatcher = true)
    public void runNotifications() {
        if (!notificationsEnabled) {
            log.info("Weekly notification job skipped (notifications.enabled=false)");
            return;
        }
        log.info("Weekly notification job starting");
        notificationService.runCheck();
        log.info("Weekly notification job complete");
    }
}
