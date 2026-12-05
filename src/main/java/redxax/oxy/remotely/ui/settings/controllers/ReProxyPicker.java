package redxax.oxy.remotely.ui.settings.controllers;

import restudio.rebase.reproxy.ReProxyModels.AddressSpec;
import restudio.rebase.reproxy.ReProxyModels.Suffix;
import restudio.rescreen.logging.LogSource;
import restudio.rescreen.logging.LogTypes;
import restudio.rescreen.logging.ReLog;
import restudio.rescreen.platform.Async;
import restudio.rescreen.ui.core.Screen;
import restudio.rescreen.ui.core.ScreenManager;
import restudio.rescreen.ui.widgets.AnimatedButton;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.ItemSelectorWidget;
import restudio.rescreen.ui.widgets.PopupWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;

import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

public final class ReProxyPicker {
    private static final String LABEL = "[a-z0-9](?!.*--)[a-z0-9-]{1,30}[a-z0-9]";

    private ReProxyPicker() {
    }

    public static void show(Screen screen, AnimatedWidget anchor, ReProxyAddresses source, Async<Void> data, boolean start, Consumer<Async<Void>> chosen) {
        if (screen == null || source == null) return;
        ItemSelectorWidget selector = new ItemSelectorWidget.Builder(screen).entryHeight(22)
                .searchPlaceholder("Search Addresses").emptyMessage("No Matching Addresses").build();
        selector.beginBatch();
        selector.addItem("Loading Addresses", "reload.png", "Getting Your Addresses From ReStudio", "", null);
        selector.endBatch();
        screen.addDrawableChild(selector);
        int x = anchor == null ? (screen.width - selector.getWidth()) / 2 : anchor.getX();
        int y = anchor == null ? (screen.height - selector.getHeight()) / 2 : anchor.getY() + anchor.getHeight() + 2;
        selector.show(Math.max(4, Math.min(x, screen.width - selector.getWidth() - 4)), Math.max(4, Math.min(y, screen.height - selector.getHeight() - 4)));
        ReProxyServerView.call(() -> data).whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
            List<ReProxyAddresses.Choice> choices = failure == null ? source.choices() : List.of();
            ReLog.logger(LogTypes.APPLICATION).source(LogSource.application("Remotely")).component(ReProxyPicker.class)
                    .with("path", source.kind()).with("addresses", choices.size()).with("summary", source.loaded() ? "loaded" : "null")
                    .with("failure", failure == null ? "" : source.message(failure)).info("ReProxy Address Picker Resolved");
            selector.beginBatch();
            selector.clearItems();
            if (failure != null) {
                selector.addItem("Could Not Load Addresses", "close.png", source.message(failure), "", null);
                selector.addItem("Try Again", "reload.png", "Load Your Addresses Again", "try again retry",
                        () -> show(screen, anchor, source, source.refresh(), start, chosen));
                selector.endBatch();
                return;
            }
            String current = source.current();
            for (ReProxyAddresses.Choice item : choices) {
                boolean assigned = item.id().equals(current);
                String hint = assigned ? start ? "Used By This Server. Pick To Start It" : "Used By This Server" : item.state();
                String icon = item.blocked() ? "close.png" : item.live() ? "stop.png" : "reverse.png";
                selector.addItem(item.host(), icon, hint, item.host(), () -> chosen.accept(item.blocked()
                        ? Async.failed(new IllegalStateException(item.host() + " Is Unavailable: " + item.state()))
                        : assigned && !start ? Async.completed(null) : source.use(item.id(), start || item.live())));
            }
            selector.addItem("Create Address", "create.png", "Claim A New Address For This Server", "new create address",
                    () -> create(screen, source, selector.getSearchText(), start, chosen));
            selector.endBatch();
        }));
    }

    public static void create(Screen screen, ReProxyAddresses source, String prefill, boolean start, Consumer<Async<Void>> chosen) {
        if (screen == null || source == null) return;
        List<Suffix> domains = source.domains();
        if (domains.isEmpty()) {
            chosen.accept(Async.failed(new IllegalStateException("No Domain Is Ready Right Now. Try Again Shortly")));
            return;
        }
        String typed = prefill == null ? "" : prefill.trim().toLowerCase(Locale.ROOT);
        TextInputWidget name = new TextInputWidget.Builder().text(typed.matches(LABEL) ? typed : "").placeholder("Your Server Name").maxLength(32).build();
        Suffix[] domain = {domains.getFirst()};
        AnimatedButton preview = new AnimatedButton.Builder().label("Enter A Name").active(false).build();
        AnimatedButton error = new AnimatedButton.Builder().label("").active(false).build();
        Runnable update = () -> {
            String value = name.getText().trim().toLowerCase(Locale.ROOT);
            preview.setMessage(value.isBlank() ? "Enter A Name" : value + "." + domain[0].suffix());
        };
        PopupWidget.Builder builder = new PopupWidget.Builder("Create Address").width(330)
                .pos(Math.max(4, (screen.width - 330) / 2), Math.max(4, screen.height / 5)).setResizable(false).setAntiOutOfBound(true);
        PopupWidget popup = builder.getWidget();
        builder.addRow("Name", name);
        if (domains.size() == 1) {
            builder.addRow("Domain", new AnimatedButton.Builder().label(domain[0].suffix()).active(false).build());
        } else {
            AnimatedButton picker = new AnimatedButton.Builder().label(domain[0].suffix()).build();
            picker.setAction(() -> {
                ItemSelectorWidget options = new ItemSelectorWidget.Builder(screen).entryHeight(22).searchPlaceholder("Search Domains").build();
                for (Suffix suffix : domains) options.addItem(suffix.suffix(), () -> {
                    domain[0] = suffix;
                    picker.setMessage(suffix.suffix());
                    update.run();
                });
                screen.addDrawableChild(options);
                options.show(Math.max(4, Math.min(screen.width - options.getWidth() - 4, picker.getX())),
                        Math.max(4, Math.min(screen.height - options.getHeight() - 4, picker.getY() + picker.getHeight())));
            });
            builder.addRow("Domain", picker);
        }
        builder.addRow("Address", preview);
        builder.addRow("error", "", error);
        boolean[] busy = {false};
        builder.addTitleAction("Create", () -> {
            if (busy[0]) return;
            String value = name.getText().trim().toLowerCase(Locale.ROOT);
            if (!value.matches(LABEL)) {
                error.setMessage(value.contains("--") ? "Use Single Hyphens Between Letters Or Numbers"
                        : "Use 3 To 32 Letters, Numbers Or Hyphens. Start And End With A Letter Or Number");
                popup.setRowVisibility("error", true);
                return;
            }
            busy[0] = true;
            popup.setRowVisibility("error", false);
            preview.setMessage("Creating " + value + "." + domain[0].suffix());
            Async<Void> request = ReProxyServerView.call(() -> source.create(new AddressSpec(value, domain[0].id()), start));
            chosen.accept(request.exceptionally(problem -> null));
            request.whenComplete((ignored, failure) -> ScreenManager.getInstance().execute(() -> {
                busy[0] = false;
                update.run();
                if (failure == null) {
                    popup.hide();
                    return;
                }
                if (ReProxyServerView.cancelled(failure)) return;
                error.setMessage(source.message(failure));
                popup.setRowVisibility("error", true);
            }));
        }, PopupWidget.TitleActionRole.PRIMARY);
        name.setOnChange(update);
        update.run();
        PopupWidget shown = builder.build();
        shown.setRowVisibility("error", false);
        screen.addDrawableChild(shown);
        shown.show();
    }
}
