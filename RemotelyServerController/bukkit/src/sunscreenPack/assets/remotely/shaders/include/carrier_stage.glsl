#include <remotely:carrier_read.glsl>
#include <remotely:carrier_state.glsl>
uniform sampler2D VerifiedSampler;
uniform sampler2D ManifestSampler;

vec4 stageWord(int address, int word) {
    if (texelFetch(VerifiedSampler, tagPoint(address), 0) != vec4(0.0)) return carrierPair(address, 8 + word * 2);
    if (stateValue(ManifestSampler, 7) == 0u) discard;
    return vec4(0.0);
}
