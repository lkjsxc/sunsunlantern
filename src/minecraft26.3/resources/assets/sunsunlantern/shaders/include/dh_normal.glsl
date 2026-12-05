// EDhDirection order in DH 3.3.4's mesh format.
vec3 dhNormal(uint index) {
    return index == 0u ? vec3(0,-1,0) : index == 1u ? vec3(0,1,0)
        : index == 2u ? vec3(0,0,-1) : index == 3u ? vec3(0,0,1)
        : index == 4u ? vec3(-1,0,0) : vec3(1,0,0);
}
