#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D DrawSampler, PointerSampler, PreviousSampler, ClockSampler, ReadySampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:clock.glsl>
layout(location = 0) out vec4 fragColor;

const uint terminal = 1u;
const uint files = 2u;
const uint folder = 3u;
const uint world = 5u;

uint previous(int field) {
    return scrollWord(texelFetch(PreviousSampler, ivec2(field, 0), 0));
}

vec2 position(int at) {
    return vec2(uintBitsToFloat(scrollDraw(at)), uintBitsToFloat(scrollDraw(at + 1)));
}

bool hit(vec2 point, int at) {
    return all(greaterThanEqual(point, position(at))) && all(lessThan(point, position(at + 2)));
}

void main() {
    fragColor = vec4(0);
    if (scrollDraw(0) != 0x315352u) return;
    bool enabled = (scrollDraw(2) & 0x00200000u) != 0u;
    int table = enabled ? int(scrollDraw(9)) : 0;
    int buttonTable = int(scrollDraw(6));
    uint session = enabled ? scrollDraw(table) : buttonTable == 0 ? previous(0) & 0x7fffffffu : scrollDraw(buttonTable + 1);
    uint view = enabled ? scrollDraw(table + 1) : 0u;
    uint viewKey = view == folder ? scrollDraw(table + 11) : 0u;
    uint ack = buttonTable == 0 ? 0u : scrollDraw(buttonTable + 2);
    vec3 pointer = texelFetch(PointerSampler, ivec2(1, 0), 0).rgb;
    bool valid = enabled && pointer.r > 0.5 && pointer.b < 0.5;
    bool same = (previous(0) & 0x7fffffffu) == session;
    bool wasHeld = same ? (previous(0) >> 31u) != 0u : (ack & 1u) != 0u;
    bool held = valid ? (int(round(pointer.g * 255.0)) & 1) != 0 : wasHeld;
    uint now = clientNow(ClockSampler);
    bool sameView = same && view == previous(4) && viewKey == previous(9);
    uint displayed = sameView ? previous(3) : 0u;
    uint displayedKey = sameView ? previous(11) : 0u;
    uint since = sameView ? previous(1) : 0u;
    uint serial = sameView ? previous(2) : ack;
    uint rootCache = same ? previous(6) : 0u;
    uint filesCache = same ? previous(7) : 0u;
    uint filesCacheKey = same ? previous(10) : 0u;
    uint viewAt = sameView ? previous(5) : now;
    uint age = now - (since - 1u);
    bool acknowledged = int(ack - serial) > 0;
    uint rollback = displayed == world ? 1280u : 10240u;
    if (since != 0u && (age >= 51200u || acknowledged && age >= rollback)) since = 0u;
    if (valid && held && !wasHeld && since == 0u) {
        uvec4 bytes = uvec4(round(texelFetch(PointerSampler, ivec2(0), 0) * 255.0));
        vec2 point = vec2((bytes.r << 8u) | bytes.g, (bytes.b << 8u) | bytes.a);
        if (hit(point, table + 3)) {
            displayed = scrollDraw(table + 2);
            displayedKey = displayed == folder ? scrollDraw(table + 12) : 0u;
        } else {
            displayed = hit(point, table + 7) ? files : 0u;
            displayedKey = 0u;
        }
        if (displayed != 0u) {
            since = now + 1u;
            serial = ack;
        }
    }
    if (!valid || since == 0u) {
        since = 0u;
        displayed = 0u;
    }
    bool ready = texelFetch(ReadySampler, ivec2(1,0), 0).r > 0.0;
    uint capture = 0u;
    if (valid && displayed == 0u && now - viewAt >= 1536u) {
        if (view == terminal && (rootCache == 0u || ready)) {
            rootCache = terminal;
            capture = terminal;
        } else if ((view == files || view == folder) && (filesCache != view || filesCacheKey != viewKey || ready)) {
            filesCache = view;
            filesCacheKey = viewKey;
            capture = view;
        }
    }
    int field = int(gl_FragCoord.x);
    uint value = field == 0 ? session | (uint(held) << 31u) : field == 1 ? since : field == 2 ? serial :
                 field == 3 ? displayed : field == 4 ? view : field == 5 ? viewAt : field == 6 ? rootCache :
                 field == 7 ? filesCache : field == 8 ? capture : field == 9 ? viewKey : field == 10 ? filesCacheKey : displayedKey;
    fragColor = scrollBytes(value);
}
