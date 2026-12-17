package report.butt.mediamanager.model.sonarr;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import org.jspecify.annotations.NullMarked;
import org.jspecify.annotations.Nullable;

/**
 * One entry of a Sonarr queue record's {@code statusMessages}: a heading (usually the file it concerns) and the reasons
 * under it, e.g. {@code Invalid video file, unsupported extension: '.lnk'}.
 */
@JsonIgnoreProperties(ignoreUnknown = true)
@NullMarked
public class SonarrStatusMessage {

    @JsonProperty("title")
    private @Nullable String title;

    @JsonProperty("messages")
    private @Nullable List<String> messages = List.of();

    public @Nullable String getTitle() {
        return title;
    }

    public void setTitle(@Nullable String title) {
        this.title = title;
    }

    public @Nullable List<String> getMessages() {
        return messages;
    }

    public void setMessages(@Nullable List<String> messages) {
        this.messages = messages;
    }
}
