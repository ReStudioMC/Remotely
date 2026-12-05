#ifndef REMOTELY_ENTRANCE
#define REMOTELY_ENTRANCE

#include <remotely:clock.glsl>

uint entranceWord(sampler2D source, int index, int row) {
    return clockWord(texelFetch(source, ivec2(index, row), 0));
}

float entranceProgress(uint now, uint start, float delay, float rate) {
    return clamp((float(now - start) / 5120.0 - delay) * rate, 0.0, 1.0);
}

#endif
