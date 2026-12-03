uniform sampler2D LanternRainCover;

vec2 lanternCoverHeights(vec2 column) {
    ivec2 pixel = ivec2(mod(column, vec2(textureSize(LanternRainCover, 0))));
    return texelFetch(LanternRainCover, pixel, 0).rg;
}

bool lanternRainExposed(vec2 column, float blockY) {
    return blockY >= lanternCoverHeights(floor(column)).r;
}
