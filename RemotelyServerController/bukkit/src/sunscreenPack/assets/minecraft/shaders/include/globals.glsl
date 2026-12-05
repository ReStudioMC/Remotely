#ifndef MINECRAFT_GLOBALS_GLSL
#define MINECRAFT_GLOBALS_GLSL

layout(std140) uniform Globals {
    ivec3 CameraBlockPos;
    float GlintAlpha;
    vec3 CameraOffset;
    float GameTime;
    vec2 ScreenSize;
    int MenuBlurRadius;
    int UseRgss;
};

#if defined(REMOTELY_MAP_TEXT) && defined(MINECRAFT_DYNAMIC_TRANSFORMS_GLSL) && defined(MINECRAFT_PROJECTION_GLSL) && !defined(OIT_ALPHA_ONLY) && !defined(OIT_ACCUMULATE)
#include <remotely:map_vertex.glsl>
#define main() remotelyTextMain(); void main() { remotelyTextMain(); remotelyMap(Sampler0, UV2, UV0, gl_Position, vertexColor, texCoord0, sphericalVertexDistance, cylindricalVertexDistance); } void remotelyTextMain()
#endif

#endif
