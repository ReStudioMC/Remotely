#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D DrawSampler;
uniform sampler2D DirtySampler;
uniform sampler2D OldSampler;
uniform sampler2D NewSampler;
uniform sampler2D MotionSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:paint_gate.glsl>
#include <remotely:motion.glsl>
#include <remotely:text_dirty.glsl>
#include <remotely:area_wire.glsl>

layout(location = 0) out vec4 fragColor;

struct Selection {
    ivec2 previous;
    ivec2 current;
    bool previousHint;
    bool currentHint;
    bool motion;
    bool area;
};

bool changedGate(uint gate, Selection selection) {
    bool visible = paintVisible(gate, selection.current, selection.currentHint);
    if (visible != paintVisible(gate, selection.previous, selection.previousHint)) return true;
    if ((gate & 3u) == 3u && (int(gate >> 2u) == selection.current.x) != (int(gate >> 2u) == selection.previous.x)) return true;
    return visible && selection.motion && ((gate & 3u) == 3u || (gate & 3u) == 2u) && motionWord(MotionSampler, motionRank(int(gate >> 2u)), 3) >= 65536u;
}

bool changedRow(int gate) {
    int row = gate & 65535;
    return rowSelected(row, OldSampler, 268) != rowSelected(row, NewSampler, 268) || rowFocused(row, OldSampler, 268) != rowFocused(row, NewSampler, 268);
}

bool boxTouches(vec4 box, vec2 lo, vec2 hi) {
    return all(greaterThan(box.zw, box.xy)) && all(lessThan(lo, box.zw)) && all(greaterThan(hi, box.xy));
}

bool changedRun(int run, int scope, vec2 tileLo, vec2 tileHi, Selection selection) {
    int entry = scrollEntry(int(scrollDraw(5)), scope);
    vec2 lo = max(tileLo, vec2(uintBitsToFloat(scrollDraw(entry + 1)), uintBitsToFloat(scrollDraw(entry + 2))));
    vec2 hi = min(tileHi, vec2(uintBitsToFloat(scrollDraw(entry + 3)), uintBitsToFloat(scrollDraw(entry + 4))));
    if (any(greaterThanEqual(lo, hi))) return false;
    vec2 shift = scrollDisplacement(NewSampler, entry, scope, 2);
    ivec2 origin = ivec2(scrollDraw(run + 2), scrollDraw(run + 3));
    ivec2 end = origin + ivec2(scrollDraw(run + 4), scrollDraw(run + 5));
    ivec2 first = max(origin, ivec2(floor((lo + shift) / vec2(16, 8))));
    ivec2 last = min(end, ivec2(ceil((hi + shift) / vec2(16, 8))));
    for (int y = first.y; y < last.y; y++) {
        for (int x = first.x; x < last.x; x++) {
            uint cell = scrollCell(run, ivec2(x, y));
            int list = int(cell & 65535u);
            int count = int(cell >> 16u);
            uint refs = 0u;
            for (int i = 0; i < count; i++) {
                if ((i & 1) == 0) refs = scrollDraw(list + i / 2);
                int child = int(refs & 65535u);
                refs >>= 16u;
                uint header = scrollDraw(child++);
                if ((header & 1024u) != 0u && changedGate(scrollDraw(child++), selection)) return true;
                if (selection.area && (header & 32768u) != 0u && changedRow(int(scrollDraw(child + int((header & 2048u) != 0u))))) return true;
            }
        }
    }
    return false;
}

