package com.minecraftin.clone.gameplay;

import com.minecraftin.clone.config.GameConfig;
import com.minecraftin.clone.engine.Camera;
import com.minecraftin.clone.engine.InputState;
import com.minecraftin.clone.world.BlockBounds;
import com.minecraftin.clone.world.BlockType;
import com.minecraftin.clone.world.World;
import com.minecraftin.clone.world.WorldBounds;
import org.joml.Vector3f;

import static org.lwjgl.glfw.GLFW.*;

// Move the player through the world and check the body against nearby blocks.
// The position marks the center of the feet, with eye height measured upward from there.
public final class Player {
    // Check for collisions at short intervals so fast movement is less likely to skip through thin blocks.
    private static final float COLLISION_STEP = 0.04f;

    // Sample just inside the body so rounding at a shared edge does not select an extra cell.
    private static final float EPSILON = 0.001f;

    // The player can step over obstacles up to this height in blocks without jumping.
    private static final float STEP_HEIGHT = 0.58f;

    // Test several heights on the way up so a ceiling can stop a step.
    private static final int STEP_ATTEMPTS = 8;

    // Ladders have no solid collision box, so give the player extra room to grab their edges.
    private static final float LADDER_TOUCH_MARGIN = 0.20f;
    private static final float LADDER_CLIMB_SPEED = 2.35f;

    // Crouching shortens the body immediately and slows walking.
    // The camera lowers gradually so the view stays smooth.
    private static final float CROUCH_HEIGHT = 1.45f;
    private static final float CROUCH_EYE_HEIGHT = 1.25f;
    private static final float CROUCH_SPEED_MULTIPLIER = 0.3f;

    // Eye height moves toward its new level at this many blocks per second.
    private static final float EYE_HEIGHT_TRANSITION_SPEED = 3.0f;

    // Let the camera catch up after a step at this speed in blocks per second.
    private static final float STEP_SMOOTHING_SPEED = 6.0f;

    // Swimming has its own acceleration and drag, and an idle swimmer slowly sinks.
    private static final float WATER_SWIM_SPEED = 2.45f;
    private static final float WATER_VERTICAL_SPEED = 2.8f;
    private static final float WATER_SINK_SPEED = -0.55f;
    private static final float WATER_ACCEL = 12.0f;
    private static final float WATER_DRAG = 8.0f;

    // Two Space presses within this many seconds toggle creative flight.
    private static final float DOUBLE_TAP_SECONDS = 0.28f;

    private final Vector3f position = new Vector3f();

    private final Vector3f velocity = new Vector3f();

    // Reuse movement vectors across frames.
    private final Vector3f tmpWish = new Vector3f();

    private final Vector3f tmpForward = new Vector3f();

    private final Vector3f tmpRight = new Vector3f();

    private final boolean creativeMode = GameConfig.CREATIVE_MODE_ONLY;

    private boolean onGround;

    private boolean flying;

    private boolean crouching;

    private float currentEyeHeight = GameConfig.PLAYER_EYE_HEIGHT;

    // A temporary downward offset keeps the camera from jumping when the body steps up.
    private float stepSmoothingOffset;

    private float timeSinceLastSpaceTap = Float.POSITIVE_INFINITY;

    // This vector is the live position, so editing it bypasses the checks in setPosition().
    public Vector3f position() {
        return position;
    }

    public boolean isFlying() {
        return flying;
    }

    public boolean isOnGround() {
        return onGround;
    }

    public float eyeHeight() {
        return currentEyeHeight;
    }

    public float stepSmoothingOffset() {
        return stepSmoothingOffset;
    }

    public float horizontalSpeed() {
        return (float) Math.sqrt(velocity.x * velocity.x + velocity.z * velocity.z);
    }

    // Move the player's feet to a valid position and reset movement, posture and camera smoothing.
    public void setPosition(float x, float y, float z) {
        WorldBounds.requirePlayerPosition(x, y, z);
        position.set(x, y, z);
        velocity.zero();
        onGround = false;
        flying = false;
        crouching = false;
        currentEyeHeight = GameConfig.PLAYER_EYE_HEIGHT;
        stepSmoothingOffset = 0.0f;
        timeSinceLastSpaceTap = Float.POSITIVE_INFINITY;
    }

