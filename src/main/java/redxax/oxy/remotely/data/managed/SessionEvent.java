package redxax.oxy.remotely.data.managed;

import com.google.gson.annotations.SerializedName;

public class SessionEvent {
    @SerializedName("timestamp")
    public long timestamp;
    public String id;
    public String source;
    public String title;
    public String category;

    @SerializedName("type")
    public String type;
    @SerializedName("details")
    public String details;

    public SessionEvent(long timestamp, SessionEventType type, String details) {
        this(timestamp, type == null ? null : type.name(), details);
    }

    public SessionEvent(long timestamp, String type, String details) {
        this.timestamp = timestamp;
        this.type = type;
        this.details = details;
    }
}
