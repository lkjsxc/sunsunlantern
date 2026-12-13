layout(std140) uniform GiFrame {
    uvec4 GiTerrainRoot;
    uvec4 GiGraphSource;
    uvec4 GiStep;
    uvec4 GiShape;
    uvec4 GiPackedShape;
    vec4 GiControls;
};
uniform isampler2D GiPatches;
layout(location = 0) out vec4 fragColor;

const uint ACTIVE = 1u, NUMERIC = 2u, PRIMARY = 4u, LINKS = 8u, REVOKED = 16u;
const uint INCOMPLETE = 32u | 64u | 128u;

ivec2 addressOf(uint i, uint w) {
    return ivec2(i % w, i / w);
}

uvec4 header(uint slot) {
    return uvec4(texelFetch(GiPatches, addressOf(4u * slot, GiPackedShape.x), 0));
}

bool usable(uint flags) {
    return (flags & (ACTIVE | NUMERIC | REVOKED)) == (ACTIVE | NUMERIC);
}
