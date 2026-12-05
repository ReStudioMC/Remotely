#version 330
#extension GL_ARB_separate_shader_objects : require
uniform sampler2D ClockSampler;

uniform sampler2D DrawSampler;
uniform sampler2D HoverSampler;
uniform sampler2D PreviousSampler;
uniform sampler2D ManifestSampler;
#include <remotely:scroll_wire.glsl>
#include <remotely:motion.glsl>
layout(location = 0) out vec4 fragColor;

int previousRank(uint identity, int rank, int count) {
    if (rank <= count && motionWord(PreviousSampler, rank, 0) == identity) return rank;
    int lo = 1, hi = count;
    while (lo <= hi) {
        int mid = (lo + hi) / 2;
        uint key = motionWord(PreviousSampler, mid, 0);
        if (key == identity) return mid;
        if (key < identity) lo = mid + 1;
        else hi = mid - 1;
    }
    return 0;
}

void main() {
    fragColor = vec4(0);
    ivec2 pixel = ivec2(gl_FragCoord.xy);
    int rank = pixel.x + (pixel.y / 4) * 256;
    int channel = pixel.y & 3;
    uint flags = scrollDraw(2);
    if ((flags & 0x10000000u) == 0u || scrollDraw(0) != 0x315352u) return;
    int table = int(scrollDraw(4)), count = int(scrollDraw(table));
    uint session = scrollWord(texelFetch(ManifestSampler, ivec2(0), 0));
    uint now = clientNow(ClockSampler);
    if (rank == 0) {
        fragColor = scrollBytes(channel == 0 ? session : channel == 1 ? uint(count) : channel == 2 ? now : 0u);
        return;
    }
    if (rank > count) return;
    int stride = (flags & 0x40000000u) != 0u ? 8 : 7;
    int metadata = motionTable(table, count, stride);
    int group = int(scrollDraw(metadata + (rank - 1) * 10 + 1));
    uint identity = scrollDraw(table + 1 + (group - 1) * stride);
    if (channel == 0) { fragColor = scrollBytes(identity); return; }
    int previous = motionWord(PreviousSampler, 0, 0) == session ? previousRank(identity, rank, int(motionWord(PreviousSampler, 0, 1))) : 0;
    vec4 old = previous == 0 ? vec4(0) : vec4(motionPair(motionWord(PreviousSampler, previous, 1)), motionPair(motionWord(PreviousSampler, previous, 2)));
    uint selected = scrollWord(texelFetch(HoverSampler, ivec2(0), 0)) & 65535u;
    float target = group == int(selected) ? 1.0 : 0.0;
    int record = metadata + (group - 1) * 10;
    float color = uintBitsToFloat(scrollDraw(record + 3));
    float movement = uintBitsToFloat(scrollDraw(record + 2));
    float dt = min(0.1, float(now - motionWord(PreviousSampler, 0, 2)) / 5120.0);
    vec4 rates = vec4(color, color * 0.8, color * 0.5, movement);
    vec4 progress = mix(old, vec4(target), mix(vec4(1), min(rates * dt, vec4(1)), greaterThan(rates, vec4(0))));
    progress = mix(progress, vec4(target), lessThan(abs(progress - target), vec4(.009, .009, .009, .0005)));
    uvec4 packedValue = uvec4(round(progress * 65535.0));
    float oldHint = previous == 0 ? 0.0 : float(motionWord(PreviousSampler, previous, 3) & 65535u) / 65535.0;
    bool showHint = target > 0.0 && scrollDraw(record + 7) != 0u && texelFetch(HoverSampler, ivec2(3, 0), 0).r > 0.5;
    float expansion = uintBitsToFloat(scrollDraw(record + 4));
    float hint = showHint ? mix(oldHint, 1.0, expansion > 0.0 ? min(1.0, expansion * dt) : 1.0) : 0.0;
    if (1.0 - hint < .0005) hint = 1.0;
    uint hp = uint(round(hint * 65535.0));
    if (channel == 1) fragColor = scrollBytes(packedValue.x | (packedValue.y << 16u));
    else if (channel == 2) fragColor = scrollBytes(packedValue.z | (packedValue.w << 16u));
    else fragColor = scrollBytes(hp | ((any(notEqual(packedValue, uvec4(round(old * 65535.0)))) || hp != uint(round(oldHint * 65535.0))) ? 65536u : 0u));
}
