#include <remotely:carrier_layout.glsl>

void remotelyMap(sampler2D source, ivec2 light, vec2 uv, inout vec4 clip, inout vec4 color, inout vec2 sampleUv, inout float spherical, inout float cylindrical) {
    if (light != ivec2(210, 240) || textureSize(source, 0) != ivec2(128)) return;
    int group = mapIdentity(source, ivec2(120, 6), 1);
    if (group < 0 || group > 544) return;
    ivec2 screen = ivec2(ScreenSize);
    int capacity = mapCapacity(screen), tick = mapTick(GameTime);
    int lanes = mapLanes(capacity);
    int phases = (12 + lanes - 1) / lanes;
    bool activeLane = mapLane(group) / lanes == (tick + tick / 7) % phases;
    if (!activeLane || capacity < 1 || ProjMat[3][3] != 0.0) {
        clip = vec4(3.0, 3.0, 0.0, 1.0);
        return;
    }
    vec2 raster = vec2(mapOrigin(screen, group, tick)) + vec2(uv.x, 1.0 - uv.y) * 128.0;
    clip = vec4(raster / ScreenSize * 2.0 - 1.0, 1.0, 1.0);
    color = vec4(1.0);
    sampleUv = uv;
    spherical = 0.0;
    cylindrical = 0.0;
}
