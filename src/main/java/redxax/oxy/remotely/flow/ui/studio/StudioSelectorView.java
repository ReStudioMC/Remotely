package redxax.oxy.remotely.flow.ui.studio;

import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.Widget;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;

import java.util.List;

public interface StudioSelectorView {
    boolean hasActiveStudioSelector();

    default ItemSelectorWidget activeStudioSelector() {
        return null;
    }

    static ItemSelectorWidget topSelector(Screen screen) {
        if (screen == null) return null;
        List<Widget> transients = screen.getTransientWidgets();
        for (int index = transients.size() - 1; index >= 0; index--) {
            if (transients.get(index) instanceof ItemSelectorWidget selector && selector.isOpen() && !selector.isEmbedded()) {
                return selector;
            }
        }
        return null;
    }
}
