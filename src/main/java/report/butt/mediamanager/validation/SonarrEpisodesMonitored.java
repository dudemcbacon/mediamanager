package report.butt.mediamanager.validation;

import java.util.Objects;
import org.jspecify.annotations.NullMarked;
import org.springframework.stereotype.Component;
import report.butt.mediamanager.model.RequestType;
import report.butt.mediamanager.model.TvRequest;

/**
 * Every non-special episode of the series is monitored in Sonarr. Complements {@link SonarrMonitored}, which checks only
 * the series-level flags: a monitored series can still have individual episodes unmonitored, and Sonarr won't search
 * for those. An unknown count (series not in Sonarr, or not yet refreshed) fails.
 */
@Component
@NullMarked
public class SonarrEpisodesMonitored implements Validator<TvRequest> {

    @Override
    public Boolean validate(TvRequest request) {
        return Objects.equals(request.getSonarrUnmonitoredEpisodeCount(), 0);
    }

    @Override
    public RequestType supportedType() {
        return RequestType.TV;
    }

    @Override
    public int sortOrder() {
        return 810;
    }

    @Override
    public String shortName() {
        return "EpMon";
    }

    @Override
    public String title() {
        return "All Episodes Monitored?";
    }

    @Override
    public String description() {
        return "Sonarr is monitoring every episode of the series (specials excluded).";
    }
}
