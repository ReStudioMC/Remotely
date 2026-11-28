@HEADER@
@PARAMETERS@
uniform sampler2D Sampler0;
@INPUTS@
@OUTPUTS@
bool alphaPass(float value) {
    int mode = int(p(21).x);
    float reference = p(21).y;
    if (mode == 512) return false;
    if (mode == 513) return value < reference;
    if (mode == 514) return value == reference;
    if (mode == 515) return value <= reference;
    if (mode == 516) return value > reference;
    if (mode == 517) return value != reference;
    if (mode == 518) return value >= reference;
    return true;
}
void main() {
    if (originalClip.w <= 0.0 || any(greaterThan(abs(originalClip.xyz), vec3(originalClip.w))) || p(64).z > 0.0) discard;
    vec4 color = gl_FrontFacing ? frontColor : backColor;
    if (p(21).z < 0.0 && abs(textureCoord.z) > 0.5) {
        vec4 texel = texture(Sampler0, textureCoord.xy);
        if (texel.a < 0.1) discard;
        color = vec4(textureCoord.z < 0.0 ? color.rgb : color.rgb * texel.rgb + vec3(textureCoord.z - 1.0, textureCoord.w, 1.0 - color.a), texel.a * p(11).w);
    }
    if (p(20).x > 0.0 && p(21).z >= 0.0) {
        vec4 texel = textureProj(Sampler0, textureCoord);
        int mode = int(p(21).z);
        if (mode == 7681) color = texel;
        else if (mode == 8449) color.rgb = mix(color.rgb, texel.rgb, texel.a);
        else if (mode == 260) { color.rgb = min(color.rgb + texel.rgb, vec3(1.0)); color.a *= texel.a; }
        else color *= texel;
    }
    if (!alphaPass(color.a)) discard;
    fragColor = color;
}
