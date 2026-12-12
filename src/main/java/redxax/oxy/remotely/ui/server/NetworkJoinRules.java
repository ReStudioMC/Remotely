package redxax.oxy.remotely.ui.server;

import redxax.oxy.remotely.network.NetworkDefinition;
import redxax.oxy.remotely.network.NetworkMember;
import redxax.oxy.remotely.network.RoutingGroup;
import redxax.oxy.remotely.network.RoutingStrategy;
import restudio.rescreen.theme.ThemeManager;
import restudio.rescreen.ui.rescreen.Container;
import restudio.rescreen.ui.rescreen.ReScreen;
import restudio.rescreen.ui.widgets.AnimatedWidget;
import restudio.rescreen.ui.widgets.ContextMenuWidget;
import restudio.rescreen.ui.widgets.DeletionPopup;
import restudio.rescreen.ui.widgets.MountableButtonWidget;
import restudio.rescreen.ui.widgets.ReorderableWidget;
import restudio.rescreen.ui.widgets.ResourceBarWidget;
import restudio.rescreen.ui.widgets.ScrollSelectorWidget;
import restudio.rescreen.ui.widgets.SquareButtonWidget;
import restudio.rescreen.ui.widgets.TabSwitchWidget;
import restudio.rescreen.ui.widgets.TextInputWidget;
import restudio.rescreen.ui.widgets.TitledRowWidget;
import restudio.rescreen.util.Identifier;
import restudio.rescreen.util.Notification;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;
import java.util.stream.Collectors;

final class NetworkJoinRules {
    private static final List<String> MODES = List.of("In Order", "Fewest Players", "Weighted");
    private static final List<String> HINTS = List.of("Try each server from top to bottom.", "Choose the available server with the fewest players.",
            "Higher weights send a larger share of players to that server.");
    private final ReScreen screen;
    private final Container container;
    private final Consumer<List<RoutingGroup>> change;
    private final Map<String, RoutingGroup> rules = new LinkedHashMap<>();
    private final List<RuleRow> rows = new ArrayList<>();
    private Map<String, Target> targets = Map.of();
    private List<RoutingGroup> groups;
    private List<RoutingGroup> saved;
    private String query = "";
    private Editor editor;

    NetworkJoinRules(ReScreen screen, Container container, Consumer<List<RoutingGroup>> change) {
        this.screen = screen;
        this.container = container;
        this.change = change;
    }

    void sync(NetworkDefinition network, List<RoutingGroup> draft, Function<NetworkMember, String> name, Function<NetworkMember, Identifier> icon) {
        Map<String, Target> current = new LinkedHashMap<>();
        for (NetworkMember member : network.members()) {
            if (!member.isProxy()) current.put(member.nodeId(), new Target(name.apply(member), member.routeName(), member.port(), icon.apply(member)));
        }
        if (draft.equals(groups) && current.equals(targets) && network.routingGroups().equals(saved)) return;
        saved = network.routingGroups();
        targets = current;
        groups = List.copyOf(draft);
        rules.clear();
        groups.forEach(group -> rules.put(group.id(), group));
        rows.clear();
        Set<RoutingGroup> persisted = Set.copyOf(saved);
        groups.forEach(group -> rows.add(ruleRow(group, !persisted.contains(group))));
        if (editor == null) showRules();
        else {
            editor.next = editor.fallbackRow();
            editor.refresh();
        }
    }

    void search(String value) {
        String text = value == null ? "" : value;
        if (editor != null) {
            String filter = text.trim().toLowerCase(Locale.ROOT);
            if (!editor.serverQuery.equals(filter)) editor.filter(filter);
        } else if (!query.equals(text)) {
            query = text;
            showRules();
        }
    }

    private void syncSearch() {
        ReScreen.SearchMode search = container.getSearchMode();
        if (search == null) return;
        search.setPlaceholder(editor == null ? "Search Join Rules" : "Search Available Servers");
        String text = editor == null ? query : "";
        if (screen.container() == container) {
            screen.header().setSearchMode(search, screen.header().liveUpdate);
            if (!screen.header().searchBox.getText().equals(text)) screen.header().searchBox.setText(text);
        }
        if (search.getOnTextChange() != null) search.getOnTextChange().accept(text);
    }

    private void showRules() {
        List<AnimatedWidget> visible = new ArrayList<>();
        String filter = query.trim().toLowerCase(Locale.ROOT);
        for (RuleRow row : rows) if (row.text().contains(filter)) visible.add(row.row());
        if (visible.isEmpty()) {
            String label = groups.isEmpty() ? "Use + To Set The Default Join Route" : "No Matching Join Rules";
            visible.add(row(label));
        }
        long removed = saved.stream().filter(group -> !rules.containsKey(group.id())).count();
        if (removed > 0) visible.add(row(removed + (removed == 1 ? " Join Rule" : " Join Rules") + " Pending Removal"));
        container.replaceWidgets(visible);
    }

