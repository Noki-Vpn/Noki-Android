precision highp float;
uniform vec2 viewport;
uniform vec3 eye;
uniform vec3 right;
uniform vec3 up;
uniform vec3 forward;
uniform vec3 light;
uniform float lens;
uniform vec2 shift;
uniform vec2 atlasSize;
uniform float heightRange;
uniform float landLinear;
uniform float oceanLinear;
uniform float roughness;
uniform float rimIor;
uniform vec3 space;
uniform vec3 atmosphere;
uniform highp sampler2D relief;

vec2 uv(vec3 p) {
    vec3 n = normalize(p);
    return vec2(atan(n.y, n.x) / 6.28318530718 + 0.5,
                  0.5 - asin(clamp(n.z, -1.0, 1.0)) / 3.14159265359);
}

vec2 terrain(vec3 p) {
    vec4 value = texture2D(relief, uv(p));
    // R5:G6 carry the 11-bit height. Linear filtering commutes with this weighted sum.
    return vec2((value.r * 1984.0 + value.g * 63.0) / 2047.0 * heightRange, value.b);
}

float field(vec3 p) { return length(p) - 1.0 - terrain(p).x; }

vec3 terrainLight(vec2 pixel, float exposure) {
    vec2 plane = vec2(pixel.x - viewport.x * 0.5, viewport.y * 0.5 - pixel.y) / viewport.y + shift;
    vec3 ray = normalize(forward + (right * plane.x + up * plane.y) * (2.0 * lens));
    float b = dot(eye, ray);
    vec3 closest = eye - ray * b;
    float missDistance = length(closest);
    float pixelWidth = 2.0 * lens * length(eye) / viewport.y;
    // Measure from sea level. The maximum terrain height is only a ray bound.
    // Keep the entire halo independent of the screen-space shading under controls.
    vec3 sky = space;
    float distanceFromLimb = max(missDistance - 1.0, 0.0);
    if (missDistance >= 1.0 - pixelWidth && distanceFromLimb < 0.16) {
        float glow = exp2(-520.0 * distanceFromLimb * distanceFromLimb);
        vec3 tint = atmosphere - min(atmosphere.r, min(atmosphere.g, atmosphere.b));
        // Static subpixel variation breaks up color bands without animating the background.
        float noise = fract(52.982 * fract(dot(pixel, vec2(0.06711056, 0.00583715)))) - 0.5;
        sky += tint * (0.14 * glow + 0.025 * noise * sqrt(glow));
    }
    float outer = 1.0 + heightRange + pixelWidth;
    float discriminant = b * b - dot(eye, eye) + outer * outer;
    if (discriminant <= 0.0) return sky;
    float footprint = pixelWidth / pow(1.0 + 4.0 * lens * lens * dot(plane, plane), 1.5);
    float edgeRadius = 1.0;
    float coverage = 1.0;
    if (missDistance > 1.0 - footprint) {
        edgeRadius += terrain(closest).x;
        coverage = smoothstep(-0.75 * footprint, 0.75 * footprint, edgeRadius - missDistance);
        if (coverage <= 0.0) return sky;
    }
    float base = b * b - dot(eye, eye) + 1.0;
    float low = max(-b - sqrt(discriminant), 0.0);
    float high = -b - sqrt(max(base, 0.0));
    float t = high;
    bool hit = false;
    // Intersect the sampled radius directly. Open ocean converges on the first fetch.
    // Keep a bracket for steep terrain where reprojecting the height can oscillate.
    for (int i = 0; i < 4; i++) {
        float h = terrain(eye + ray * t).x;
        float nextT = -b - sqrt(max(0.0, base + h * (2.0 + h)));
        if (abs(t - nextT) < 0.00002) { hit = true; break; }
        if (t < nextT) low = t; else high = t;
        t = nextT > low && nextT < high ? nextT : (low + high) * 0.5;
    }
    if (!hit) {
        for (int i = 0; i < 10; i++) {
            float middle = (low + high) * 0.5;
            if (field(eye + ray * middle) > 0.0) low = middle; else high = middle;
        }
        t = high;
    }
    vec3 p = eye + ray * t;
    vec3 radial = normalize(p);
    float facing = max(dot(radial, -ray), 0.0);
    float detail = smoothstep(0.08, 0.48, facing);
    // Reuse the six height taps for coast coverage, widening the footprint at the limb.
    float e = max(1.57079632679 / atlasSize.x, mix(2.0, 1.2, detail) * lens * t / viewport.y);
    vec2 xp = terrain(p + vec3(e, 0.0, 0.0)), xm = terrain(p - vec3(e, 0.0, 0.0));
    vec2 yp = terrain(p + vec3(0.0, e, 0.0)), ym = terrain(p - vec3(0.0, e, 0.0));
    vec2 zp = terrain(p + vec3(0.0, 0.0, e)), zm = terrain(p - vec3(0.0, 0.0, e));
    float coast = (xp.y + xm.y + yp.y + ym.y + zp.y + zm.y) / 6.0;
    float mask = mix(coast, terrain(p).y, 0.45);
    float land = mix(mask, smoothstep(0.12, 0.88, mask), detail);
    vec3 slope = vec3(xp.x - xm.x, yp.x - ym.x, zp.x - zm.x) / (2.0 * e);
    vec3 normal = normalize(radial - slope * (1.0 + 0.32 * detail * land));
    float diffuse = max(dot(normal, light), 0.0);
    float visibility = 1.0;
    if (land > 0.02 && diffuse > 0.0) {
        // Local terrain occlusion under the small grazing key light.
        float stepLength = 0.0006;
        for (int i = 0; i < 6; i++) {
            visibility = min(visibility, clamp(20.0 * field(p + normal * 0.00008 + light * stepLength) / stepLength, 0.0, 1.0));
            stepLength *= 2.4;
        }
    }
    // Broad fill keeps local terrain shadows from becoming black cutouts.
    visibility = mix(0.45, 1.0, visibility);
    // Match the master's separate matte ocean without the land's grazing-light gain.
    float material = mix(oceanLinear * 0.25, landLinear, land);
    float specular = pow(max(dot(reflect(-light, normal), -ray), 0.0), 4.0 / (roughness * roughness)) * 0.028 * land * visibility;
    float f0 = (rimIor - 1.0) / (rimIor + 1.0);
    f0 *= f0;
    float fresnel = f0 + (1.0 - f0) * pow(1.0 - facing, 5.0);
    float rim = 1.1 * pow(fresnel, 2.5) * max(dot(radial, light), 0.0);
    float linear = material * (mix(0.025, 0.20, land) + 3.5 * diffuse * visibility) + specular + rim;
    // Linear lighting with a soft highlight shoulder; Cycles/AgX are offline master references.
    linear *= 1.10957; // Master exposure +0.15 EV.
    linear /= 1.0 + linear;
    // Output display sRGB.
    float gray = linear <= 0.0031308 ? 12.92 * linear : 1.055 * pow(linear, 1.0 / 2.4) - 0.055;
    return mix(sky, mix(space, vec3(gray), exposure), coverage);
}

void main() {
    vec2 pixel = vec2(gl_FragCoord.x, viewport.y - gl_FragCoord.y);
    float edge = smoothstep(0.30, 0.95, abs(pixel.x / viewport.x - 0.5) * 1.65);
    float fade = 0.26 * smoothstep(0.57, 0.98, pixel.y / viewport.y);
    // The bright limb can cross the readings in the left pane of short TV windows.
    float leftPane = step(viewport.y, viewport.x) * (1.0 - smoothstep(0.44, 0.62, pixel.x / viewport.x));
    float exposure = (0.78 - edge * 0.26 - fade) * (1.0 - 0.68 * leftPane);
    gl_FragColor = vec4(terrainLight(pixel, exposure), 1.0);
}
