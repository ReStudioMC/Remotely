package redxax.oxy.remotely.ui.settings.controllers;

import restudio.rescreen.platform.Async;

import java.math.BigDecimal;
import java.util.List;
import java.util.Locale;
import java.util.HashSet;
import java.util.Set;
import java.util.function.Consumer;

public interface ServerLiveSettingsProvider {
    String status();

    boolean connected();

    void connect();

    default Object recoveryKey() { return this; }

    enum Capability { GAME_RULES, LIVE_SETTINGS }

    enum Status { AVAILABLE, LOADING, UNAVAILABLE }

    record Availability(Status status, String reason) {
        public Availability {
            if (status == null) throw new IllegalArgumentException("Availability Status Is Required");
            reason = reason == null ? "" : reason;
        }

        public boolean available() { return status == Status.AVAILABLE; }
    }

    default Availability availability(Capability capability) { return new Availability(Status.UNAVAILABLE, status()); }

    default ServerLiveSettingsProvider scope(Capability capability) { return this; }

    default Lease lease() { return Lease.NONE; }

    interface Lease {
        Lease NONE = () -> false;
        boolean current();
    }

    Subscription listenState(Runnable listener);

    Subscription listenStatus(Consumer<String> listener);

    Async<List<GameRuleValue>> gameRules();

    default Async<List<GameRuleValue>> gameRules(Lease expected) {
        return Async.failed(new IllegalStateException("Game Rule Admission Is Unavailable"));
    }

    Async<Void> setGameRule(String name, String value);

    default Async<Void> setGameRule(String name, String value, Lease expected) {
        return Async.failed(new IllegalStateException("Game Rule Admission Is Unavailable"));
    }

    Async<List<LiveSettingValue>> liveSettings();

    default Async<List<LiveSettingValue>> liveSettings(Lease expected) {
        return Async.failed(new IllegalStateException("Live Setting Admission Is Unavailable"));
    }

    Async<Void> setLiveSetting(LiveSettingValue setting, String value);

    default Async<Void> setLiveSetting(LiveSettingValue setting, String value, Lease expected) {
        return Async.failed(new IllegalStateException("Live Setting Admission Is Unavailable"));
    }

    enum Kind { BOOLEAN, INTEGER, DECIMAL, TEXT, CHOICE }

    record Choice(String name, String value) {
        public Choice {
            if (name == null || value == null || name.length() > 256 || value.length() > 8192) throw new IllegalArgumentException("Setting Choice Is Invalid");
        }
    }

    record ValueSchema(Kind kind, List<Choice> choices, BigDecimal minimum, BigDecimal maximum) {
        public ValueSchema {
            if (kind == null || choices == null || choices.size() > 128) throw new IllegalArgumentException("Setting Schema Is Invalid");
            choices = List.copyOf(choices);
            Set<String> values = new HashSet<>();
            for (Choice choice : choices) if (!values.add(choice.value())) throw new IllegalArgumentException("Setting Choices Are Duplicated");
            if ((kind == Kind.CHOICE) != !choices.isEmpty()) throw new IllegalArgumentException("Setting Choices Are Invalid");
            if (minimum != null && !bounded(minimum) || maximum != null && !bounded(maximum)
                    || minimum != null && maximum != null && minimum.compareTo(maximum) > 0) throw new IllegalArgumentException("Setting Range Is Invalid");
            if ((minimum != null || maximum != null) && kind != Kind.INTEGER && kind != Kind.DECIMAL) throw new IllegalArgumentException("Setting Range Is Invalid");
        }

        public static ValueSchema of(String type) {
            String normalized = type == null ? "" : type.strip().toLowerCase(Locale.ROOT).replace("java.lang.", "");
            Kind kind = switch (normalized) {
                case "boolean", "bool" -> Kind.BOOLEAN;
                case "integer", "int", "long", "short", "byte" -> Kind.INTEGER;
                case "decimal", "number", "double", "float" -> Kind.DECIMAL;
                default -> Kind.TEXT;
            };
            return new ValueSchema(kind, List.of(), null, null);
        }

        public static BigDecimal number(String value) {
            if (value == null || value.length() > 128) throw new IllegalArgumentException("Setting Number Is Invalid");
            try {
                BigDecimal number = new BigDecimal(value);
                if (!bounded(number)) throw new IllegalArgumentException("Setting Number Is Invalid");
                return number;
            } catch (NumberFormatException invalid) { throw new IllegalArgumentException("Setting Number Is Invalid"); }
        }

        private static boolean bounded(BigDecimal number) {
            return number.precision() <= 64 && number.scale() >= -64 && number.scale() <= 64;
        }

        public String error(String value) {
            if (value == null || value.length() > 8192) return "Value Is Too Long";
            if (kind == Kind.BOOLEAN && !value.equals("true") && !value.equals("false")) return "Choose True Or False";
            if (kind == Kind.CHOICE && choices.stream().noneMatch(choice -> choice.value().equals(value))) return "Choose A Listed Value";
            if (kind == Kind.INTEGER || kind == Kind.DECIMAL) {
                BigDecimal number;
                try {
                    if (kind == Kind.INTEGER) Long.parseLong(value);
                    number = number(value);
                } catch (IllegalArgumentException invalid) { return kind == Kind.INTEGER ? "Enter A Whole Number" : "Enter A Number"; }
                if (minimum != null && number.compareTo(minimum) < 0) return "Minimum Value Is " + minimum.toPlainString();
                if (maximum != null && number.compareTo(maximum) > 0) return "Maximum Value Is " + maximum.toPlainString();
            }
            return null;
        }
    }

    static String label(String key) {
        if (key == null || key.isBlank()) return "Setting";
        StringBuilder label = new StringBuilder();
        for (String word : key.replaceAll("([a-z0-9])([A-Z])", "$1 $2").replace('_', ' ').replace('-', ' ').split("\\s+")) {
            if (!word.isEmpty()) {
                if (!label.isEmpty()) label.append(' ');
                label.append(Character.toUpperCase(word.charAt(0))).append(word.substring(1));
            }
        }
        return label.toString();
    }

    record GameRuleValue(String name, String value, String type, ValueSchema schema) {
        public GameRuleValue {
            if (name == null || name.isBlank() || name.length() > 256 || value == null || value.length() > 8192 || schema == null) throw new IllegalArgumentException("Game Rule Is Invalid");
        }

        public GameRuleValue(String name, String value, String type) { this(name, value, type, ValueSchema.of(type)); }
    }

    record LiveSettingValue(Object key, String id, String name, String description, String value, String type, ValueSchema schema) {
        public LiveSettingValue {
            if (id == null || id.isBlank() || id.length() > 256 || name == null || name.length() > 256 || description == null || description.length() > 4096
                    || value == null || value.length() > 8192 || schema == null) throw new IllegalArgumentException("Live Setting Is Invalid");
        }

        public LiveSettingValue(Object key, String name, String description, String value, String type) {
            this(key, name, name, description, value, type, ValueSchema.of(type));
        }
    }

    interface Subscription extends AutoCloseable {
        Subscription NONE = () -> {};

        @Override
        void close();
    }
}
