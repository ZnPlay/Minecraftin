package com.minecraftin.clone.engine;

import com.minecraftin.clone.config.GameConfig;
import org.lwjgl.glfw.Callbacks;
import org.lwjgl.glfw.GLFWErrorCallback;
import org.lwjgl.glfw.GLFWVidMode;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryStack;

import java.nio.IntBuffer;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.system.MemoryUtil.NULL;

// Own the application's GLFW window and OpenGL context.
// Close dependent GPU resources before closing the window.
public final class Window implements AutoCloseable {
    private long handle;

    private int width;

    private int height;

    // Use the window width for cursor input because one window unit can span multiple pixels.
    private int windowWidth;

    // Use the same units for window height and vertical cursor position.
    private int windowHeight;

    private boolean glfwInitialized;

    // Fit the initial window to the primary monitor and activate its OpenGL context.
    // Track changes to both the window size and the number of pixels available for drawing.
    public void create() {
        GLFWErrorCallback.createPrint(System.err).set();

        if (!glfwInit()) {
            throw new IllegalStateException("Unable to initialize GLFW");
        }
        glfwInitialized = true;

        glfwDefaultWindowHints();
        glfwWindowHint(GLFW_CONTEXT_VERSION_MAJOR, 3);
        glfwWindowHint(GLFW_CONTEXT_VERSION_MINOR, 3);
        glfwWindowHint(GLFW_OPENGL_PROFILE, GLFW_OPENGL_CORE_PROFILE);
        glfwWindowHint(GLFW_OPENGL_FORWARD_COMPAT, GLFW_TRUE);
        glfwWindowHint(GLFW_RESIZABLE, GLFW_TRUE);
        glfwWindowHint(GLFW_DECORATED, GLFW_TRUE);

        long monitor = glfwGetPrimaryMonitor();
        GLFWVidMode videoMode = monitor != NULL ? glfwGetVideoMode(monitor) : null;

        if (videoMode != null) {
            // Leave room around the window when the monitor dimensions allow it.
            int availableWidth = Math.max(1, videoMode.width() - 80);
            int availableHeight = Math.max(1, videoMode.height() - 120);

            width = Math.min(GameConfig.WINDOW_WIDTH, availableWidth);
            height = Math.min(GameConfig.WINDOW_HEIGHT, availableHeight);

            int minWidth = Math.min(960, videoMode.width());
            int minHeight = Math.min(640, videoMode.height());
            width = Math.max(width, minWidth);
            height = Math.max(height, minHeight);
        } else {
            width = GameConfig.WINDOW_WIDTH;
            height = GameConfig.WINDOW_HEIGHT;
        }

        windowWidth = width;
        windowHeight = height;

        handle = glfwCreateWindow(width, height, GameConfig.WINDOW_TITLE, NULL, NULL);
        if (handle == NULL) {
            throw new IllegalStateException("Failed to create window");
        }

        if (videoMode != null) {
            int xpos = (videoMode.width() - width) / 2;
            int ypos = (videoMode.height() - height) / 2;
            glfwSetWindowPos(handle, xpos, ypos);
        }

        glfwMakeContextCurrent(handle);

        // Request buffer swaps without waiting for the monitor's next refresh.
        glfwSwapInterval(0);

        GL.createCapabilities();

        refreshFramebufferSize();
        refreshWindowSize();

        glfwSetFramebufferSizeCallback(handle, (w, newWidth, newHeight) -> {
            width = Math.max(newWidth, 1);
            height = Math.max(newHeight, 1);
        });

        glfwSetWindowSizeCallback(handle, (w, newWidth, newHeight) -> {
            windowWidth = Math.max(newWidth, 1);
            windowHeight = Math.max(newHeight, 1);
        });
    }

    public long handle() {
        return handle;
    }

    // Return the drawing width in pixels, which can exceed windowWidth() on a high-DPI display.
    public int width() {
        return width;
    }

    // Return the drawing height in pixels for the OpenGL viewport.
    public int height() {
        return height;
    }

    // Use this width in window coordinates with the horizontal cursor position for click detection.
    public int windowWidth() {
        return windowWidth;
    }

    // Use this height in window coordinates with the vertical cursor position for click detection.
    public int windowHeight() {
        return windowHeight;
    }

    public boolean shouldClose() {
        return glfwWindowShouldClose(handle);
    }

    // Capture hides the cursor and enables unrestricted relative movement for the camera.
    public void captureCursor(boolean capture) {
        glfwSetInputMode(handle, GLFW_CURSOR, capture ? GLFW_CURSOR_DISABLED : GLFW_CURSOR_NORMAL);
    }

    public void pollEvents() {
        glfwPollEvents();
    }

    public void swapBuffers() {
        glfwSwapBuffers(handle);
    }

    // Free the window callbacks and destroy the window if setup reached that stage.
    // Shut down GLFW if it started, then release the error callback.
    @Override
    public void close() {
        if (handle != NULL) {
            Callbacks.glfwFreeCallbacks(handle);
            glfwDestroyWindow(handle);
            GL.setCapabilities(null);
            handle = NULL;
        }

        if (glfwInitialized) {
            glfwTerminate();
            glfwInitialized = false;
        }

        GLFWErrorCallback callback = glfwSetErrorCallback(null);
        if (callback != null) {
            callback.free();
        }
    }

    // Read the drawing area in pixels, which may differ from the window size on high-DPI displays.
    private void refreshFramebufferSize() {
        if (handle == NULL) {
            return;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer framebufferWidth = stack.mallocInt(1);
            IntBuffer framebufferHeight = stack.mallocInt(1);

            glfwGetFramebufferSize(handle, framebufferWidth, framebufferHeight);

            width = Math.max(framebufferWidth.get(0), 1);
            height = Math.max(framebufferHeight.get(0), 1);
        }
    }

    // Use logical window dimensions with cursor coordinates for HUD hit tests.
    private void refreshWindowSize() {
        if (handle == NULL) {
            return;
        }

        try (MemoryStack stack = MemoryStack.stackPush()) {
            IntBuffer currentWidth = stack.mallocInt(1);
            IntBuffer currentHeight = stack.mallocInt(1);

            glfwGetWindowSize(handle, currentWidth, currentHeight);

            windowWidth = Math.max(currentWidth.get(0), 1);
            windowHeight = Math.max(currentHeight.get(0), 1);
        }
    }
}
