// Instrumentation for the meadow fixture's BLOCKERS capture only. Native
// alpha rejection has already selected the exact visible cutout fragments.
const uint grassPlantMap[64] = uint[](PLANT_MAP);

int grassPlant(ivec2 c) {
    if (any(lessThan(c, ivec2(0))) || any(greaterThanEqual(c, ivec2(32)))) return 0;
    return int((grassPlantMap[2 * c.y + c.x / 16] >> uint(2 * (c.x % 16))) & 3u);
}

vec3 grassMask(out float coverage, out vec3 normal) {
    coverage = 1.0;
    normal = normalize(cross(dFdx(lanternGiPosition), dFdy(lanternGiPosition)));
    if (dot(normal, lanternGiPosition) > 0.0) normal = -normal;
    vec3 domain = GiCameraInDomain.xyz + lanternGiPosition;
    vec3 edge = min(domain, float(GiOptions.x) - domain);
    // Only admit the interior where a certified full-face receiver has weight one.
    if (min(edge.x, min(edge.y, edge.z)) < LANTERN_EDGE_BLOCKS ||
        any(greaterThan(abs(lanternGiPosition), vec3(float(GiOptions.x) * LANTERN_FULL_RADIUS)))) return vec3(0.0);
    vec3 origin = vec3(ivec3(GiOptions.z, GiOptions.z >> 5, GiOptions.z >> 10) & 31);
    // Each field starts on a multiple of 32, including the floor at Y=160.
    vec3 p = mod(domain + origin, 32.0);
    ivec2 cell = ivec2(floor(p.xz));
    // Discard the roof edge, field edges and the final three Z columns
    // where the noon beam can escape the finite roof (+Z inclination).
    if (p.y < 0.01 || p.y > 2.25 || p.x < 2.0 || p.x > 30.0 ||
        (p.x > 14.5 && p.x < 17.5) || p.z < 2.0 || p.z > 28.0) return vec3(0.0);
    int material = 0;
    int tag = 241;
    int strip = cell.y % 16;
    if (abs(normal.y) < 0.05 && min(abs(normal.x), abs(normal.z)) > 0.6) {
        // Block-model position offsets can move leaves outside their nominal
        // cell. Drop pixels which could belong to two *different* species.
        int species = 0;
        for (int z = -1; z <= 1; z++) for (int x = -1; x <= 1; x++) {
            ivec2 c = cell + ivec2(x, z);
            int s = grassPlant(c);
            if (s == 0 || any(greaterThan(abs(p.xz - vec2(c) - 0.5), vec2(0.8)))) continue;
            if (species != 0 && s != species) return vec3(0.0);
            species = s;
        }
        if (species > 0) material = 2 + species;
        bool isolated = abs(p.z - 16.5) < 0.8 && min(abs(p.x - 12.5), abs(p.x - 20.5)) < 0.8;
        if (isolated && normal.x * normal.z > 0.0) tag = 211; // one physical quad in both views
    } else if (normal.y > 0.99) {
        if ((strip == 4 || strip == 5) && abs(p.y - 0.9375) < 0.015) material = 7;
        if ((strip == 4 || strip == 5) && abs(p.y - 1.0) < 0.015) material = 8;
        if ((strip == 6 || strip == 7) && abs(p.y - 0.9375) < 0.015) material = 9;
        if ((strip == 6 || strip == 7) && abs(p.y - 1.0) < 0.015) material = 10;
        if ((strip == 8 || strip == 9) && abs(p.y - 1.125) < 0.015) material = 11;
        if ((strip == 8 || strip == 9) && abs(p.y - 1.0) < 0.015) material = 12;
        if (strip == 10 && abs(p.y - 1.0) < 0.015) material = 13;
        if (strip == 11 && abs(p.y - 1.0) < 0.015) material = 14;
        if ((strip < 4 || strip > 12) && abs(p.y - 1.0) < 0.015) material = grassPlant(cell) == 0 ? 1 : 2;
    } else if (abs(normal.z) > 0.99 && p.y < 1.0 &&
        int(floor(p.z - normal.z * 0.01)) % 16 == 13) {
        // Grass side on the north lip of each trench. Keep the upper tint band too.
        material = 6;
        if (p.y >= 0.8) tag = 181;
    }
    if (GiOptions.y == 5) {
        if (tag != 211 || material != 3) return vec3(0.0);
        vec2 d = p.xz - vec2(p.x < 16.0 ? 12.5 : 20.5, 16.5);
        // Encode fixed physical bins on the identified blade plane. The plane's
        // normal has equal-sign X/Z, so (1, -1) runs along its horizontal tangent.
        int u = int(floor((dot(d, vec2(0.70710678, -0.70710678)) + 1.25) * 48.0));
        int v = int(floor((p.y - 0.5) * 48.0));
        if (u < 0 || u >= 128 || v < 0 || v >= 128) return vec3(0.0);
        return vec3(2 * u + 1, 2 * v + 1, p.x < 16.0 ? 225 : 229) / 255.0;
    }
    if (material == 0) return vec3(0.0);
    return vec3(10 + material * 11, p.x < 16.0 ? 69 : 199, tag) / 255.0;
}
