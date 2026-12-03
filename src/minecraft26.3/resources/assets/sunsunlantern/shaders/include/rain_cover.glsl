uniform sampler2D LanternRainCover;

bool lanternRainExposed(vec2 column, float blockY) {
    ivec2 pixel = ivec2(mod(floor(column), vec2(textureSize(LanternRainCover, 0))));
    return blockY >= texelFetch(LanternRainCover, pixel, 0).r;
}
