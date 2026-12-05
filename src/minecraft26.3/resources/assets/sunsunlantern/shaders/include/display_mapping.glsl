#ifndef LANTERN_DISPLAY_MAPPING
#define LANTERN_DISPLAY_MAPPING
float lanternFinitePositive(float v) {
    return (isnan(v) || isinf(v) || v <= 0.0) ? 0.0 : v;
}
vec3 lanternToneLinear(vec3 r, float gain) {
    r = vec3(lanternFinitePositive(r.r), lanternFinitePositive(r.g), lanternFinitePositive(r.b));
    float g = lanternFinitePositive(gain);
    float p = max(r.r, max(r.g, r.b));
    if (g == 0.0 || p == 0.0) return vec3(0.0);
    // Same SDR-linear section and C1 highlight shoulder as ToneMapping.java.
    float x = p * g;
    if (x <= 0.8) return r * g;
    return (r / p) * (1.0 - 0.04 / (x - 0.6));
}
vec3 lanternLinearToSRGB(vec3 x) {
    x = max(x, vec3(0.0));
    return mix(12.92*x, 1.055*pow(x, vec3(1.0/2.4))-0.055, step(vec3(0.0031308), x));
}
vec3 lanternSRGBToLinear(vec3 s) {
    s = max(s, vec3(0.0));
    return mix(s/12.92, pow((s+0.055)/1.055,vec3(2.4)), step(vec3(0.04045),s));
}
vec3 lanternDisplay(vec3 r, float gain) {
    return lanternLinearToSRGB(lanternToneLinear(r, gain));
}
#endif
