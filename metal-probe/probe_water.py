import os
from pathlib import Path
from zipfile import ZipFile
shader = 'assets/sunsunlantern/shaders/include/water.glsl'
jar, = Path('metal-probe/run/mods').glob('sunsunlantern-*.jar')
case = os.environ['PROBE']
with ZipFile(jar) as original, ZipFile(jar.with_suffix('.tmp'), 'w') as modified:
    for item in original.infolist():
        data = original.read(item)
        if item.filename == shader:
            s=data.decode()
            if case == 'no-ripple':
                s=s.replace('vec3 ripple = lanternWaterRipple(uv, flowing, dx, dy);', 'vec3 ripple = vec3(0.0);')
            elif case == 'flat-normal':
                s=s.replace('vec3 surfaceNormal = normalize(cross(dx, dy));','vec3 surfaceNormal = vec3(0.0, 1.0, 0.0);')
            elif case == 'normal-debug':
                s=s.replace('vec3 ripple = lanternWaterRipple(uv, flowing, dx, dy);','return vec4(surfaceNormal * 0.5 + 0.5, 1.0);\n    vec3 ripple = lanternWaterRipple(uv, flowing, dx, dy);')
            elif case == 'no-depth':
                s=s.replace('float sceneDepth = texelFetch(LanternOpaqueDepth, pixel, 0).r;', 'float sceneDepth = 0.0;')
            elif case == 'hoist':
                s=s.replace('vec3 lanternWaterRipple(vec2 uv, bool flowing, vec3 dx, vec3 dy)', 'vec3 lanternWaterRipple(vec2 uv, bool flowing, vec3 dx, vec3 dy, vec2 ux, vec2 uy)')
                s=s.replace('        vec2 ux = dFdx(uv);\n        vec2 uy = dFdy(uv);\n','')
                s=s.replace('    vec3 dx = dFdx(lanternSurface);\n    vec3 dy = dFdy(lanternSurface);\n','')
                s=s.replace('vec4 lanternWater(vec4 vanilla, vec2 uv) {', 'vec4 lanternWater(vec4 vanilla, vec2 uv) {\n    vec3 dx = dFdx(lanternSurface);\n    vec3 dy = dFdy(lanternSurface);\n    vec2 ux = dFdx(uv);\n    vec2 uy = dFdy(uv);')
                s=s.replace('lanternWaterRipple(uv, flowing, dx, dy);','lanternWaterRipple(uv, flowing, dx, dy, ux, uy);')
            else:
                raise ValueError(case)
            assert s.encode() != data
            data=s.encode()
        modified.writestr(item,data)
jar.with_suffix('.tmp').replace(jar)
