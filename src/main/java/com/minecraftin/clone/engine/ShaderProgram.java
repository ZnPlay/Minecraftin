package com.minecraftin.clone.engine;

import org.joml.Matrix4f;
import org.joml.Vector3f;
import org.lwjgl.system.MemoryStack;

import java.io.IOException;
import java.io.InputStream;
import java.nio.FloatBuffer;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

import static org.lwjgl.opengl.GL33C.*;

// Manage an OpenGL program that positions vertices and colors the pixels they cover.
// Keep the OpenGL context active while using this class.
public final class ShaderProgram implements AutoCloseable {
    private final int id;

    // A uniform is a named shader input shared across a draw call.
    // Cache its location to avoid asking OpenGL for the same name on every frame.
    private final Map<String, Integer> uniformLocations = new HashMap<>();

    // Link the vertex and fragment shaders into one program and mark both shaders for deletion afterward.
    public ShaderProgram(String vertexResource, String fragmentResource) {
        String vertexSource = loadResource(vertexResource);
        String fragmentSource = loadResource(fragmentResource);
        try (ResourceScope shaders = new ResourceScope()) {
            int vertexShader = compile(GL_VERTEX_SHADER, vertexSource);
            shaders.add(() -> glDeleteShader(vertexShader));
            int fragmentShader = compile(GL_FRAGMENT_SHADER, fragmentSource);
            shaders.add(() -> glDeleteShader(fragmentShader));
            int program = glCreateProgram();
            try {
                glAttachShader(program, vertexShader);
                glAttachShader(program, fragmentShader);
                glLinkProgram(program);
                if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) {
                    throw new IllegalStateException("Program link failed: " + glGetProgramInfoLog(program));
                }
                id = program;
            } catch (RuntimeException | Error e) {
                glDeleteProgram(program);
                throw e;
            }
        }
    }

    // Delete a shader if compilation fails and pass the error back to the caller.
    private static int compile(int type, String source) {
        int shader = glCreateShader(type);
        try {
            glShaderSource(shader, source);
            glCompileShader(shader);
            if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE) {
                throw new IllegalStateException("Shader compile failed: " + glGetShaderInfoLog(shader));
            }
            return shader;
        } catch (RuntimeException | Error e) {
            glDeleteShader(shader);
            throw e;
        }
    }

    // Read the GLSL source as UTF-8 from the application resources, including inside a packaged JAR.
    private static String loadResource(String resourcePath) {
        try (InputStream inputStream = ShaderProgram.class.getResourceAsStream(resourcePath)) {
            if (inputStream == null) {
                throw new IllegalArgumentException("Missing shader resource: " + resourcePath);
            }

            return new String(inputStream.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException e) {
            throw new IllegalStateException("Failed to read shader: " + resourcePath, e);
        }
    }

    // Activate this program before setting its uniforms or drawing with it.
    public void use() {
        glUseProgram(id);
    }

    // Set an integer input such as the texture unit number, skipping uniforms the shader does not use.
    // Set a texture unit or a switch such as the choice between opaque and translucent drawing.
    public void setInt(String name, int value) {
        int location = uniformLocation(name);

        if (location >= 0) {
            glUniform1i(location, value);
        }
    }

    // Set a scalar input such as the fog distance if the shader uses it.
    // Send a single value such as a fog distance if the shader uses that input.
    public void setFloat(String name, float value) {
        int location = uniformLocation(name);

        if (location >= 0) {
            glUniform1f(location, value);
        }
    }

    // Pass three components together for inputs such as a color or a camera position.
    // Send three values together for inputs such as a color or the camera position.
    public void setVec3(String name, Vector3f vec) {
        int location = uniformLocation(name);

        if (location >= 0) {
            glUniform3f(location, vec.x, vec.y, vec.z);
        }
    }

    // Upload the matrix in the column order shared by JOML and OpenGL.
    public void setMat4(String name, Matrix4f matrix) {
        int location = uniformLocation(name);

        if (location < 0) {
            return;
        }

        // Keep the temporary matrix buffer scoped to this upload.
        try (MemoryStack stack = MemoryStack.stackPush()) {
            FloatBuffer buffer = stack.mallocFloat(16);

            matrix.get(buffer);
            glUniformMatrix4fv(location, false, buffer);
        }
    }

    // Cache -1 for missing or unused uniforms so the setters can skip them.
    private int uniformLocation(String name) {
        return uniformLocations.computeIfAbsent(name, key -> glGetUniformLocation(id, key));
    }

    @Override
    public void close() {
        glDeleteProgram(id);
    }
}
