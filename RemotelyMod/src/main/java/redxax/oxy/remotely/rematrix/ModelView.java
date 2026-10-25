package redxax.oxy.remotely.rematrix;

import redxax.restudio.Remodel.api.ModelDraw;
import redxax.restudio.Remodel.graphics.ModelViewport;

import java.util.Objects;

public record ModelView(int x, int y, int z, ModelViewport viewport, ModelDraw model) {
    public ModelView {
        Objects.requireNonNull(viewport);
        Objects.requireNonNull(model);
    }
}
