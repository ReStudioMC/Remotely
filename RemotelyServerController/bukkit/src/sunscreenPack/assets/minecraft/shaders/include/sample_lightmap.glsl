#ifndef MINECRAFT_SAMPLE_LIGHTMAP_GLSL
#define MINECRAFT_SAMPLE_LIGHTMAP_GLSL

vec4 sample_lightmap(sampler2D lightMap, ivec2 uv) {
    return texture(lightMap, clamp(vec2(uv) / 256.0 + 0.03125, vec2(0.03125), vec2(0.96875)));
}

#if defined(MINECRAFT_FOG_GLSL) && !defined(MINECRAFT_PROJECTION_GLSL) && !defined(MINECRAFT_DYNAMIC_TRANSFORMS_GLSL)
#define REMOTELY_MAP_TEXT
#endif

#endif
