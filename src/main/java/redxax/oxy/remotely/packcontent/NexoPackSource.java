package redxax.oxy.remotely.packcontent;

import restudio.rebase.backend.RemotePath;
import restudio.rescreen.platform.Async;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

final class NexoPackSource implements PackSources.Provider {
    @Override public Async<PackSources.Text> text(PackSources.Files files, RemotePath workspace) {
        NexoGlyphLoader.Files access = new NexoGlyphLoader.Files() {
            @Override public Async<List<NexoGlyphLoader.Entry>> list(RemotePath path) {
                return files.list(path).thenApply(entries -> entries.stream().map(entry -> new NexoGlyphLoader.Entry(entry.path(), entry.directory())).toList());
            }
            @Override public Async<String> read(RemotePath path) { return files.read(path); }
            @Override public Async<Boolean> exists(RemotePath path) { return files.exists(path); }
        };
        return NexoGlyphLoader.load(access, workspace).thenCompose(result -> {
            if (result.root() == null) return Async.completed(null);
            return files.read(result.root().resolve("settings.yml")).exceptionally(ignored -> "").thenApply(settings -> {
                Object name = NexoGlyphConfig.parse(settings).getOrDefault("Glyphs", Map.of()).get("default_font");
                return new NexoPackText(result.glyphs(), name instanceof String font ? font : null, result.diagnostics());
            });
        });
    }
    @Override public Async<PackSources.Source> discover(PackSources.Files files, RemotePath workspace) {
        RemotePath primary = workspace.resolve("plugins/Nexo");
        return files.exists(primary).thenCompose(found -> found ? source(files, workspace, primary)
            : files.exists(workspace.resolve("settings.yml")).thenCompose(direct -> direct ? source(files, workspace, workspace)
                : Async.completed(new PackSources.Source(List.of(), List.of()))));
    }

    private Async<PackSources.Source> source(PackSources.Files files, RemotePath workspace, RemotePath root) {
        return files.read(root.resolve("settings.yml")).exceptionally(ignored -> "").thenApply(text -> {
            List<RemotePath> archives = new ArrayList<>();
            for (String path : outputPaths(text)) {
                if (path.isBlank()) continue;
                RemotePath candidate = workspace.resolve(path);
                if (candidate.startsWith(workspace) && candidate.fileName().endsWith(".zip") && !archives.contains(candidate)) archives.add(candidate);
                if (archives.size() == 7) break;
            }
            RemotePath fallback = root.resolve("pack/pack.zip");
            if (!archives.contains(fallback)) archives.add(fallback);
            return new PackSources.Source(List.of(root.resolve("pack/generated/assets"), root.resolve("pack/assets")), archives);
        });
    }

    static List<String> outputPaths(String text) {
        List<String> result = new ArrayList<>();
        String section = "";
        int packIndent = -1, packChildIndent = -1, generationIndent = -1, generationChildIndent = -1, outputIndent = -1;
        for (String line : text.split("\\r?\\n")) {
            String trimmed = line.strip();
            if (trimmed.isBlank() || trimmed.startsWith("#")) continue;
            int indent = line.length() - line.stripLeading().length();
            if (trimmed.equals("Pack:") && indent == 0) { packIndent = indent; packChildIndent = -1; section = "Pack"; continue; }
            if (!section.equals("Pack")) continue;
            if (indent <= packIndent) { section = ""; continue; }
            if (packChildIndent < 0) packChildIndent = indent;
            if (trimmed.equals("generation:") && indent == packChildIndent) {
                generationIndent = indent;
                generationChildIndent = -1;
                outputIndent = -1;
                continue;
            }
            if (generationIndent < 0 || indent <= generationIndent) { generationIndent = -1; outputIndent = -1; continue; }
            if (generationChildIndent < 0) generationChildIndent = indent;
            if (trimmed.startsWith("output_path:") && indent == generationChildIndent) {
                outputIndent = indent;
                String value = trimmed.substring("output_path:".length()).strip();
                if (!value.isBlank()) {
                    Object paths = NexoGlyphConfig.parse("output:\n  value: " + value).getOrDefault("output", Map.of()).get("value");
                    if (paths instanceof List<?> list) {
                        for (Object path : list) if (path instanceof String name && result.size() < 8) result.add(name);
                    } else if (paths instanceof String path) result.add(path);
                }
            } else if (outputIndent >= 0 && indent > outputIndent && trimmed.startsWith("-")) {
                String value = trimmed.substring(1).strip();
                Object path = NexoGlyphConfig.parse("output:\n  value: " + value).getOrDefault("output", Map.of()).get("value");
                if (path instanceof String name && result.size() < 8) result.add(name);
            } else if (outputIndent >= 0 && indent <= outputIndent) outputIndent = -1;
        }
        return List.copyOf(result);
    }
}