    // Restore a crouch if the saved position has room to crouch but too little space to stand.
    // This keeps overlap recovery from pushing the player out of a low passage.
    public void restorePosition(World world, float x, float y, float z) {
        setPosition(x, y, z);
        if (collidesWithHeight(world, x, y, z, GameConfig.PLAYER_HEIGHT)
                && !collidesWithHeight(world, x, y, z, CROUCH_HEIGHT)) {
            crouching = true;
            currentEyeHeight = CROUCH_EYE_HEIGHT;
        }
        resolveIntersections(world);
    }

    // Forget the first Space press so a menu or loss of focus breaks a double tap.
    public void resetControlSequence() {
        timeSinceLastSpaceTap = Float.POSITIVE_INFINITY;
    }

    // Update the player's motion and camera height for up to 50 milliseconds of game time.
    // The game loads nearby chunks first because collision checks can generate missing ones.
    public void update(InputState input, Camera camera, World world, float deltaSeconds) {
        // Callers can change the position vector directly, so check it before looking up any blocks.
        WorldBounds.requirePlayerPosition(position.x, position.y, position.z);
        if (!Float.isFinite(deltaSeconds) || deltaSeconds < 0) {
            throw new IllegalArgumentException("Invalid player timestep: " + deltaSeconds);
        }
        deltaSeconds = Math.min(deltaSeconds, 0.05f);
        // Try to recover from a spawn or loaded position that overlaps solid geometry.
        resolveIntersections(world);

        float targetEyeHeight = crouching ? CROUCH_EYE_HEIGHT : GameConfig.PLAYER_EYE_HEIGHT;
        currentEyeHeight = approach(currentEyeHeight, targetEyeHeight,
                EYE_HEIGHT_TRANSITION_SPEED * deltaSeconds);

        stepSmoothingOffset = approach(stepSmoothingOffset, 0.0f, STEP_SMOOTHING_SPEED * deltaSeconds);

        timeSinceLastSpaceTap += deltaSeconds;

        boolean spacePressed = input.wasKeyPressed(GLFW_KEY_SPACE);

        // Double-tap Space to toggle creative flight, including while swimming.
        if (creativeMode && spacePressed) {
            if (timeSinceLastSpaceTap <= DOUBLE_TAP_SECONDS) {
                flying = !flying;
                timeSinceLastSpaceTap = Float.POSITIVE_INFINITY;

                if (flying) {
                    onGround = false;
                    velocity.y = 0.0f;
                }
            } else {
                timeSinceLastSpaceTap = 0.0f;
            }
        }

        // Flight follows the camera tilt while walking stays level.
        if (creativeMode && flying) {
            updateCrouchState(input, world, false);
            updateCreative(input, camera, world, deltaSeconds);
            return;
        }

        updateGrounded(input, camera, world, deltaSeconds, spacePressed);
    }

    // Try moving the player up to three blocks higher to clear an overlap.
    // Leave the position unchanged if every height tested is blocked.
    private void resolveIntersections(World world) {
        if (!collides(world, position.x, position.y, position.z)) {
            return;
        }

        float originalY = position.y;

        for (int i = 1; i <= 24; i++) {
            float candidateY = originalY + i * 0.125f;

            if (!collides(world, position.x, candidateY, position.z)) {
                position.y = candidateY;
                velocity.y = 0.0f;
                onGround = false;
                return;
            }
        }
    }

