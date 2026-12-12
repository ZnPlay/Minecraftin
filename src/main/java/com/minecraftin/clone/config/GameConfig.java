package com.minecraftin.clone.config;

// These settings keep world generation, movement, rendering and saved data in sync.
public final class GameConfig {

    public static final int WINDOW_WIDTH = 1600;

    public static final int WINDOW_HEIGHT = 900;

    public static final String WINDOW_TITLE = "Minecraftin Java Clone";

    // The field of view sets the vertical angle visible on screen, in degrees.
    public static final float FOV_DEGREES = 70.0f;

    // Clip geometry whose depth along the camera's viewing direction is below this distance.
    public static final float NEAR_PLANE = 0.05f;

    // The camera clips geometry beyond this distance along its viewing direction.
    // The chunk render radius can limit visibility further.
    public static final float FAR_PLANE = 1200.0f;

    // Each chunk spans this many blocks along both X and Z.
    // Changing the width changes how saved block positions map to array slots.
    public static final int CHUNK_SIZE = 16;

    // The lighting queue uses eight bits for Y, so it can represent layers 0 through 255.
    // Changing the chunk height also changes how many blocks each saved chunk contains.
    public static final int CHUNK_HEIGHT = 128;

    // Measure the horizontal render radius in chunks from the chunk containing the camera.
    public static final int RENDER_DISTANCE_CHUNKS = 10;

    // This flag enables creative flight and selects the mode label.
    // Survival mechanics remain unavailable even when this flag is off.
    public static final boolean CREATIVE_MODE_ONLY = true;

    // Each unit of mouse movement reported by GLFW turns the camera by this many degrees.
    public static final float MOUSE_SENSITIVITY = 0.12f;

    // Walking uses this target speed in blocks per second.
    public static final float WALK_SPEED = 4.317f;

    // The base flight speed is 2.5 times the walking speed.
    public static final float FLY_SPEED = WALK_SPEED * 2.5f;

    // Holding Left Ctrl and W boosts walking, swimming and flight speed.
    // Crouching on land disables the boost.
    public static final float SPRINT_MULTIPLIER = 3.0f;

    // A jump starts with this upward speed in blocks per second.
    // Gravity and the time between updates determine how high the player rises.
    public static final float JUMP_VELOCITY = 9.0f;

    // Gravity sets the downward acceleration in blocks per second squared.
    public static final float GRAVITY = 32.0f;

    // The player's collision box spans this many blocks along both X and Z.
    public static final float PLAYER_WIDTH = 0.6f;

    // This value sets the standing height of the collision box in blocks.
    // Crouching uses a shorter box.
    public static final float PLAYER_HEIGHT = 1.8f;

    // Standing places the eyes this many blocks above the feet before any camera movement.
    public static final float PLAYER_EYE_HEIGHT = 1.62f;

    // The camera can target blocks up to this distance in world units.
    public static final float BLOCK_REACH = 5.0f;

    // Holding the break button repeats the action at this interval in seconds.
    // Pressing it again skips the remaining wait.
    public static final float BREAK_COOLDOWN_SECONDS = 0.25f;

    // Holding the place button repeats the action at this interval in seconds.
    // A new press can place a block or use a door immediately.
    public static final float PLACE_COOLDOWN_SECONDS = 0.2f;

    // The save path starts in the game's working directory.
    // World creates missing parent directories when opening the save.
    public static final String WORLD_FILE = "saves/world.dat";

    // New worlds use this seed so the same coordinates produce the same terrain.
    public static final long DEFAULT_WORLD_SEED = 20260219L;

    // This many seconds of game time take the world from one sunrise to the next.
    public static final float DAY_LENGTH_SECONDS = 1200.0f;

    private GameConfig() {
    }
}
