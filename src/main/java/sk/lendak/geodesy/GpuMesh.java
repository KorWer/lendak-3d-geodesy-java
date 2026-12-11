package sk.lendak.geodesy;

import org.lwjgl.system.MemoryUtil;

import java.nio.FloatBuffer;

import static org.lwjgl.opengl.GL15.*;
import static org.lwjgl.opengl.GL20.*;
import static org.lwjgl.opengl.GL30.*;

/**
 * Staticky GPU Vertex Buffer Object (VBO/VAO) pre davkove vykreslovanie tisicok objektov v 1 draw calle.
 * Format vrcholu: [px, py, pz, nx, ny, nz, r, g, b, type] = 10 floatov.
 */
public final class GpuMesh implements AutoCloseable {

    public static final int STRIDE_FLOATS = 10;

    private final int vaoId;
    private final int vboId;
    private final int vertexCount;

    public GpuMesh(float[] vertexData) {
        this.vertexCount = vertexData.length / STRIDE_FLOATS;
        vaoId = glGenVertexArrays();
        vboId = glGenBuffers();

        glBindVertexArray(vaoId);
        glBindBuffer(GL_ARRAY_BUFFER, vboId);

        FloatBuffer buf = MemoryUtil.memAllocFloat(vertexData.length);
        try {
            buf.put(vertexData).flip();
            glBufferData(GL_ARRAY_BUFFER, buf, GL_STATIC_DRAW);
        } finally {
            MemoryUtil.memFree(buf);
        }

        int strideBytes = STRIDE_FLOATS * Float.BYTES;
        glVertexAttribPointer(0, 3, GL_FLOAT, false, strideBytes, 0L);
        glEnableVertexAttribArray(0);

        glVertexAttribPointer(1, 3, GL_FLOAT, false, strideBytes, 3L * Float.BYTES);
        glEnableVertexAttribArray(1);

        glVertexAttribPointer(2, 3, GL_FLOAT, false, strideBytes, 6L * Float.BYTES);
        glEnableVertexAttribArray(2);

        glVertexAttribPointer(3, 1, GL_FLOAT, false, strideBytes, 9L * Float.BYTES);
        glEnableVertexAttribArray(3);

        glBindVertexArray(0);
    }

    public void draw() {
        if (vertexCount == 0) return;
        glBindVertexArray(vaoId);
        glDrawArrays(GL_TRIANGLES, 0, vertexCount);
        glBindVertexArray(0);
    }

    public int getVertexCount() {
        return vertexCount;
    }

    @Override
    public void close() {
        glDeleteBuffers(vboId);
        glDeleteVertexArrays(vaoId);
    }
}