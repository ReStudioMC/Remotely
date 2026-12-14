package redxax.oxy.remotely.agent.ui;

import restudio.rebase.ui.widgets.editor.CodeEditorWidget;
import restudio.rebase.ui.widgets.editor.EditorDocumentSnapshot;
import restudio.rebase.ui.widgets.editor.plugins.ColorTransformer;
import restudio.rebase.ui.widgets.editor.plugins.SyntaxHighlighter;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffPlugin;
import restudio.rebase.ui.widgets.editor.plugins.impl.DiffSyntaxHighlighter;
import restudio.rebase.ui.widgets.editor.plugins.impl.StandardSyntaxHighlighter;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;

final class AgentToolSyntax implements SyntaxHighlighter, ColorTransformer {
    private static final String PYTHON = "(?:python(?:[23](?:\\.\\d+)?)?|py)(?:\\.exe)?";
    private static final Pattern PIPE = Pattern.compile("^['\"]@\\s*\\|\\s*(?:&\\s*)?(?:.*[/\\\\])?" + PYTHON + "['\"]?(?:\\s.*)?$", Pattern.CASE_INSENSITIVE);
    private static final Pattern HEREDOC = Pattern.compile("\\b" + PYTHON + "\\b[^<]*<<-?\\s*(['\"]?)([A-Za-z_]\\w*)\\1", Pattern.CASE_INSENSITIVE);

    private record Region(int start, String language, SyntaxHighlighter syntax) {}
    private final CodeEditorWidget editor;
    private final EditorDocumentSnapshot document;
    private final Region[] rows;
    private final List<Region> regions = new ArrayList<>();

    AgentToolSyntax(CodeEditorWidget editor) {
        this.editor = editor;
        document = editor.getDocumentSnapshot();
        rows = new Region[document.lineCount()];
    }

    void command(String command, boolean json) {
        String[] source = command.split("\n", -1);
        int start = 0;
        for (int i = 0; i + 2 < source.length; i++) {
            String line = source[i].strip();
            String end;
            boolean pipe = line.endsWith("@'") || line.endsWith("@\"");
            if (pipe) end = line.charAt(line.length() - 1) + "@";
            else {
                if (!line.contains("<<")) continue;
                var match = HEREDOC.matcher(line);
                if (!match.find()) continue;
                end = match.group(2);
            }
            int closing = i + 1;
            while (closing < source.length && !(pipe ? source[closing].strip().startsWith(end) : source[closing].strip().equals(end))) closing++;
            if (closing == source.length) break;
            if (pipe && !PIPE.matcher(source[closing].strip()).matches()) {
                i = closing;
                continue;
            }
            add(start, i + 1, "shell", new StandardSyntaxHighlighter());
            add(i + 1, closing, "python", new StandardSyntaxHighlighter());
            start = closing;
            i = closing;
        }
        add(start, source.length, "shell", new StandardSyntaxHighlighter());
        if (json) add(source.length + 1, rows.length, "json", new StandardSyntaxHighlighter());
    }

    void changes(Map<Integer, String> languages, Map<Integer, DiffPlugin.LineType> lines) {
        int start = 0;
        for (int end = 1; end <= rows.length; end++) {
            if (end != rows.length && !languages.containsKey(end)) continue;
            Map<Integer, DiffPlugin.LineType> types = new HashMap<>();
            for (int line = start; line < end; line++) {
                DiffPlugin.LineType type = lines.get(line);
                if (type != null) types.put(line - start, type);
            }
            DiffSyntaxHighlighter syntax = new DiffSyntaxHighlighter();
            syntax.setLineTypes(types);
            add(start, end, languages.getOrDefault(start, "plain"), syntax);
            start = end;
        }
    }

    private void add(int start, int end, String language, SyntaxHighlighter syntax) {
        end = Math.min(end, rows.length);
        if (start >= end) return;
        Region region = new Region(start, language, syntax);
        regions.add(region);
        Arrays.fill(rows, start, end, region);
        syntax.onAttach(editor);
        syntax.onLanguageChanged(language);
        syntax.onDocumentChanged(EditorDocumentSnapshot.fromLines(document.revision(), document.lines().subList(start, end)));
    }

    @Override public void onRemoved() {
        for (Region region : regions) region.syntax().onRemoved();
    }

    @Override public List<ColorSpan> highlight(String line, int index, String language) {
        Region region = index < 0 || index >= rows.length ? null : rows[index];
        return region == null ? List.of() : region.syntax().highlight(line, index - region.start(), region.language());
    }

    @Override public void transformColors(String line, int index, int[] colors) {
        transformColors(line, index, 0, colors);
    }

    @Override public void transformColors(String line, int index, int column, int[] colors) {
        Region region = index < 0 || index >= rows.length ? null : rows[index];
        if (region != null && region.syntax() instanceof ColorTransformer transformer) {
            transformer.transformColors(line, index - region.start(), column, colors);
        }
    }
}
