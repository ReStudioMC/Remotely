#include <remotely:carrier_read.glsl>
#include <remotely:carrier_state.glsl>

uint inputWord(int address, int slot) {
    uvec4 bytes = carrierWord(address, slot);
    return bytes.r | bytes.g << 8u | bytes.b << 16u | bytes.a << 24u;
}

uint foldPage(uint hash, uint word) {
    return (hash ^ word) * 0x01000193u;
}

bool validPage(int address, uint session, uint epoch) {
    uint hash = foldPage(foldPage(foldPage(0x811c9dc5u, uint(address)), session), epoch);
    for (int slot = 8; slot < 264; slot += 2) {
        uint low = carrierHalf(address, slot);
        uint high = carrierHalf(address, slot + 1);
        if ((low | high) > 65535u) return false;
        hash = foldPage(hash, low | high << 16u);
    }
    return hash == inputWord(address, 6);
}
