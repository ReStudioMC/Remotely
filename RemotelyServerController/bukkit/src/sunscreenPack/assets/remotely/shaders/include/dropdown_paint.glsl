#include <remotely:dropdown_wire.glsl>

void dropdownPaint(int run, vec2 point, inout vec4 color) {
    if (run <= 0) return;
    uint block = scrollCell(run, ivec2(floor(point / vec2(16, 8))));
    int refs = int(block & 65535u);
    int count = int(block >> 16u);
    for (int i = 0; i < count; i++) {
        int command = int(scrollDraw(refs + (i >> 1)) >> uint((i & 1) * 16) & 65535u);
        quad(point, command + 1, scrollDraw(command), color);
    }
}

vec4 dropdownOver(vec4 dst, vec4 src) {
    return vec4(mix(dst.rgb, src.rgb, src.a), src.a + dst.a * (1.0 - src.a));
}

vec2 dropdownPoint(int row, vec2 point, float shift) {
    float elevation = uintBitsToFloat(dropdownState(DropdownSampler, 18, row));
    return point + vec2(0, shift - elevation);
}

vec4 localDropdowns(vec4 color, vec2 screenPoint) {
    int table = dropdownTable();
    if (table == 0) return color;
    int count = min(int(scrollDraw(table)), textureSize(DropdownSampler, 0).y);
    for (int row = 0; row < count; row++) {
        int at = dropdownAddress(table, row);
        float shift = uintBitsToFloat(dropdownState(DropdownSampler, 17, row));
        if (!dropdownHeaderVisible(at, shift)) continue;
        vec2 point = dropdownPoint(row, screenPoint, shift);
        float phase = uintBitsToFloat(dropdownState(DropdownSampler, 4, row));
        bool above = (scrollDraw(at + 1) & 1u) != 0u;
        vec2 unit = vec2(dropdownNumber(at + 36), dropdownNumber(at + 37));
        vec2 pivot = vec2(dropdownNumber(at + 32), dropdownNumber(at + 33));
        if (dropdownHeaderHit(at, screenPoint, shift) && all(lessThanEqual(abs(point - pivot), unit * 10.0))) {
            float angle = phase * (above ? 1.570796327 : -1.570796327);
            float c = cos(angle), s = sin(angle);
            vec2 source = pivot + (mat2(c, s, -s, c) * ((point - pivot) / unit)) * unit;
            dropdownPaint(int(scrollDraw(at + 31)), source, color);
        }
    }
    for (int row = 0; row < count; row++) {
        float phase = uintBitsToFloat(dropdownState(DropdownSampler, 4, row));
        if (phase <= 0.01) continue;
        int at = dropdownAddress(table, row);
        float shift = uintBitsToFloat(dropdownState(DropdownSampler, 17, row));
        if (!dropdownHeaderVisible(at, shift)) continue;
        vec2 point = dropdownPoint(row, screenPoint, shift);
        bool above = (scrollDraw(at + 1) & 1u) != 0u;
        vec2 unit = vec2(dropdownNumber(at + 36), dropdownNumber(at + 37));
        vec4 full = dropdownBounds(at + 6);
        vec4 panel = dropdownPanel(at, phase);
        float visible = full.w - full.y;
        float shown = panel.w - panel.y;
        vec4 shellMargins = vec4(-unit.x, -unit.y, unit.x, above ? 0.0 : 4.0 * unit.y);
        if (shown < unit.y || !dropdownInside(point, panel + shellMargins)) continue;
        float paintTop = dropdownNumber(at + 38);
        vec2 source = point;
        if (above) source.y = paintTop + point.y - panel.y;
        else {
            float y = (point.y - panel.y) * (shown + unit.y) / (visible * phase + unit.y);
            source.y = paintTop + y + (y >= shown ? visible - shown : 0.0);
        }
        dropdownPaint(int(scrollDraw(at + 22)), source, color);

        if (!dropdownInside(point, vec4(panel.xy + vec2(unit.x, above ? unit.y : 0.0), panel.zw))) continue;
        float right = dropdownNumber(at + 10);
        float line = dropdownNumber(at + 11);
        float offset = uintBitsToFloat(dropdownState(DropdownSampler, 5, row));
        float regionY = point.y - full.y + offset;
        int option = int(floor(regionY / line));
        int index = option - int(scrollDraw(at + 13));
        if (point.x < right && index >= 0 && index < int(scrollDraw(at + 14))) {
            int paintAddress = at + 42 + index * 3;
            vec2 samplePoint = vec2(point.x, paintTop + mod(regionY, line));
            vec4 idle = color;
            dropdownPaint(int(scrollDraw(paintAddress)), samplePoint, idle);
            int hovered = int(dropdownState(DropdownSampler, 9, row));
            float hover = hovered == option ? uintBitsToFloat(dropdownState(DropdownSampler, 10, row))
                    : int(dropdownState(DropdownSampler, 13, row)) == option ? uintBitsToFloat(dropdownState(DropdownSampler, 14, row)) : 0.0;
            if (hover > 0.0) {
                vec4 hot = color;
                dropdownPaint(int(scrollDraw(paintAddress + 1)), samplePoint, hot);
                idle = mix(idle, hot, hover);
            }
            if (hovered == option && samplePoint.y >= paintTop + line - 2.0 * unit.y && samplePoint.y < paintTop + line - unit.y) {
                float start = dropdownNumber(at + 34);
                float width = dropdownNumber(at + 35) * uintBitsToFloat(dropdownState(DropdownSampler, 16, row));
                if (point.x >= start && point.x < start + width) idle = dropdownOver(idle, dataColor(paintAddress + 2));
            }
            float total = float(scrollDraw(at + 12)) * line;
            float fadeHeight = min(16.0, floor(max(0.0, shown / unit.y - 1.0) * 0.5)) * unit.y;
            float start = round(clamp(offset / (4.0 * unit.y), 0.0, 1.0) * 255.0) / 255.0;
            float end = round(clamp((total - visible - offset) / (4.0 * unit.y), 0.0, 1.0) * 255.0) / 255.0;
            float top = max(0.0, 1.0 - (point.y - panel.y) / max(fadeHeight, unit.y));
            float bottom = max(0.0, 1.0 - (panel.w - point.y) / max(fadeHeight, unit.y));
            vec4 backdrop = dataColor(at + 21);
            backdrop.a = fadeHeight > 0.0 ? max(start * top, end * bottom) : 0.0;
            color = dropdownOver(idle, backdrop);
        } else {
            vec4 track = dropdownTrack(at, panel);
            DropdownThumb thumb = dropdownThumb(at, track, offset);
            vec4 bounds = vec4(track.x, thumb.top, track.z, thumb.top + thumb.height);
            float total = float(scrollDraw(at + 12)) * line;
            if (total > visible && dropdownInside(point, bounds)) {
                bool edge = !dropdownInside(point, bounds + vec4(unit, -unit));
                int appearance = at + 24 + int(edge);
                int activeAppearance = appearance + ((dropdownState(DropdownSampler, 3, row) & 4u) == 0u ? 2 : 4);
                float blend = uintBitsToFloat(dropdownState(DropdownSampler, 15, row));
                color = dropdownOver(color, mix(dataColor(appearance), dataColor(activeAppearance), blend));
            }
        }
    }
    return color;
}
