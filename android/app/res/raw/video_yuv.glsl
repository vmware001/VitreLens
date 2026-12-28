precision highp float;
uniform sampler2D u_y, u_u, u_v;
uniform vec3 u_rows, u_steps;
uniform vec4 u_region;
uniform vec2 u_output;
uniform float u_black;
uniform mat3 u_coeff;
uniform mat4 u_rotation;

// FBO row zero is the top row of the bitmap consumed by the glass pass.
// Address bytes, not pixels: U/V can have independent row and pixel strides.
void main() {
    vec2 uv = (u_rotation * vec4(gl_FragCoord.xy / u_output - 0.5, 0.0, 1.0)).xy + 0.5;
    vec2 p = floor(u_region.xy + uv * u_region.zw);
    vec2 c = floor(p * 0.5);
    vec3 x = (vec3(p.x, c.x, c.x) * u_steps + 0.5) / u_rows;
    vec2 y = (vec2(p.y, c.y) + 0.5) / vec2(u_region.y + u_region.w, ceil((u_region.y + u_region.w) * 0.5));
    vec3 yuv = vec3(texture2D(u_y, vec2(x.x, y.x)).r,
                    texture2D(u_u, vec2(x.y, y.y)).r,
                    texture2D(u_v, vec2(x.z, y.y)).r);
    vec3 rgb = u_coeff * (floor(yuv * 255.0 + 0.5) - vec3(u_black, 128.0, 128.0));
    gl_FragColor = vec4(floor((rgb + 512.0) / 1024.0) / 255.0, 1.0);
}
