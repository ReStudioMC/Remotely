package redxax.oxy.remotely.ui.widgets.management;

import restudio.rescreen.platform.IDrawContext;
import restudio.rescreen.platform.ITextRenderer;
import restudio.rescreen.platform.input.ReKey;
import restudio.rescreen.platform.input.ReKeyEvent;
import restudio.rescreen.platform.input.ReTextInputEvent;
import restudio.rescreen.render.FrameSchedule;
import restudio.rescreen.render.TextRenderer;
import restudio.rescreen.ui.core.ScrollController;
import restudio.rescreen.ui.text.TextController;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

final class PlayerControlChat {
    private final Consumer<String> send;
    private final TextController input = new TextController();
    private final ScrollController scroll = new ScrollController();
    private final List<String> history = new ArrayList<>();
    private boolean active;
    private ReKey opening;
    private String draft = "";
    private int index;
    private String measured;
    private long metrics;
    private int start, end, left, right, length;

    PlayerControlChat(Consumer<String> send) {
        this.send = send;
        input.setMaxLength(256);
        input.setCharacterFilter(c -> c != '§');
        input.setOnChange(this::checkUnicode);
        input.setOnSubmit(this::submit);
        input.setOnCancel(this::close);
    }

    boolean active() { return active; }

    boolean key(ReKeyEvent event) {
        ReKey key = event.key();
        if (!active) {
            if (event.action() != ReKeyEvent.Action.PRESSED || event.repeat() || key != ReKey.T && key != ReKey.SLASH
                    || event.modifiers().control() || event.modifiers().alt() || event.modifiers().superKey()) return false;
            active = true;
            opening = key;
            index = history.size();
            replace(key == ReKey.SLASH ? "/" : "");
            input.caret().reset();
            return true;
        }
        if (event.action() == ReKeyEvent.Action.RELEASED) {
            if (opening == key) opening = null;
            return true;
        }
        opening = null;
        if (key == ReKey.UP || key == ReKey.DOWN) {
            int next = Math.clamp(index + (key == ReKey.UP ? -1 : 1), 0, history.size());
            if (next != index) {
                if (index == history.size()) draft = input.getText();
                index = next;
                replace(index == history.size() ? draft : history.get(index));
            }
        } else {
            input.handleKeyPressed(event);
            int cursor = input.getCursor();
            if (cursor < input.getText().length() && Character.isLowSurrogate(input.getText().charAt(cursor))) {
                int next = key == ReKey.LEFT ? cursor - 1 : cursor + 1;
                if (event.modifiers().shift()) input.setCursorWithSelection(next);
                else input.setCursor(next);
            }
        }
        return true;
    }

    boolean textInput(ReTextInputEvent event) {
        if (!active) return false;
        ReKey trigger = opening;
        opening = null;
        if (trigger == ReKey.T && event.text().equalsIgnoreCase("t")
                || trigger == ReKey.SLASH && (event.text().equals("/") || event.text().equals("?"))) return true;
        input.handleTextInput(event);
        return true;
    }

    private void replace(String text) {
        input.setText(text);
        input.setCursor(text.length());
    }

    private void checkUnicode() {
        String text = input.getText();
        int cursor = input.getCursor();
        for (int i = 0; i < text.length();) {
            int code = text.codePointAt(i);
            if (code >= Character.MIN_SURROGATE && code <= Character.MAX_SURROGATE) {
                text = text.substring(0, i) + text.substring(i + 1);
                if (i < cursor) cursor--;
            } else i += Character.charCount(code);
        }
        if (text != input.getText()) {
            input.setText(text);
            input.setCursor(cursor);
        }
    }

    private void submit() {
        String text = input.getText().strip();
        close();
        if (text.isEmpty() || text.equals("/")) return;
        if (history.isEmpty() || !history.getLast().equals(text)) {
            history.add(text);
            if (history.size() > 100) history.removeFirst();
        }
        send.accept(text);
    }

    void close() {
        if (!active) return;
        active = false;
        opening = null;
        draft = "";
        measured = null;
        input.clear();
        scroll.snap(0);
        FrameSchedule.request();
    }

    void clear() {
        close();
        history.clear();
    }

    void draw(IDrawContext context, int x, int y, int width, int height) {
        if (!active || width <= 12 || height < 16) return;
        int bottom = y + height - 2;
        int top = bottom - ITextRenderer.fontHeight - 4;
        context.fill(x + 2, top, x + width - 2, bottom, 0xA0000000);
        String text = input.getText();
        long revision = TextRenderer.metricsRevision();
        if (measured != text || metrics != revision || start != input.getSelectionStart() || end != input.getSelectionEnd()) {
            measured = text;
            metrics = revision;
            start = input.getSelectionStart();
            end = input.getSelectionEnd();
            length = TextRenderer.tr.getWidth(text);
            left = start == text.length() ? length : TextRenderer.tr.getWidth(text.substring(0, start));
            right = start == end ? left : end == text.length() ? length : TextRenderer.tr.getWidth(text.substring(0, end));
        }
        int cursor = input.getCursor() == start ? left : right;
        scroll.setExtent(length + 2, width - 10);
        scroll.reveal(cursor, cursor + 2);
        if (scroll.target() != scroll.offset()) scroll.snap(scroll.target());
        int origin = x + 5 - Math.round(scroll.offset());
        context.pushScissorState();
        try {
            context.enableScissor(x + 5, top, x + width - 5, bottom);
            context.drawText(text, origin, top + 2, 0xFFFFFFFF, true);
            if (start != end) context.drawInvertedRect(origin + left, top + 1, origin + right, bottom - 1);
            input.caret().update(true, cursor, 0, bottom - top - 2, true);
            input.caret().draw(context, origin, top + 1, 0xFFFFFFFF);
        } finally {
            context.popScissorState();
        }
    }
}
