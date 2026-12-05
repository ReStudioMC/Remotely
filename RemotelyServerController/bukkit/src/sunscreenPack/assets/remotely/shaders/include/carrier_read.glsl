#include <minecraft:globals.glsl>
#include <remotely:carrier_layout.glsl>
uniform sampler2D InSampler;

uint carrierHalf(int address, int slot) {
    ivec2 size = textureSize(InSampler, 0);
    ivec2 origin = mapOrigin(size, mapGroup(address), mapTick(GameTime));
    int bit = slot * 16;
    int digit = bit / 6;
    int shift = bit % 6;
    uint result = 0u;
    int length = (shift + 21) / 6;
    for (int i = 0; i < length; i++) {
        int at = digit + i;
        int row = at / 128;
        ivec2 point = origin + ivec2(at % 128, 127 - (mapIndex(address) * 8 + row + row / 3));
        int symbol = mapSymbol(InSampler, point);
        if (symbol < 0) return 0x10000u;
        result |= uint(symbol) << uint(6 * i);
    }
    return result >> uint(shift) & 65535u;
}

bool carrierIntact(int address, int slot) { return carrierHalf(address, slot) <= 65535u; }

bool carrierPresent(int address) {
    ivec2 size = textureSize(InSampler, 0);
    int group = mapGroup(address);
    if (mapCapacity(size) < 1) return false;
    ivec2 origin = mapOrigin(size, group, mapTick(GameTime));
    if (mapIdentity(InSampler, origin + ivec2(120, 121), 1) != group) return false;
    int local = address == 8704 ? 0 : address < 512 ? address : address - 512;
    if (carrierHalf(address, 0) != 0x5bc7u || carrierHalf(address, 1) != uint(local)) return false;
    for (int i = 2; i < 8; i++) if (!carrierIntact(address, i)) return false;
    return true;
}

uvec4 carrierWord(int address, int slot) {
    uint low = carrierHalf(address, slot), high = carrierHalf(address, slot + 1);
    return uvec4(low & 255u, low >> 8u, high & 255u, high >> 8u);
}

vec4 carrierPair(int address, int slot) { return vec4(carrierWord(address, slot)) / 255.0; }
uvec4 storedBytes(vec4 color) { return uvec4(round(color * 255.0)); }
