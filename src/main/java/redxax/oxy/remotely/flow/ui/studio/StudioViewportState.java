package redxax.oxy.remotely.flow.ui.studio;

public class StudioViewportState {
    public float zoomLevel = 1.0F;
    public float targetZoomLevel = 1.0F;
    public float panX;
    public float panY;
    public float targetPanX;
    public float targetPanY;
    private DocumentId document;
    private boolean initialFitComplete;

    public record DocumentId(String serverId, String type, String id) {
    }

    public DocumentId document() {
        return document;
    }

    public void identify(DocumentId document) {
        this.document = document;
    }

    public boolean initialFitComplete() {
        return initialFitComplete;
    }

    public void completeInitialFit() {
        initialFitComplete = true;
    }
}
