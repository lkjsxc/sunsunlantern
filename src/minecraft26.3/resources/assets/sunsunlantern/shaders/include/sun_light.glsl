vec3 lanternSunLight(float height) {
    float midday = smoothstep(0.93, 1.0, height);
    float daylight = smoothstep(0.08, 0.64, height);
    vec3 warmDaylight = mix(vec3(1.0, 0.62, 0.34), vec3(1.0, 0.94, 0.68), daylight);
    // Lower the gain near zenith and keep a warm bias as the green channel approaches its shoulder.
    vec3 overheadDaylight = mix(warmDaylight, vec3(0.76, 0.75, 0.50), midday);
    float aboveSunset = smoothstep(0.35, 0.57, height);
    return mix(vec3(1.45, 0.57, 0.05), overheadDaylight, aboveSunset);
}