    // Combine forward, sideways and vertical input before applying acceleration and checking collisions.
    private void updateCreative(InputState input, Camera camera, World world, float deltaSeconds) {
        Vector3f wish = tmpWish.zero();
        Vector3f forward = camera.forward(tmpForward);
        Vector3f right = camera.right(tmpRight);

        if (input.isKeyDown(GLFW_KEY_W)) {
            wish.add(forward);
        }
        if (input.isKeyDown(GLFW_KEY_S)) {
            wish.sub(forward);
        }
        if (input.isKeyDown(GLFW_KEY_D)) {
            wish.add(right);
        }
        if (input.isKeyDown(GLFW_KEY_A)) {
            wish.sub(right);
        }
        if (input.isKeyDown(GLFW_KEY_SPACE)) {
            wish.add(0.0f, 1.0f, 0.0f);
        }
        if (input.isKeyDown(GLFW_KEY_LEFT_SHIFT)) {
            wish.add(0.0f, -1.0f, 0.0f);
        }

        // Apply the flight speed boost only while Left Ctrl and W are held.
        float targetSpeed = GameConfig.FLY_SPEED;
        if (input.isKeyDown(GLFW_KEY_LEFT_CONTROL) && input.isKeyDown(GLFW_KEY_W)) {
            targetSpeed *= GameConfig.SPRINT_MULTIPLIER;
        }

        // Normalize combined input so diagonal flight does not increase target speed.
        if (wish.lengthSquared() > 0.0001f) {
            wish.normalize(targetSpeed);
        } else {
            wish.zero();
        }

        // Approach the target velocity gradually for smoother flight control.
        float accel = 28.0f;
        velocity.x = approach(velocity.x, wish.x, accel * deltaSeconds);
        velocity.y = approach(velocity.y, wish.y, accel * deltaSeconds);
        velocity.z = approach(velocity.z, wish.z, accel * deltaSeconds);

        // Move one axis at a time so the player can slide along a wall instead of stopping completely.
        moveOnAxis(world, velocity.x * deltaSeconds, 0.0f, 0.0f);
        moveOnAxis(world, 0.0f, velocity.y * deltaSeconds, 0.0f);
        moveOnAxis(world, 0.0f, 0.0f, velocity.z * deltaSeconds);

        onGround = false;
    }

