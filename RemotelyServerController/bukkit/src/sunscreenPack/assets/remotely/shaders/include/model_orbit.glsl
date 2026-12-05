#ifndef REMOTELY_MODEL_ORBIT
#define REMOTELY_MODEL_ORBIT

struct ModelOrbit {
    int address;
    vec2 shift;
    vec2 center;
    vec2 focal;
    vec2 depth;
    float distance;
    vec2 sine;
    vec2 cosine;
};

void orbitCamera(inout ModelOrbit camera, int address, vec2 pointer, vec2 shift) {
    if (camera.address == address && camera.shift == shift) return;
    camera.address = address;
    camera.shift = shift;
    camera.center = position(address);
    camera.focal = position(address + 2);
    vec2 anchor = position(address + 4);
    camera.distance = number(address + 6);
    camera.depth = position(address + 7);
    vec2 angles = radians(20.0) * atan((pointer + shift - anchor) / 40.0);
    camera.sine = sin(angles);
    camera.cosine = cos(angles);
}

vec4 orbitVertex(ModelOrbit camera, vec4 vertex) {
    float w = 1.0 / vertex.w;
    vec2 position = (vertex.xy - camera.center) * w / camera.focal * vec2(1.0, -1.0);
    float z = camera.distance - w;
    float x = camera.cosine.x * position.x + camera.sine.x * z;
    z = camera.cosine.x * z - camera.sine.x * position.x;
    float y = camera.cosine.y * position.y - camera.sine.y * z;
    z = camera.sine.y * position.y + camera.cosine.y * z - camera.distance;
    if (z >= -0.1) return vec4(0.0);
    float inverse = -1.0 / z;
    float depth = clamp((dot(camera.depth, vec2(z, 1.0)) * inverse + 1.0) * 0.5, 0.0, 1.0);
    return vec4(camera.center + camera.focal * vec2(x, -y) * inverse, depth, inverse);
}

#endif
