package app.greedy.ui;

import static org.lwjgl.opengl.GL33C.*;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.Map;

/** A linked GLSL program loaded from resources. */
final class Shader {
    private final int program;
    private final Map<String, Integer> uniforms = new HashMap<>();

    Shader(String vertex, String fragment) {
        int vs = compile(GL_VERTEX_SHADER, vertex), fs = compile(GL_FRAGMENT_SHADER, fragment);
        program = glCreateProgram();
        glAttachShader(program, vs);
        glAttachShader(program, fs);
        glLinkProgram(program);
        glDeleteShader(vs);
        glDeleteShader(fs);
        if (glGetProgrami(program, GL_LINK_STATUS) == GL_FALSE) {
            throw new IllegalStateException(vertex + " + " + fragment + ": " + glGetProgramInfoLog(program));
        }
    }

    Shader use() {
        glUseProgram(program);
        return this;
    }

    Shader set(String name, float value) { glUniform1f(at(name), value); return this; }
    Shader set(String name, int value) { glUniform1i(at(name), value); return this; }
    Shader set(String name, float x, float y) { glUniform2f(at(name), x, y); return this; }
    Shader set(String name, float[] values) { glUniform1fv(at(name), values); return this; }
    Shader matrix(String name, float[] columns) { glUniformMatrix3fv(at(name), false, columns); return this; }

    private int at(String name) {
        return uniforms.computeIfAbsent(name, n -> glGetUniformLocation(program, n));
    }

    private static int compile(int type, String name) {
        int shader = glCreateShader(type);
        try (InputStream in = Shader.class.getResourceAsStream("/shaders/" + name)) {
            if (in == null) throw new IllegalStateException("Missing shader " + name);
            glShaderSource(shader, new String(in.readAllBytes(), StandardCharsets.UTF_8));
        } catch (IOException e) {
            throw new IllegalStateException("Cannot read shader " + name, e);
        }
        glCompileShader(shader);
        if (glGetShaderi(shader, GL_COMPILE_STATUS) == GL_FALSE) {
            throw new IllegalStateException(name + ": " + glGetShaderInfoLog(shader));
        }
        return shader;
    }
}