    // Handle movement outside flight, giving ladder contact priority over swimming and ordinary gravity.
    private void updateGrounded(InputState input, Camera camera, World world, float deltaSeconds,
            boolean spacePressed) {
        Vector3f wish = tmpWish.zero();

        Vector3f forward = camera.forward(tmpForward);
        forward.y = 0.0f;
        // Keep forward speed steady even when the camera points almost straight up or down.
        forward.normalize();

        Vector3f right = camera.right(tmpRight);
        right.y = 0.0f;
        if (right.lengthSquared() > 0.0001f) {
            right.normalize();
        }

        boolean touchingLadder = isTouchingLadder(world);
        boolean inWater = !touchingLadder && isInWater(world);
        updateCrouchState(input, world, !touchingLadder && !inWater);

        if (input.isKeyDown(GLFW_KEY_W)) {
            wish.add(forward);
        }
        if (input.isKeyDown(GLFW_KEY_S)) {
            wish.sub(forward);
        }
        if (input.isKeyDown(GLFW_KEY_D)) {
            wish.add(right);
        }
        if (input.isKeyDown(GLFW_KEY_A)) {
            wish.sub(right);
        }

        // Crouching slows movement outside water and takes priority over sprinting.
        float targetSpeed = inWater ? WATER_SWIM_SPEED : GameConfig.WALK_SPEED;
        if (!inWater && crouching) {
            targetSpeed *= CROUCH_SPEED_MULTIPLIER;
        } else if (input.isKeyDown(GLFW_KEY_LEFT_CONTROL) && input.isKeyDown(GLFW_KEY_W)) {
            targetSpeed *= GameConfig.SPRINT_MULTIPLIER;
        }

        if (wish.lengthSquared() > 0.0001f) {
            wish.normalize(targetSpeed);

            // Allow faster changes of direction on the ground than in water or in the air.
            float accel = inWater ? WATER_ACCEL : (onGround ? 34.0f : 10.0f);
            velocity.x = approach(velocity.x, wish.x, accel * deltaSeconds);
            velocity.z = approach(velocity.z, wish.z, accel * deltaSeconds);
        } else if (inWater) {
            float drag = WATER_DRAG * deltaSeconds;
            velocity.x = approach(velocity.x, 0.0f, drag);
            velocity.z = approach(velocity.z, 0.0f, drag);
        } else if (onGround) {
            // With no horizontal input, ground friction slows the player while airborne motion continues.
            float friction = 20.0f * deltaSeconds;
            velocity.x = approach(velocity.x, 0.0f, friction);
            velocity.z = approach(velocity.z, 0.0f, friction);
        }

        if (touchingLadder) {
            // Climb with W or Space and descend with S or Left Shift.
            float climbInput = 0.0f;
            if (input.isKeyDown(GLFW_KEY_W) || input.isKeyDown(GLFW_KEY_SPACE)) {
                climbInput += 1.0f;
            }
            if (input.isKeyDown(GLFW_KEY_S) || input.isKeyDown(GLFW_KEY_LEFT_SHIFT)) {
                climbInput -= 1.0f;
            }

            velocity.y = climbInput * LADDER_CLIMB_SPEED;
            moveOnAxis(world, velocity.x * deltaSeconds, 0.0f, 0.0f);
            onGround = false;
            moveOnAxis(world, 0.0f, velocity.y * deltaSeconds, 0.0f);
            moveOnAxis(world, 0.0f, 0.0f, velocity.z * deltaSeconds);
            return;
        }

        if (inWater) {
            updateSwimming(input, world, deltaSeconds);
            return;
        }

        if (onGround && spacePressed) {
            velocity.y = GameConfig.JUMP_VELOCITY;
            onGround = false;
        }

        velocity.y -= GameConfig.GRAVITY * deltaSeconds;

        // Cap downward speed at 78.4 blocks per second.
        if (velocity.y < -78.4f) {
            velocity.y = -78.4f;
        }

        // Resolve axes separately so blocked motion can slide along nearby surfaces.
        moveOnAxis(world, velocity.x * deltaSeconds, 0.0f, 0.0f);

        // Clear the previous ground state before checking whether the player lands this frame.
        onGround = false;

        moveOnAxis(world, 0.0f, velocity.y * deltaSeconds, 0.0f);
        moveOnAxis(world, 0.0f, 0.0f, velocity.z * deltaSeconds);

        // Keep the walking player above the bottom bedrock layer.
        if (position.y < 1.1f) {
            position.y = 1.1f;
            velocity.y = Math.max(0.0f, velocity.y);
            onGround = true;
        }
    }

    // Check whether placing or turning this block would put any of its solid parts inside the player.
    public boolean intersectsBlock(int x, int y, int z, BlockType type) {
        float half = GameConfig.PLAYER_WIDTH * 0.5f;
        float minX = position.x - half;
        float maxX = position.x + half;
        float minY = position.y;
        float maxY = position.y + playerHeight();
        float minZ = position.z - half;
        float maxZ = position.z + half;

        for (BlockBounds bounds : type.collisionBoxes()) {
            if (bounds.intersectsWorldBox(x, y, z, minX, minY, minZ, maxX, maxY, maxZ)) {
                return true;
            }
        }
        return false;
    }

    // Test the visible ladder shape against a slightly wider body so its edges are easy to grab.
    private boolean isTouchingLadder(World world) {
        float half = GameConfig.PLAYER_WIDTH * 0.5f;
        float minX = position.x - half - LADDER_TOUCH_MARGIN;
        float maxX = position.x + half + LADDER_TOUCH_MARGIN;
        float minY = position.y + EPSILON;
        float maxY = position.y + playerHeight() - EPSILON;
        float minZ = position.z - half - LADDER_TOUCH_MARGIN;
        float maxZ = position.z + half + LADDER_TOUCH_MARGIN;

        int blockMinX = fastFloor(minX);
        int blockMaxX = fastFloor(maxX);
        int blockMinY = fastFloor(minY);
        int blockMaxY = fastFloor(maxY);
        int blockMinZ = fastFloor(minZ);
        int blockMaxZ = fastFloor(maxZ);

        for (int by = blockMinY; by <= blockMaxY; by++) {
            for (int bz = blockMinZ; bz <= blockMaxZ; bz++) {
                for (int bx = blockMinX; bx <= blockMaxX; bx++) {
                    BlockType block = WorldBounds.containsBlock(bx, bz)
                            ? world.getBlock(bx, by, bz) : BlockType.BEDROCK;
                    if (!block.isLadderBlock()) {
                        continue;
                    }

                    for (BlockBounds bounds : block.renderBoxes()) {
                        if (bounds.intersectsWorldBox(bx, by, bz, minX, minY, minZ, maxX, maxY, maxZ)) {
                            return true;
                        }
                    }
                }
            }
        }

        return false;
    }

