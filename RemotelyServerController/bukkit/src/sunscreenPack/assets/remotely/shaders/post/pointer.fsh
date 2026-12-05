#version 330
#extension GL_ARB_separate_shader_objects : require
#include <minecraft:globals.glsl>

uniform sampler2D InSampler;
layout(location = 0) out vec4 fragColor;

ivec3 bytes(int column) {
    return ivec3(round(texelFetch(InSampler, ivec2(column, 8), 0).rgb * 255.0));
}

int pair(ivec2 bytes) {
    return (bytes.x << 8) | bytes.y;
}

bool heldKey(int key) {
    return ivec3(round(texelFetch(InSampler, ivec2(key, 13), 0).rgb * 255.0)) == ivec3(238, key, 137);
}

void main() {
    fragColor = vec4(0);
    ivec2 size = textureSize(InSampler, 0);
    if (any(lessThan(size, ivec2(126, 14)))) return;
    ivec3 horizontal = bytes(0);
    ivec3 vertical = bytes(2);
    if (horizontal.r != 244 || bytes(1).r != 255 || vertical.r != 243 || bytes(3).r != 255) return;
    ivec3 slot = ivec3(round(texelFetch(InSampler, ivec2(125, 9), 0).rgb * 255.0));
    bool slotValid = slot.r == 239 && slot.g < 9 && slot.b == 137;
    if (int(gl_FragCoord.x) == 2) {
        if (slotValid) {
            bool sprint = heldKey(8);
            int modifiers = int(heldKey(7)) | (int(sprint) << 1);
            bool directSlot = heldKey(32 + slot.g);
            fragColor = vec4(float(slot.g + 1) / 255.0, directSlot ? 1.0 : 0.0, float(modifiers) / 255.0, 1);
        }
        return;
    }
    ivec3 yaw = bytes(12);
    ivec3 pitch = bytes(16);
    if (yaw.b != 211 || pitch.b != 211 || bytes(10).rg != ivec2(47, 126)) return;
    ivec3 high = bytes(8);
    ivec2 measured = ivec2(pair(high.rg), pair(ivec2(high.b, bytes(9).r)));
    ivec2 origin = ivec2(pair(yaw.rg), pair(pitch.rg));
    vec2 viewport = vec2(pair(horizontal.gb), pair(vertical.gb));
    if (any(lessThan(viewport, vec2(1)))) return;
    if (int(gl_FragCoord.x) == 1) {
        int buttons = 0;
        if (slotValid) {
            buttons = int(heldKey(0)) | (int(heldKey(1)) << 1) | (int(heldKey(13)) << 2);
        } else {
            ivec3 mouse = bytes(14);
            if (mouse.g == 0 && mouse.b == 216 && mouse.r < 4) buttons = mouse.r;
        }
        ivec3 editor = bytes(6);
        bool editing = GameTime < 0.0 ? GameTime > -0.65 && GameTime < -0.50 : editor.r == 242 && editor.b == 1;
        fragColor = vec4(1, float(buttons) / 255.0, editing ? 1.0 : 0.0, 1);
        return;
    }
    vec2 angles = vec2(measured - origin) / 65535.0 * vec2(360, 180);
    float neutralPitch = float(origin.y) / 65535.0 * 180.0 - 90.0;
    angles.y += neutralPitch - clamp(neutralPitch, -45.0, 45.0);
    angles.x = mod(angles.x + 180.0, 360.0) - 180.0;
    vec2 screen = floor(clamp(0.5 + angles / vec2(180, 90), 0.0, 1.0) * viewport);
    vec2 canvas = vec2(800, 450);
    float scale = min(viewport.x / canvas.x, viewport.y / canvas.y);
    ivec2 pos = ivec2(clamp(floor((screen - (viewport - canvas * scale) * 0.5) / scale), vec2(0), canvas - 1.0));
    fragColor = vec4(pos.x >> 8, pos.x & 255, pos.y >> 8, pos.y & 255) / 255.0;
}
