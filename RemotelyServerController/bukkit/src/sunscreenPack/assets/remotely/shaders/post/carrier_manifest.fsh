#version 330
#extension GL_ARB_separate_shader_objects : require
#include <remotely:carrier_integrity.glsl>
uniform sampler2D PreviousSampler;
layout(location=0) out vec4 fragColor;

void main() {
    int field = int(gl_FragCoord.x);
    fragColor = field == 7 ? vec4(0.0) : texelFetch(PreviousSampler, ivec2(field, 0), 0);
    const int address = 8704;
    if (!carrierPresent(address)) return;
    uint session = inputWord(address, 2);
    uint epoch = inputWord(address, 4);
    uint oldSession = stateValue(PreviousSampler, 0);
    if (session == 0u || epoch == 0u || (session != oldSession && session == stateValue(PreviousSampler, 8))
            || (session == oldSession && epoch <= stateValue(PreviousSampler, 1))) return;
    uint count = inputWord(address, 8);
    if (count < 1u || count > 512u || !validPage(address, session, epoch)) return;
    if (field == 8) {
        if (session != oldSession) fragColor = stateColor(oldSession);
    } else if (field == 7) fragColor = stateColor(session == oldSession ? 0u : 1u);
    else if (field < 2) fragColor = stateColor(field == 0 ? session : epoch);
    else fragColor = carrierPair(address, 8 + (field - 2) * 2);
}
