#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D OldSampler;
uniform sampler2D NewSampler;
uniform sampler2D ReadySampler;
uniform sampler2D MotionSampler;
uniform sampler2D EntranceSampler;
uniform sampler2D MapSampler;
#include <remotely:clock.glsl>
#include <remotely:entrance.glsl>
#include <remotely:motion_state.glsl>
layout(location = 0) out vec4 fragColor;

bool changed(int field) {
    return texelFetch(OldSampler, ivec2(field, 0), 0) != texelFetch(NewSampler, ivec2(field, 0), 0);
}

void main() {
    if (changed(0) || texelFetch(ReadySampler, ivec2(1, 0), 0).r > 0.0
            || texelFetch(MapSampler, ivec2(17, 1), 0).r > 0.0) {
        fragColor = vec4(1);
        return;
    }
    bool scroll = false;
    for (int field = 3; field < 258; field++) {
        if (changed(field) || textureSize(NewSampler, 0).x >= 576 && changed(field + 318)) {
            scroll = true;
            break;
        }
    }
    int temporal = textureSize(NewSampler,0).x > 280 && changed(280) ? 16 : 0;
    if (textureSize(NewSampler, 0).x > 281 && changed(281)) temporal |= 128;
    int entrances = clamp(int(entranceWord(EntranceSampler, 0, 0)), 0, min(1023, textureSize(EntranceSampler, 0).x - 1));
    for (int rank = 1; rank <= entrances; rank++) {
        if (entranceWord(EntranceSampler, rank, 2) != 0u) { temporal |= 64; break; }
    }
    int count = int(motionWord(MotionSampler, 0, 1));
    for (int rank = 1; rank <= count; rank++) {
        if (motionWord(MotionSampler, rank, 3) >= 65536u) { temporal |= 8; break; }
    }
    if (textureSize(NewSampler, 0).x >= 268) {
        for (int field = 258; field <= 262; field++) {
            if (changed(field)) { temporal |= 3; break; }
        }
        if (changed(267)) temporal |= 2;
        if (textureSize(NewSampler, 0).x >= 286 && (changed(284) || changed(285))) temporal |= 2;
    }
    if (textureSize(NewSampler, 0).x >= 280) {
        for (int field = 268; field < 280; field++) {
            if (field != 275 && field != 276 && changed(field)) { temporal |= 32; break; }
        }
    }
    fragColor = vec4(0.0, float(changed(1) || changed(2)), float(scroll), float(temporal) / 255.0);
}
