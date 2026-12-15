@HEADER@
@PARAMETERS@
@INPUTS@
@OUTPUTS@
@INSTANCES@
uniform sampler2D Sampler0;
mat4 matrixAt(int offset) { return mat4(p(offset), p(offset + 1), p(offset + 2), p(offset + 3)); }
vec3 unit(vec3 value) {
    float lengthSquared = dot(value, value);
    return lengthSquared > 0.0 ? value * inversesqrt(lengthSquared) : vec3(0.0);
}
vec4 lit(vec3 normal, vec3 eye, vec4 color, bool back) {
    vec4 ambient = p(16);
    vec4 diffuse = p(17);
    vec4 specular = p(18);
    vec4 emission = p(19);
    bool face = p(22).w == 1032.0 || (back ? p(22).w == 1029.0 : p(22).w == 1028.0);
    if (p(20).w > 0.0 && face) {
        int mode = int(p(22).x);
        if (mode == 4608 || mode == 5634) ambient = color;
        if (mode == 4609 || mode == 5634) diffuse = color;
        if (mode == 4610) specular = color;
        if (mode == 5632) emission = color;
    }
    vec3 sum = emission.rgb + ambient.rgb * p(15).rgb;
    vec3 viewer = p(21).w > 0.0 ? unit(-eye) : vec3(0.0, 0.0, 1.0);
    for (int i = 0; i < 8; i++) {
        int slot = 24 + i * 5;
        if (p(slot + 4).x == 0.0) continue;
        vec4 position = p(slot);
        vec3 direction = unit(position.w == 0.0 ? position.xyz : position.xyz / position.w - eye);
        float strength = max(dot(normal, direction), 0.0);
        float halfway = max(dot(normal, unit(direction + viewer)), 0.0);
        float shine = strength > 0.0 ? (p(22).z == 0.0 ? 1.0 : pow(halfway, p(22).z)) : 0.0;
        sum += ambient.rgb * p(slot + 1).rgb + diffuse.rgb * p(slot + 2).rgb * strength + specular.rgb * p(slot + 3).rgb * shine;
    }
    return clamp(vec4(sum, diffuse.a), 0.0, 1.0);
}
void main() {
    mat4 model = matrixAt(0);
    vec3 position = Position;
    vec4 instanceColor = vec4(1.0);
    vec4 skinCoord = vec4(0.0);
    bool instances = p(21).z < 0.0;
    if (instances) placeInstance(Sampler0, matrixAt(8), model, UV0, Position, Color, position, instanceColor, skinCoord);
    vec4 eye = model * vec4(position, 1.0);
    vec4 clip = matrixAt(4) * eye;
    originalClip = clip;
    int mask = int(Inherit);
    clip.xy = clip.xy * p(23).xy + clip.w * p(23).zw;
    if ((mask & 8) != 0) {
        vec2 corner = vec2((mask & 16) != 0 ? 1.0 : -1.0, (mask & 32) != 0 ? 1.0 : -1.0);
        clip.xy += corner * p(64).xy * clip.w;
    }
    @DEPTH@
    gl_Position = clip;
    gl_PointSize = 1.0;
    if (instances) {
        frontColor = instanceColor;
        backColor = instanceColor;
        textureCoord = skinCoord;
        return;
    }
    vec4 color = (mask & 4) != 0 ? p(12) : Color;
    vec3 normal = (mask & 1) != 0 ? p(13).xyz : Normal;
    normal = transpose(inverse(mat3(model))) * normal;
    if (p(20).z > 0.0) normal = unit(normal);
    vec3 eyePosition = eye.w != 0.0 ? eye.xyz / eye.w : eye.xyz;
    frontColor = p(20).y > 0.0 ? lit(normal, eyePosition, color, false) : color;
    backColor = p(20).y > 0.0 && p(22).y > 0.0 ? lit(-normal, eyePosition, color, true) : frontColor;
    float local = float(mask >> 6) / 126.0;
    frontColor.rgb = mix(frontColor.rgb, color.rgb, local);
    backColor.rgb = mix(backColor.rgb, color.rgb, local);
    vec4 uv = (mask & 2) != 0 ? p(14) : vec4(UV0, 0.0, 1.0);
    textureCoord = matrixAt(8) * uv;
}