    private RuleRow ruleRow(RoutingGroup group, boolean changed) {
        String mode = MODES.get(group.strategy().ordinal());
        String title = group.name() + " · " + mode + (changed ? " · Unsaved" : "");
        String hosts = String.join(", ", group.forcedHosts());
        if (group.id().equals("fallback")) hosts = hosts.isEmpty() ? "Default Join" : "Default Join, " + hosts;
        StringBuilder text = new StringBuilder(title).append(' ').append(group.permission()).append(' ').append(hosts);
        int total = group.nodeIds().stream().mapToInt(id -> group.weights().getOrDefault(id, 1)).sum();
        List<String> route = new ArrayList<>();
        for (String id : group.nodeIds()) {
            Target server = target(id);
            text.append(' ').append(server.name()).append(' ').append(server.route());
            String percent = group.strategy() == RoutingStrategy.WEIGHTED ? " " + share(group.weights().getOrDefault(id, 1), total) : "";
            route.add(server.name() + percent);
        }
        String path = String.join(group.strategy() == RoutingStrategy.ORDERED ? " → " : " · ", route);
        RoutingGroup fallback = rules.get(group.fallbackGroupId());
        if (fallback != null) {
            path += (path.isEmpty() ? "Forward To " : "  →  If Unavailable, Try ") + fallback.name();
            text.append(' ').append(fallback.name());
        }
        if (path.isEmpty()) path = "Choose A Server Or Fallback";
        if (!hosts.isEmpty()) path = hosts + "  →  " + path;
        String icon = switch (group.strategy()) {
            case ORDERED -> "link.png";
            case LEAST_PLAYERS -> "people.png";
            case WEIGHTED -> "merge.png";
        };
        SquareButtonWidget menu = action("ContextMenu.png", "Rule Actions", () -> ruleMenu(group));
        MountableButtonWidget rule = new MountableButtonWidget(title, "", path, List.of(menu), () -> editById(group.id())) {
            @Override
            public void onClick(double x, double y, int button) {
                if (button == 1) ruleMenu(group);
                else super.onClick(x, y, button);
            }
        };
        rule.setIcon(Identifier.icon(icon));
        rule.setHint(path + (group.permission().isBlank() ? "" : "\nRequires " + group.permission()) + "\nClick To Edit");
        return new RuleRow(rule, text.toString().toLowerCase(Locale.ROOT));
    }

    private void ruleMenu(RoutingGroup group) {
        ContextMenuWidget.Builder menu = new ContextMenuWidget.Builder(screen);
        menu.addIconItem("Edit Rule", "edit.png", () -> editById(group.id()), group.name());
        RoutingGroup fallback = rules.get(group.fallbackGroupId());
        if (fallback != null) menu.addIconItem("Edit Fallback", "link.png", () -> editById(fallback.id()), fallback.name());
        menu.addSeparator().addIconItem("Delete Rule", "delete.png", () -> delete(group), group.name(), ThemeManager.getAccent("danger"));
        screen.showContextMenu(screen.getMouseX(), screen.getMouseY(), menu);
    }

    private void delete(RoutingGroup group) {
        DeletionPopup.show(screen, List.of(DeletionPopup.entry(group.name(), "link.png")),
                DeletionPopup.Action.action("Delete Rule", "delete.png", true, popup -> {
                    popup.hide();
                    if (!group.equals(rules.get(group.id()))) {
                        new Notification("Join Rule Changed", "Reopen the rule to edit the latest version.", Notification.Type.ERROR);
                        return;
                    }
                    for (RoutingGroup rule : groups) {
                        if (rule.fallbackGroupId().equals(group.id())) {
                            new Notification("Rule Still Used", "Change the fallback for " + rule.name() + " first.", Notification.Type.ERROR);
                            return;
                        }
                    }
                    change.accept(groups.stream().filter(rule -> !rule.id().equals(group.id())).toList());
                }));
    }

    void editAddresses(String id) {
        if (!editById(id)) return;
        container.scrollToWidgetCentered(editor.addresses);
        screen.setFocusedWidget(editor.addresses);
        editor.addresses.focusFirstFocusableChild();
    }

