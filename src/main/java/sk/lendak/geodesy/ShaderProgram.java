package sk.lendak.geodesy;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryStack;

import java.nio.FloatBuffer;

import static org.lwjgl.opengl.GL20.*;

public final class ShaderProgram implements AutoCloseable {

    private final int programId;

    private static final String VERTEX_SRC =
            "#version 330 core\n" +
                    "layout (location = 0) in vec3 aPos;\n" +
                    "layout (location = 1) in vec3 aNormal;\n" +
                    "layout (location = 2) in vec3 aColor;\n" +
                    "layout (location = 3) in float aType;\n" +
                    "uniform mat4 uProjView;\n" +
                    "uniform float uVertScale;\n" +
                    "out vec3 vWorldPos;\n" +
                    "out vec3 vNormal;\n" +
                    "out vec3 vColor;\n" +
                    "out float vType;\n" +
                    "out float vRealElev;\n" +
                    "void main() {\n" +
                    "    vec3 pos = aPos;\n" +
                    "    vRealElev = 720.0 + pos.y;\n" +
                    "    pos.y *= uVertScale;\n" +
                    "    vWorldPos = pos;\n" +
                    "    vNormal = normalize(vec3(aNormal.x, aNormal.y / max(0.2, uVertScale), aNormal.z));\n" +
                    "    vColor = aColor;\n" +
                    "    vType = aType;\n" +
                    "    gl_Position = uProjView * vec4(pos, 1.0);\n" +
                    "}\n";

    private static final String FRAGMENT_SRC =
            "#version 330 core\n" +
                    "in vec3 vWorldPos;\n" +
                    "in vec3 vNormal;\n" +
                    "in vec3 vColor;\n" +
                    "in float vType;\n" +
                    "in float vRealElev;\n" +
                    "uniform vec3 uCamPos;\n" +
                    "uniform vec3 uSunDir;\n" +
                    "uniform int uShowContours;\n" +
                    "uniform int uZoningMode;\n" +
                    "out vec4 FragColor;\n" +
                    "void main() {\n" +
                    "    vec3 N = normalize(vNormal);\n" +
                    "    vec3 L = normalize(uSunDir);\n" +
                    "    float ndotl = max(dot(N, L), 0.0);\n" +
                    "    float hemi = 0.42 + 0.22 * N.y;\n" +
                    "    vec3 baseCol = vColor;\n" +
                    "    if (vType < 0.5) {\n" +
                    "        float slope = 1.0 - clamp(N.y, 0.0, 1.0);\n" +
                    "        vec3 meadow = vec3(0.24, 0.43, 0.20);\n" +
                    "        vec3 forest = vec3(0.11, 0.25, 0.13);\n" +
                    "        vec3 limestone = vec3(0.56, 0.57, 0.55);\n" +
                    "        float forestMask = smoothstep(825.0, 910.0, vRealElev) * (1.0 - smoothstep(1180.0, 1290.0, vRealElev));\n" +
                    "        float rockMask = max(smoothstep(1150.0, 1280.0, vRealElev), smoothstep(0.28, 0.52, slope));\n" +
                    "        baseCol = mix(meadow, forest, forestMask * 0.85);\n" +
                    "        baseCol = mix(baseCol, limestone, rockMask * 0.90);\n" +
                    "        if (uZoningMode == 1) {\n" +
                    "            float distCenter = length(vWorldPos.xz);\n" +
                    "            if (distCenter < 950.0) {\n" +
                    "                baseCol = mix(baseCol, vec3(0.72, 0.55, 0.34), 0.45);\n" +
                    "            }\n" +
                    "        }\n" +
                    "        if (uShowContours == 1) {\n" +
                    "            float c2 = abs(fract(vRealElev / 2.0 + 0.5) - 0.5) * 2.0;\n" +
                    "            float c10 = abs(fract(vRealElev / 10.0 + 0.5) - 0.5) * 10.0;\n" +
                    "            float line2 = 1.0 - smoothstep(0.03, 0.09, c2);\n" +
                    "            float line10 = 1.0 - smoothstep(0.05, 0.14, c10);\n" +
                    "            baseCol = mix(baseCol, vec3(0.35, 0.24, 0.12), line2 * 0.32);\n" +
                    "            baseCol = mix(baseCol, vec3(0.22, 0.12, 0.04), line10 * 0.72);\n" +
                    "        }\n" +
                    "    } else if (vType > 2.5 && vType < 3.5) {\n" +
                    "        vec3 V = normalize(uCamPos - vWorldPos);\n" +
                    "        float fresnel = pow(1.0 - max(dot(N, V), 0.0), 3.0);\n" +
                    "        baseCol = mix(vec3(0.07, 0.35, 0.58), vec3(0.45, 0.72, 0.92), fresnel * 0.65);\n" +
                    "    }\n" +
                    "    vec3 lit = baseCol * (hemi + ndotl * 0.78);\n" +
                    "    float dist = length(uCamPos - vWorldPos);\n" +
                    "    float fogFactor = 1.0 - exp(-pow(dist * 0.00024, 2.0));\n" +
                    "    vec3 skyFog = vec3(0.67, 0.80, 0.93);\n" +
                    "    vec3 finalCol = mix(lit, skyFog, clamp(fogFactor, 0.0, 0.92));\n" +
                    "    FragColor = vec4(finalCol, 1.0);\n" +
                    "}\n";

    public ShaderProgram() {
        int vs = compile(GL_VERTEX_SHADER, VERTEX_SRC);
        int fs = compile(GL_FRAGMENT_SHADER, FRAGMENT_SRC);
        programId = glCreateProgram();
        glAttachShader(programId, vs);
        glAttachShader(programId, fs);
        glLinkProgram(programId);
        if (glGetProgrami(programId, GL_LINK_STATUS) == GL_FALSE) {
            throw new IllegalStateException("Chyba linkovania shaderu: " + glGetProgramInfoLog(programId));
        }
        glDeleteShader(vs);
        glDeleteShader(fs);
    }

    private static int compile(int type, String src) {
        int id = glCreateShader(type);
        glShaderSource(id, src);
        glCompileShader(id);
        if (glGetShaderi(id, GL_COMPILE_STATUS) == GL_FALSE) {
            throw new IllegalStateException("Chyba kompilacie shaderu: " + glGetShaderInfoLog(id));
        }
        return id;
    }

    public void bind() {
        glUseProgram(programId);
    }

    public void setUniformMat4(String name, Matrix4f mat) {
        int loc = glGetUniformLocation(programId, name);
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer fb = stack.mallocFloat(16);
            mat.get(fb);
            glUniformMatrix4fv(loc, false, fb);
        }
    }

    public void setUniformVec3(String name, Vector3f v) {
        glUniform3f(glGetUniformLocation(programId, name), v.x, v.y, v.z);
    }

    public void setUniformFloat(String name, float val) {
        glUniform1f(glGetUniformLocation(programId, name), val);
    }

    public void setUniformInt(String name, int val) {
        glUniform1i(glGetUniformLocation(programId, name), val);
    }

    @Override
    public void close() {
        glDeleteProgram(programId);
    }
}