    // A crouch can start on the ground or in midair unless the player is flying, climbing or swimming.
    // Keep the body short until there is room to stand, even after the key is released.
    private void updateCrouchState(InputState input, World world, boolean canCrouch) {
        if (canCrouch && input.isKeyDown(GLFW_KEY_LEFT_SHIFT)) {
            crouching = true;
            return;
        }

        if (crouching && !collidesWithHeight(world, position.x, position.y, position.z, GameConfig.PLAYER_HEIGHT)) {
            crouching = false;
        }
    }

    // Use Space to rise and Left Shift to dive while swimming.
    // With neither key or both keys down, ease into a slow descent.
    private void updateSwimming(InputState input, World world, float deltaSeconds) {
        float verticalInput = 0.0f;
        if (input.isKeyDown(GLFW_KEY_SPACE)) {
            verticalInput += 1.0f;
        }
        if (input.isKeyDown(GLFW_KEY_LEFT_SHIFT)) {
            verticalInput -= 1.0f;
        }

        float targetVertical = verticalInput != 0.0f ? verticalInput * WATER_VERTICAL_SPEED : WATER_SINK_SPEED;
        velocity.y = approach(velocity.y, targetVertical, WATER_ACCEL * deltaSeconds);

        moveOnAxis(world, velocity.x * deltaSeconds, 0.0f, 0.0f);
        onGround = false;
        moveOnAxis(world, 0.0f, velocity.y * deltaSeconds, 0.0f);
        moveOnAxis(world, 0.0f, 0.0f, velocity.z * deltaSeconds);
    }

    // Look for a water block overlapping the body, starting just above the feet.
    // Water sources and flows of every strength count as full cells when checking for swimming.
    private boolean isInWater(World world) {
        float half = GameConfig.PLAYER_WIDTH * 0.5f;
        float minWorldX = position.x - half + EPSILON;
        float minWorldY = position.y + 0.08f;
        float minWorldZ = position.z - half + EPSILON;
        float maxWorldX = position.x + half - EPSILON;
        float maxWorldY = position.y + playerHeight() - EPSILON;
        float maxWorldZ = position.z + half - EPSILON;

        int minX = fastFloor(minWorldX);
        int maxX = fastFloor(maxWorldX);
        int minY = fastFloor(minWorldY);
        int maxY = fastFloor(maxWorldY);
        int minZ = fastFloor(minWorldZ);
        int maxZ = fastFloor(maxWorldZ);

        for (int by = minY; by <= maxY; by++) {
            for (int bz = minZ; bz <= maxZ; bz++) {
                for (int bx = minX; bx <= maxX; bx++) {
                    if (WorldBounds.containsBlock(bx, bz) && world.getBlock(bx, by, bz).isWaterBlock()) {
                        return true;
                    }
                }
            }
        }

        return false;
    }

    // Pass movement along just one axis so a collision stops only that part of the motion.
    // Check each short step before changing the player's position.
    private void moveOnAxis(World world, float dx, float dy, float dz) {
        float distance = Math.abs(dx) + Math.abs(dy) + Math.abs(dz);

        if (distance < 1e-6f) {
            return;
        }

        int steps = Math.max(1, (int) Math.ceil(distance / COLLISION_STEP));
        float stepX = dx / steps;
        float stepY = dy / steps;
        float stepZ = dz / steps;

        for (int i = 0; i < steps; i++) {
            float targetX = position.x + stepX;
            float targetY = position.y + stepY;
            float targetZ = position.z + stepZ;

            if (!collides(world, targetX, targetY, targetZ)) {
                position.set(targetX, targetY, targetZ);
                continue;
            }

            // Outside flight, try stepping over an obstacle if there is support below.
            if (!flying && dy == 0.0f && tryStepUp(world, targetX, targetZ)) {
                continue;
            }

            if (stepX != 0.0f) {
                velocity.x = 0.0f;
            }
            if (stepY != 0.0f) {
                if (stepY < 0.0f) {
                    onGround = true;
                }
                velocity.y = 0.0f;
            }
            if (stepZ != 0.0f) {
                velocity.z = 0.0f;
            }

            return;
        }
    }

