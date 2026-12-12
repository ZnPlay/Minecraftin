package com.minecraftin.clone.engine;

import org.lwjgl.glfw.GLFWCursorPosCallbackI;
import org.lwjgl.glfw.GLFWKeyCallbackI;
import org.lwjgl.glfw.GLFWMouseButtonCallbackI;
import org.lwjgl.glfw.GLFWScrollCallbackI;
import org.lwjgl.glfw.GLFWWindowFocusCallbackI;

import java.util.Arrays;

import static org.lwjgl.glfw.GLFW.*;

// Keep held input separate from press events that last for one frame.
public final class InputState {
    private final boolean[] keys = new boolean[GLFW_KEY_LAST + 1];

    private final boolean[] keysPressed = new boolean[GLFW_KEY_LAST + 1];

    private final boolean[] mousePressed = new boolean[GLFW_MOUSE_BUTTON_LAST + 1];

    private final boolean[] mouseDown = new boolean[GLFW_MOUSE_BUTTON_LAST + 1];

    // Treat the next cursor event as a new baseline to avoid a large camera jump.
    private boolean firstMouse = true;

    private double lastMouseX;
    private double lastMouseY;

    private double mouseDeltaX;
    private double mouseDeltaY;

    private double scrollDeltaY;

    private boolean focusLost;

    // Keep a press visible for the whole frame even if the key is released before the next update.
    private final GLFWKeyCallbackI keyCallback = (window, key, scancode, action, mods) -> {
        if (key < 0 || key >= keys.length) {
            return;
        }

        if (action == GLFW_PRESS) {
            keys[key] = true;
            keysPressed[key] = true;
        } else if (action == GLFW_RELEASE) {
            keys[key] = false;
        }
    };

    // Track both quick clicks and buttons held across frames.
    private final GLFWMouseButtonCallbackI mouseCallback = (window, button, action, mods) -> {
        if (button < 0 || button >= mousePressed.length) {
            return;
        }

        if (action == GLFW_PRESS) {
            mousePressed[button] = true;
            mouseDown[button] = true;
        } else if (action == GLFW_RELEASE) {
            mouseDown[button] = false;
        }
    };

    private final GLFWCursorPosCallbackI cursorCallback = (window, xpos, ypos) -> {
        // The first position counts as zero movement.
        if (firstMouse) {
            lastMouseX = xpos;
            lastMouseY = ypos;
            firstMouse = false;
        }

        mouseDeltaX += xpos - lastMouseX;
        mouseDeltaY += ypos - lastMouseY;

        lastMouseX = xpos;
        lastMouseY = ypos;
    };

    private final GLFWScrollCallbackI scrollCallback = (window, xOffset, yOffset) -> scrollDeltaY += yOffset;

    // Clear held keys and buttons on focus loss because another window may receive their release events.
    private final GLFWWindowFocusCallbackI focusCallback = (window, focused) -> {
        if (!focused) {
            Arrays.fill(keys, false);
            Arrays.fill(mouseDown, false);
            endFrame();
            focusLost = true;
        }
        // Reset on focus changes so the next cursor position cannot cause a camera jump.
        resetMouseTracking();
    };

    // Register the callbacks that collect input while GLFW processes window events.
    public void attach(long windowHandle) {
        glfwSetKeyCallback(windowHandle, keyCallback);
        glfwSetCursorPosCallback(windowHandle, cursorCallback);
        glfwSetMouseButtonCallback(windowHandle, mouseCallback);
        glfwSetScrollCallback(windowHandle, scrollCallback);
        glfwSetWindowFocusCallback(windowHandle, focusCallback);
    }

    // Report a loss of focus during this frame even if the window has already regained focus.
    public boolean wasFocusLost() {
        return focusLost;
    }

    public boolean isKeyDown(int keyCode) {
        return keyCode >= 0 && keyCode < keys.length && keys[keyCode];
    }

    // A press counts for this frame even if the key has since been released.
    public boolean wasKeyPressed(int keyCode) {
        return keyCode >= 0 && keyCode < keysPressed.length && keysPressed[keyCode];
    }

    // A quick click counts for this frame even when the button is already up.
    public boolean wasMousePressed(int button) {
        return button >= 0 && button < mousePressed.length && mousePressed[button];
    }

    public boolean isMouseDown(int button) {
        return button >= 0 && button < mouseDown.length && mouseDown[button];
    }

    // Return the net horizontal movement in window units across all cursor events since the last reset.
    public double mouseDeltaX() {
        return mouseDeltaX;
    }

    // Return the net vertical movement in window units since the last reset, with positive values downward.
    public double mouseDeltaY() {
        return mouseDeltaY;
    }

    // Measure horizontal cursor position in the same units as the window width for HUD clicks.
    public double mouseX() {
        return lastMouseX;
    }

    // Measure vertical cursor position in the same units as the window height for HUD clicks.
    public double mouseY() {
        return lastMouseY;
    }

    // Return the total vertical scroll since the last read or frame reset, then clear it.
    public double consumeScrollDeltaY() {
        double value = scrollDeltaY;
        scrollDeltaY = 0.0;
        return value;
    }

    // Clear presses, movement and scrolling after the frame while preserving held keys and buttons.
    public void endFrame() {
        focusLost = false;
        Arrays.fill(keysPressed, false);
        Arrays.fill(mousePressed, false);
        scrollDeltaY = 0.0;
        mouseDeltaX = 0.0;
        mouseDeltaY = 0.0;
    }

    // Reset after cursor capture changes so movement is not measured from an old cursor position.
    public void resetMouseTracking() {
        firstMouse = true;
        mouseDeltaX = 0.0;
        mouseDeltaY = 0.0;
    }
}