    boolean editById(String id) {
        boolean create = id == null || id.isBlank();
        if (editor != null) {
            if (create ? editor.original == null : editor.id.equals(id)) {
                container.resetScroll();
                return true;
            }
            if (!apply()) return false;
        }
        RoutingGroup group = create ? null : rules.get(id);
        if (!create && group == null) return false;
        editor = new Editor(group);
        editor.refresh();
        syncSearch();
        container.resetScroll();
        return true;
    }

    boolean apply() {
        if (editor == null) return true;
        editor.apply();
        return editor == null;
    }

    boolean closeEditor() {
        if (editor == null) return false;
        editor = null;
        showRules();
        syncSearch();
        container.resetScroll();
        return true;
    }

    private static TitledRowWidget row(String label, AnimatedWidget... widgets) {
        return new TitledRowWidget.Builder().title(label).addWidget(widgets).width(340).autoHeight().gap(3).labelGap(2).build();
    }

    private Target target(String id) {
        Target server = targets.get(id);
        return server == null ? new Target("Missing Server", "", 0, Identifier.icon("server.png")) : server;
    }

    private String nextId() {
        if (!rules.containsKey("fallback")) return "fallback";
        int index = 1;
        while (rules.containsKey("rule-" + index)) index++;
        return "rule-" + index;
    }

    private static SquareButtonWidget action(String icon, String hint, Runnable run) {
        return new SquareButtonWidget.Builder().identifier(Identifier.icon(icon)).hint(hint).onClick(run).size(18, 18).animateElevation(false).build();
    }

    static String share(int weight, int total) {
        if (weight <= 0 || total <= 0) return "Check Weight";
        long percent = Math.round(weight * 100.0 / total);
        if (percent == 0) return "<1%";
        if (percent == 100 && weight < total) return ">99%";
        return percent + "%";
    }

    private record RuleRow(MountableButtonWidget row, String text) { }
    private record Target(String name, String route, int port, Identifier icon) {
        String description() {
            if (route.isBlank()) return port > 0 ? "Port " + port : "Server Unavailable";
            return "Route " + route + (port > 0 ? " · Port " + port : "");
        }
    }
    private record Position(MountableButtonWidget row, SquareButtonWidget up, SquareButtonWidget down) {
        void update(int index, int count, String name) {
            row.setName((index + 1) + "  " + name);
            up.setActive(index > 0);
            down.setActive(index < count - 1);
        }
    }

    private final class Editor {
        private final RoutingGroup original;
        private final String id;
        private final List<String> selected;
        private final Map<String, String> weights = new LinkedHashMap<>();
        private final Map<String, Position> positions = new LinkedHashMap<>();
        private final List<AnimatedWidget> fields = new ArrayList<>();
        private final List<RuleRow> availableRows = new ArrayList<>();
        private final ResourceBarWidget distribution = new ResourceBarWidget("Split", Identifier.icon("people.png"), "", "Expected share when all selected servers are available.");
        private final TextInputWidget name;
        private final TextInputWidget hosts;
        private final TextInputWidget permission;
        private RoutingStrategy strategy;
        private String fallback;
        private final TitledRowWidget identity;
        private final TitledRowWidget modes;
        private final TitledRowWidget addresses;
        private final TitledRowWidget access;
        private TitledRowWidget next;
        private String serverQuery = "";

        Editor(RoutingGroup original) {
            this.original = original;
            id = original == null ? nextId() : original.id();
            strategy = original == null ? RoutingStrategy.ORDERED : original.strategy();
            selected = original == null ? new ArrayList<>() : new ArrayList<>(original.nodeIds());
            fallback = original == null ? "" : original.fallbackGroupId();
            if (original != null) original.weights().forEach((node, weight) -> weights.put(node, weight.toString()));
            distribution.setSize(360, 18);
            distribution.setDetailedLabels(true);
            distribution.setAmountFormatter(amount -> share(amount.intValue(), distribution.capacity().intValue()));
            name = field(original == null ? "" : original.name(), "Rule Name");
            hosts = field(original == null ? "" : String.join(", ", original.forcedHosts()), "play.example.com");
            hosts.setHint("Separate multiple addresses with commas.");
            permission = field(original == null ? "" : original.permission(), "All Players");
            SquareButtonWidget apply = action("checkmark.png", original == null ? "Add Rule" : "Update Rule", this::apply);
            SquareButtonWidget cancel = action("close.png", "Cancel", NetworkJoinRules.this::closeEditor);
            identity = row(id.equals("fallback") ? "Default Rule Name" : "Rule Name", name, cancel, apply);
            TabSwitchWidget tabs = new TabSwitchWidget.Builder().options(MODES).optionsHints(HINTS).currentIndex(strategy.ordinal())
                    .onChange(index -> {
                        strategy = RoutingStrategy.values()[index];
                        refresh();
                    }).size(360, 18).build();
            modes = row("Server Selection", tabs);
            next = fallbackRow();
            addresses = row("Join Addresses", hosts);
            access = row("Required Permission", permission);
        }