    // Try a step only when the player has support below and is not moving upward.
    // Check the space overhead before trying to move sideways at each new height.
    private boolean tryStepUp(World world, float targetX, float targetZ) {
        if (velocity.y > 0.0f || !collides(world, position.x, position.y - COLLISION_STEP, position.z)) {
            return false;
        }
        for (int i = 1; i <= STEP_ATTEMPTS; i++) {
            float candidateY = position.y + (STEP_HEIGHT * i / STEP_ATTEMPTS);
            if (collides(world, position.x, candidateY, position.z)) {
                return false;
            }
            if (!collides(world, targetX, candidateY, targetZ)) {
                // Move the body now and let the camera rise gradually.
                stepSmoothingOffset = Math.max(-1.0f, stepSmoothingOffset - (candidateY - position.y));
                position.set(targetX, candidateY, targetZ);
                onGround = false;
                return true;
            }
        }
        return false;
    }

    private boolean collides(World world, float x, float y, float z) {
        return collidesWithHeight(world, x, y, z, playerHeight());
    }

    // Test whether the player's body fits at a given height, treating the world boundary as solid.
    // Use standing height here to check clearance before leaving a crouch.
    private boolean collidesWithHeight(World world, float x, float y, float z, float height) {
        if (!WorldBounds.containsPlayerPosition(x, y, z)) return true;
        float half = GameConfig.PLAYER_WIDTH * 0.5f;
        float minWorldX = x - half;
        float minWorldY = y;
        float minWorldZ = z - half;
        float maxWorldX = x + half;
        float maxWorldY = y + height;
        float maxWorldZ = z + half;

        // Sample just inside the body so touching a cell edge alone does not count as entering it.
        int minX = fastFloor(minWorldX + EPSILON);
        int maxX = fastFloor(maxWorldX - EPSILON);
        // Include the cell below the feet because fence posts extend above their own cell.
        int minY = fastFloor(minWorldY + EPSILON) - 1;
        int maxY = fastFloor(maxWorldY - EPSILON);
        int minZ = fastFloor(minWorldZ + EPSILON);
        int maxZ = fastFloor(maxWorldZ - EPSILON);

        // Check each solid part separately because a block can occupy only part of its cell.
        for (int by = minY; by <= maxY; by++) {
            for (int bz = minZ; bz <= maxZ; bz++) {
                for (int bx = minX; bx <= maxX; bx++) {
                    BlockType block = WorldBounds.containsBlock(bx, bz)
                            ? world.getBlock(bx, by, bz) : BlockType.BEDROCK;
                    for (BlockBounds bounds : block.collisionBoxes()) {
                        if (bounds.intersectsWorldBox(bx, by, bz,
                                minWorldX, minWorldY, minWorldZ,
                                maxWorldX, maxWorldY, maxWorldZ)) {
                            return true;
                        }
                    }
                }
            }
        }

        return false;
    }

    private float playerHeight() {
        return crouching ? CROUCH_HEIGHT : GameConfig.PLAYER_HEIGHT;
    }

    // Limit each change so velocity or camera height reaches its target without overshooting.
    private float approach(float current, float target, float delta) {
        if (current < target) {
            return Math.min(current + delta, target);
        }
        return Math.max(current - delta, target);
    }

    // Round down so a position just west of X = 0 belongs to block -1.
    private int fastFloor(float value) {
        int i = (int) value;
        return value < i ? i - 1 : i;
    }
}
