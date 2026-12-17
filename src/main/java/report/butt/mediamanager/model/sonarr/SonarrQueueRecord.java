package report.butt.mediamanager.model.sonarr;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

@JsonIgnoreProperties(ignoreUnknown = true)
@NullMarked
public class SonarrQueueRecord {

    @JsonProperty("id")
    private @Nullable Integer id;

    @JsonProperty("seriesId")
    private @Nullable Integer seriesId;

    @JsonProperty("seasonNumber")
    private @Nullable Integer seasonNumber;

    @JsonProperty("trackedDownloadState")
    private @Nullable String trackedDownloadState;

    @JsonProperty("downloadId")
    private @Nullable String downloadId;

    @JsonProperty("protocol")
    private @Nullable String protocol;

    /** The release name of the download. */
    @JsonProperty("title")
    private @Nullable String title;

    /** Why the download is in its current state, e.g. the rejections that are stopping an import. */
    @JsonProperty("statusMessages")
    private @Nullable List<SonarrStatusMessage> statusMessages = List.of();

    /** Populated only when the queue is fetched with {@code includeEpisode=true}; carries episodeNumber. */
    @JsonProperty("episode")
    private @Nullable Episode episode;

    public @Nullable Integer getId() {
        return id;
    }

    public void setId(@Nullable Integer id) {
        this.id = id;
    }

    public @Nullable Integer getSeriesId() {
        return seriesId;
    }

    public void setSeriesId(@Nullable Integer seriesId) {
        this.seriesId = seriesId;
    }

    public @Nullable Integer getSeasonNumber() {
        return seasonNumber;
    }

    public void setSeasonNumber(@Nullable Integer seasonNumber) {
        this.seasonNumber = seasonNumber;
    }

    public @Nullable String getTrackedDownloadState() {
        return trackedDownloadState;
    }

    public void setTrackedDownloadState(@Nullable String trackedDownloadState) {
        this.trackedDownloadState = trackedDownloadState;
    }

    public @Nullable String getDownloadId() {
        return downloadId;
    }

    public void setDownloadId(@Nullable String downloadId) {
        this.downloadId = downloadId;
    }

    public @Nullable String getProtocol() {
        return protocol;
    }

    public void setProtocol(@Nullable String protocol) {
        this.protocol = protocol;
    }

    public @Nullable Episode getEpisode() {
        return episode;
    }

    public void setEpisode(@Nullable Episode episode) {
        this.episode = episode;
    }

    public @Nullable String getTitle() {
        return title;
    }

    public void setTitle(@Nullable String title) {
        this.title = title;
    }

    public @Nullable List<SonarrStatusMessage> getStatusMessages() {
        return statusMessages;
    }

    public void setStatusMessages(@Nullable List<SonarrStatusMessage> statusMessages) {
        this.statusMessages = statusMessages;
    }
}