        private TextInputWidget field(String value, String placeholder) {
            return new TextInputWidget.Builder().maxLength(Math.max(2048, value.length())).text(value).placeholder(placeholder).size(220, 18).build();
        }

        private TitledRowWidget fallbackRow() {
            List<String> choices = new ArrayList<>();
            choices.add("");
            for (String candidate : rules.keySet()) if (validFallback(candidate)) choices.add(candidate);
            if (!choices.contains(fallback)) choices.add(fallback);
            ScrollSelectorWidget selector = new ScrollSelectorWidget.Builder().options(choices.stream().map(this::fallbackName).toList())
                    .selectedIndex(choices.indexOf(fallback)).onChange(index -> fallback = choices.get(index)).size(220, 18).build();
            return row("If No Server Is Available", selector);
        }

        private String fallbackName(String key) {
            if (key.isEmpty()) return "No Fallback";
            RoutingGroup rule = rules.get(key);
            return rule == null ? "Missing Rule" : rule.name();
        }

        private boolean validFallback(String key) {
            Set<String> visited = new LinkedHashSet<>();
            while (!key.isBlank()) {
                RoutingGroup rule = rules.get(key);
                if (rule == null || key.equals(id) || !visited.add(key)) return false;
                key = rule.fallbackGroupId();
            }
            return true;
        }

        private void refresh() {
            positions.clear();
            fields.clear();
            availableRows.clear();
            fields.add(identity);
            fields.add(modes);
            Set<String> available = new LinkedHashSet<>(targets.keySet());
            available.removeAll(selected);
            if (!selected.isEmpty() && strategy == RoutingStrategy.ORDERED) {
                List<MountableButtonWidget> entries = new ArrayList<>();
                for (int i = 0; i < selected.size(); i++) entries.add(serverRow(selected.get(i), i));
                fields.add(row("Join Order"));
                fields.add(new ReorderableWidget.Builder<MountableButtonWidget>().rowHeight(entries.getFirst().getHeight()).items(entries).onReordered(this::move).build());
            } else {
                if (strategy == RoutingStrategy.WEIGHTED && !selected.isEmpty()) {
                    fields.add(distribution);
                }
                if (!selected.isEmpty()) fields.add(row(strategy == RoutingStrategy.WEIGHTED ? "Server Weights" : "Servers"));
                for (int i = 0; i < selected.size(); i++) fields.add(serverRow(selected.get(i), i));
            }
            for (String node : available) {
                Target server = target(node);
                availableRows.add(new RuleRow(serverRow(node, -1), (server.name() + " " + server.description()).toLowerCase(Locale.ROOT)));
            }
            updateShares();
            filter(serverQuery);
        }

        private void filter(String value) {
            serverQuery = value;
            List<AnimatedWidget> visible = new ArrayList<>(fields);
            for (RuleRow server : availableRows) {
                if (!server.text().contains(serverQuery)) continue;
                if (visible.size() == fields.size()) visible.add(row("Available Servers"));
                visible.add(server.row());
            }
            if (targets.isEmpty() && rules.size() <= (original == null ? 0 : 1)) visible.add(row("Add A Server To The Network First"));
            else if (!availableRows.isEmpty() && visible.size() == fields.size()) visible.add(row("No Matching Servers"));
            visible.add(next);
            visible.add(addresses);
            visible.add(access);
            container.replaceWidgets(visible);
        }

        private void move(int from, int to) {
            selected.add(to, selected.remove(from));
            for (int i = Math.min(from, to); i <= Math.max(from, to); i++) {
                String node = selected.get(i);
                positions.get(node).update(i, selected.size(), target(node).name());
            }
        }

