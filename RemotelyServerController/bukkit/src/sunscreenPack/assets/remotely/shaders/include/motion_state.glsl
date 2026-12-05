ivec2 motionAddress(int rank, int channel) {
    return ivec2(rank & 255, (rank >> 8) * 4 + channel);
}

uint motionWord(sampler2D source, int rank, int channel) {
    return clockWord(texelFetch(source, motionAddress(rank, channel), 0));
}

