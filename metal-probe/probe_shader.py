import os
from pathlib import Path
from zipfile import ZipFile
shader = 'assets/sunsunlantern/shaders/core/sun_shadow.fsh'
jar, = Path('metal-probe/run/mods').glob('sunsunlantern-*.jar')
case = os.environ['LANTERN']
with ZipFile(jar) as original, ZipFile(jar.with_suffix('.tmp'), 'w') as modified:
    for item in original.infolist():
        data = original.read(item)
        if item.filename == shader:
            s=data.decode()
            if case == 'copy':
                s = s[:s.index('void main() {')] + 'void main() { fragColor = vec4(texelFetch(SceneColor, ivec2(gl_FragCoord.xy), 0).rgb, 0.0); }\n'
            if case == 'inout':
                s=s.replace('float heightStep, out vec3 color)', 'float heightStep, inout vec3 color)')
                s=s.replace('    color = texelFetch(SceneColor, pixel, 0).rgb;\n    vec3 localLight', '    vec3 localLight')
                s=s.replace('    vec3 color;\n    bool shaded', '    vec3 color = texelFetch(SceneColor, pixel, 0).rgb;\n    bool shaded')
                s=s.replace('        if (!shaded) {\n            color = texelFetch(SceneColor, pixel, 0).rgb;\n        }\n', '')
            if case == 'lod':
                s=s.replace('texelFetch(SceneColor, pixel, 0)', 'textureLod(SceneColor, (vec2(pixel) + 0.5) / vec2(textureSize(SceneColor, 0)), 0.0)')
            data=s.encode()
        modified.writestr(item,data)
jar.with_suffix('.tmp').replace(jar)
