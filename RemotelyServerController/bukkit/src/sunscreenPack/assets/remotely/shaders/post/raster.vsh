#version 330
#extension GL_ARB_separate_shader_objects : require

uniform sampler2D InSampler;
uniform sampler2D DrawSampler;
uniform sampler2D DirtySampler;
uniform sampler2D TilesSampler;

void main() {
    const vec2 corners[3] = vec2[3](vec2(-1, -1), vec2(3, -1), vec2(-1, 3));
    vec2 corner = corners[gl_VertexIndex];
    gl_Position = vec4(corner, 0, 1);
    vec4 dirty = texelFetch(DirtySampler, ivec2(0), 0);
    if (dirty.r > 0.0) return;
    uvec4 header = uvec4(round(texelFetch(DrawSampler, ivec2(2, 0), 0) * 255.0));
    if ((header.a & 32u) == 0u) return;
    uvec4 bytes = uvec4(round(texelFetch(DrawSampler, ivec2(1, 0), 0) * 255.0));
    uvec2 viewport = bytes.rb | (bytes.ga << 8u);
    uvec2 screen = uvec2(textureSize(InSampler, 0));
    if (viewport.x * screen.y != viewport.y * screen.x) return;
    if (all(equal(dirty.gba, vec3(0)))) {
        gl_Position = vec4(2, 2, 0, 1);
        return;
    }
    int tile = int(header.r | (header.g << 8u) | ((header.b & 1u) << 16u));
    if (tile < 32 || tile > 65536) return;
    ivec2 grid = (ivec2(viewport) + tile - 1) / tile;
    int bins = grid.x * grid.y;
    ivec2 maskSize = textureSize(TilesSampler, 0);
    if (bins > maskSize.x * maskSize.y) return;
    ivec2 lo = grid;
    ivec2 hi = ivec2(0);
    for (int i = 0; i < bins; i++) {
        if (texelFetch(TilesSampler, ivec2(i % maskSize.x, i / maskSize.x), 0).r > 0.0) {
            ivec2 cell = ivec2(i % grid.x, i / grid.x);
            lo = min(lo, cell);
            hi = max(hi, cell + 1);
        }
    }
    if (any(lessThanEqual(hi, lo))) {
        gl_Position = vec4(2, 2, 0, 1);
        return;
    }
    vec2 leftTop = vec2(lo * tile) / vec2(viewport);
    vec2 rightBottom = min(vec2(1), vec2(hi * tile) / vec2(viewport));
    vec2 lower = vec2(leftTop.x, 1.0 - rightBottom.y) * 2.0 - 1.0;
    gl_Position = vec4(lower + (corner + 1.0) * (rightBottom - leftTop), 0, 1);
}
