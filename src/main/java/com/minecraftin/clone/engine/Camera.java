package com.minecraftin.clone.engine;

import org.joml.Matrix4f;
import org.joml.Vector3f;

// The first-person camera measures horizontal turns (yaw) and vertical tilt (pitch) in degrees.
// Positive Y points up in the game world.
public final class Camera {
    private static final Vector3f WORLD_UP = new Vector3f(0.0f, 1.0f, 0.0f);

    private final Vector3f position = new Vector3f();

    // Recompute direction vectors only after rotation changes.
    private final Vector3f cachedForward = new Vector3f();
    private final Vector3f cachedRight = new Vector3f();

    // Reuse temporary vectors to avoid allocating new ones for each view matrix.
    private final Vector3f tmpForward = new Vector3f();

    private final Vector3f tmpCenter = new Vector3f();

    // Start facing negative Z.
    private float yaw = -90.0f;

    // A pitch of zero points the camera at the horizon.
    private float pitch = 0.0f;

    private boolean directionDirty = true;

    // The returned vector is the camera's position, so changing it also moves the camera.
    public Vector3f position() {
        return position;
    }

    public void setPosition(float x, float y, float z) {
        position.set(x, y, z);
    }

    // Set both angles in degrees and mark the direction vectors for recalculation.
    public void setRotation(float yawDegrees, float pitchDegrees) {
        yaw = yawDegrees;
        pitch = clampPitch(pitchDegrees);
        directionDirty = true;
    }

    // Add the rotation to the current angles and limit how far the camera can tilt.
    public void rotate(float yawDelta, float pitchDelta) {
        yaw += yawDelta;
        pitch = clampPitch(pitch + pitchDelta);
        directionDirty = true;
    }

    // Store the camera's forward direction in the supplied vector and return it with length one.
    public Vector3f forward(Vector3f out) {
        updateDirectionCache();
        return out.set(cachedForward);
    }

    // Store the direction to the camera's right in the supplied vector and return it with length one.
    public Vector3f right(Vector3f out) {
        updateDirectionCache();
        return out.set(cachedRight);
    }

    // Build the view matrix by aiming at a point one unit ahead of the camera.
    public Matrix4f viewMatrix(Matrix4f out) {
        forward(tmpForward);

        tmpCenter.set(position).add(tmpForward);

        return out.identity().lookAt(position, tmpCenter, WORLD_UP);
    }

    // Convert the angles to radians for the trigonometric functions when the camera turns.
    // The cross product gives a direction perpendicular to both forward and up.
    private void updateDirectionCache() {
        if (!directionDirty) {
            return;
        }

        float yawRad = (float) Math.toRadians(yaw);
        float pitchRad = (float) Math.toRadians(pitch);

        cachedForward.x = (float) (Math.cos(yawRad) * Math.cos(pitchRad));
        cachedForward.y = (float) Math.sin(pitchRad);
        cachedForward.z = (float) (Math.sin(yawRad) * Math.cos(pitchRad));

        cachedForward.normalize();
        cachedRight.set(cachedForward).cross(WORLD_UP).normalize();
        directionDirty = false;
    }

    // Stop just short of looking straight up or down so the camera can still tell which way is right.
    private float clampPitch(float angle) {
        return Math.max(-89.9f, Math.min(89.9f, angle));
    }
}