void main() {
    vec4 damage = texelFetch(DirtySampler, ivec2(0), 0);
    bvec3 dirty = greaterThan(damage.rgb, vec3(0));
    int temporal = int(round(damage.a * 255.0));
    bool timed = (temporal & 16) != 0;
    bool motion = (temporal & 8) != 0;
    bool area = (temporal & 32) != 0;
    bool entrance = (temporal & 64) != 0;
    bool orbit = (temporal & 128) != 0;
    bool text = (temporal & 3) != 0;
    fragColor = vec4(float(dirty.r));
    if (dirty.r || (!any(dirty.gb) && !motion && !text && !timed && !area && !entrance && !orbit)) return;
    uint viewport = scrollDraw(1);
    int tile = int(scrollDraw(2) & 0x1ffffu);
    if (tile < 32 || tile > 65536) return;
    ivec2 grid = (ivec2(viewport & 65535u, viewport >> 16u) + tile - 1) / tile;
    int bin = int(gl_FragCoord.x) + 32 * int(gl_FragCoord.y);
    int directory = int(scrollDraw(3));
    if (bin >= grid.x * grid.y || directory < 4 || directory + bin >= 65536) return;
    int at = int(scrollDraw(directory + bin));
    if (at <= directory + bin || at >= 65536) return;
    uint flags = scrollDraw(at++);
    if (orbit && (flags & 0x02000000u) != 0u) { fragColor = vec4(1); return; }
    if (entrance && (flags & 0x04000000u) != 0u) { fragColor = vec4(1); return; }
    if ((flags & 0x80000000u) == 0u || !((dirty.g || motion) && (flags & 0x40000000u) != 0u || dirty.b && (flags & 0x20000000u) != 0u || (text || area) && (flags & 0x10000000u) != 0u || timed && (flags & 0x08000000u) != 0u)) return;
    int count = int(flags & 65535u);
    if (count > directory / 3 || count > (65535 - at) * 2) return;
    at++;
    Selection selection = Selection(paintSelection(texelFetch(OldSampler, ivec2(1, 0), 0)), paintSelection(texelFetch(NewSampler, ivec2(1, 0), 0)),
        texelFetch(OldSampler, ivec2(2, 0), 0).r > 0.5, texelFetch(NewSampler, ivec2(2, 0), 0).r > 0.5, motion, area);
    vec2 lo = vec2(ivec2(bin % grid.x, bin / grid.x) * tile);
    uint refs = 0u;
    for (int i = 0; i < count; i++) {
        if ((i & 1) == 0) refs = scrollDraw(at + i / 2);
        int cmd = int(refs & 65535u);
        refs >>= 16u;
        uint header = scrollDraw(cmd++);
        if ((header & 1024u) != 0u) {
            uint gate = scrollDraw(cmd++);
            if (changedGate(gate, selection)) {
                fragColor = vec4(1);
                return;
            }
            if (area && (header & 32768u) != 0u && changedRow(int(scrollDraw(cmd + int((header & 2048u) != 0u))))) { fragColor = vec4(1); return; }
            if (!paintVisible(gate, selection.current, selection.currentHint)) continue;
        }
        int kind = int(header & 15u);
        if (dirty.b && (header & 2048u) != 0u) {
            bool scrollbar = (header & 0x04000000u) != 0u;
            int scope = int(scrollDraw(cmd));
            int scroll = scrollEntry(int(scrollDraw(5)), scope);
            vec2 oldShift = scrollbar ? vec2(scrollSample(OldSampler, 320 + scope, 0), 0.0) : scrollDisplacement(OldSampler, scroll, scope, 2);
            vec2 newShift = scrollbar ? vec2(scrollSample(NewSampler, 320 + scope, 0), 0.0) : scrollDisplacement(NewSampler, scroll, scope, 2);
            if (any(notEqual(oldShift, newShift)) && ((kind != 10 && kind != 11)
                    || textScrolled(cmd + 1, kind, OldSampler, lo, lo + tile, oldShift)
                    || textScrolled(cmd + 1, kind, NewSampler, lo, lo + tile, newShift))) {
                fragColor = vec4(1);
                return;
            }
        }
        if (timed && (kind == 13 || kind == 14)) { fragColor = vec4(1); return; }
        bool marquee = kind == 10 && (header & 65536u) != 0u;
        if (area && marquee) {
            int payload = cmd + int((header & 2048u) != 0u) + int((header & 32768u) != 0u) + int((header & 262144u) != 0u);
            if (boxTouches(areaBox(payload, OldSampler, 268), lo, lo + tile) || boxTouches(areaBox(payload, NewSampler, 268), lo, lo + tile)) {
                fragColor = vec4(1); return;
            }
        }
        if (area && (header & 32768u) != 0u && changedRow(int(scrollDraw(cmd + int((header & 2048u) != 0u))))) {
            fragColor = vec4(1); return;
        }
        if (text && !marquee && (kind == 10 || kind == 11)) {
            bool scrolled = (header & 2048u) != 0u;
            int scope = scrolled ? int(scrollDraw(cmd)) : 0;
            vec2 shift = scrolled ? scrollDisplacement(NewSampler, scrollEntry(int(scrollDraw(5)), scope), scope, 2) : vec2(0.0);
            if (textDirty(cmd + int(scrolled) + int((header & 32768u) != 0u) + int((header & 262144u) != 0u), kind, lo, lo + tile, shift, (temporal & 1) != 0, (temporal & 2) != 0)) { fragColor = vec4(1); return; }
        }
        if ((header & 15u) == 9u && ((dirty.g || motion) && (header & 4096u) != 0u || area && (header & 131072u) != 0u) && changedRun(cmd - 1, int(scrollDraw(cmd)), lo, lo + tile, selection)) {
            fragColor = vec4(1);
            return;
        }
    }
}