        private MountableButtonWidget serverRow(String node, int index) {
            Target server = target(node);
            boolean included = index >= 0;
            Runnable toggle = () -> {
                if (included) selected.remove(node);
                else selected.add(node);
                refresh();
            };
            String label = included && strategy == RoutingStrategy.ORDERED ? (index + 1) + "  " + server.name() : server.name();
            MountableButtonWidget.Builder entry = new MountableButtonWidget.Builder(label).icon(server.icon()).description(server.description())
                    .onClick(included ? null : toggle);
            SquareButtonWidget membership = action(included ? "close.png" : "plus.png", included ? "Remove From Rule" : "Add To Rule", toggle);
            if (included && strategy == RoutingStrategy.ORDERED && selected.size() > 1) {
                SquareButtonWidget up = moveButton(node, -1);
                SquareButtonWidget down = moveButton(node, 1);
                MountableButtonWidget row = entry.addButton(up).addButton(down).addButton(membership).build();
                Position position = new Position(row, up, down);
                position.update(index, selected.size(), server.name());
                positions.put(node, position);
                return row;
            }
            if (included && strategy == RoutingStrategy.WEIGHTED) {
                TextInputWidget weight = new TextInputWidget.Builder().numericOnly(true).maxLength(5).text(weights.getOrDefault(node, "1"))
                        .hint("Weight From 1 To 10000").size(48, 18).onChange(value -> {
                            weights.put(node, value);
                            updateShares();
                        }).build();
                entry.addWidget(weight);
            }
            return entry.addButton(membership).build();
        }

        private SquareButtonWidget moveButton(String node, int step) {
            return action(step < 0 ? "up.png" : "down.png", step < 0 ? "Move Up" : "Move Down", () -> {
                int index = selected.indexOf(node);
                int destination = index + step;
                if (index < 0 || destination < 0 || destination >= selected.size()) return;
                selected.add(destination, selected.remove(index));
                refresh();
            });
        }

        private int weight(String node) {
            try {
                int value = Integer.parseInt(weights.getOrDefault(node, "1"));
                return value > 0 && value <= 10_000 ? value : 0;
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }

        private void updateShares() {
            if (strategy != RoutingStrategy.WEIGHTED) return;
            List<ResourceBarWidget.Segment> parts = new ArrayList<>();
            int total = 0;
            for (String node : selected) {
                int value = weight(node);
                total += value;
                parts.add(new ResourceBarWidget.Segment(node, target(node).name(), BigInteger.valueOf(value),
                        ResourceBarWidget.Style.accent(parts.size()), "", false, false, target(node).route()));
            }
            distribution.setSegments(parts, BigInteger.valueOf(total));
        }

        private void apply() {
            if (name.getText().isBlank()) {
                new Notification("Name Required", "Enter a name for this join rule.", Notification.Type.ERROR);
                return;
            }
            if (selected.isEmpty() && fallback.isBlank()) {
                new Notification("No Destination", "Choose a server or a fallback rule.", Notification.Type.ERROR);
                return;
            }
            if (!validFallback(fallback)) {
                new Notification("Invalid Fallback", "Select another fallback to avoid a missing rule or loop.", Notification.Type.ERROR);
                return;
            }
            Map<String, Integer> values = new LinkedHashMap<>();
            for (String node : selected) {
                if (!targets.containsKey(node)) {
                    new Notification("Server Unavailable", "Remove the missing server from this rule.", Notification.Type.ERROR);
                    return;
                }
                int weight = weight(node);
                if (strategy == RoutingStrategy.WEIGHTED && weight == 0) {
                    new Notification("Invalid Weight", "Use a weight between 1 and 10000 for " + target(node).name() + ".", Notification.Type.ERROR);
                    return;
                }
                if (weight > 0 && (strategy == RoutingStrategy.WEIGHTED || weights.containsKey(node))) values.put(node, weight);
            }
            Set<String> addresses = Arrays.stream(hosts.getText().split(",")).map(String::trim).filter(host -> !host.isBlank())
                    .map(host -> host.toLowerCase(Locale.ROOT)).collect(Collectors.toCollection(LinkedHashSet::new));
            for (RoutingGroup rule : groups) {
                if (!rule.id().equals(id) && rule.forcedHosts().stream().anyMatch(host -> addresses.contains(host.toLowerCase(Locale.ROOT)))) {
                    new Notification("Address In Use", "A join address already belongs to " + rule.name() + ".", Notification.Type.ERROR);
                    return;
                }
            }
            commit(new RoutingGroup(id, name.getText(), strategy, selected, values, fallback, addresses, permission.getText()));
        }

        private void commit(RoutingGroup updated) {
            List<RoutingGroup> draft = new ArrayList<>(groups);
            int index = original == null ? -1 : draft.indexOf(original);
            if (original == null ? rules.containsKey(id) : index < 0) {
                new Notification("Join Rule Changed", "Reopen the rule to edit the latest version.", Notification.Type.ERROR);
                return;
            }
            if (updated.equals(original)) {
                closeEditor();
                return;
            }
            if (original == null) draft.add(updated);
            else draft.set(index, updated);
            editor = null;
            change.accept(List.copyOf(draft));
            syncSearch();
            container.resetScroll();
        }
    }
}
