package com.minecraftin.clone.game;

import com.minecraftin.clone.config.GameConfig;
import com.minecraftin.clone.engine.Camera;
import com.minecraftin.clone.engine.InputState;
import com.minecraftin.clone.engine.Window;
import com.minecraftin.clone.engine.ResourceScope;
import com.minecraftin.clone.gameplay.Player;
import com.minecraftin.clone.render.HudRenderer;
import com.minecraftin.clone.render.WorldRenderer;
import com.minecraftin.clone.world.BlockType;
import com.minecraftin.clone.world.RaycastHit;
import com.minecraftin.clone.world.World;
import com.minecraftin.clone.world.WorldBounds;
import org.joml.Vector3f;

import java.nio.file.Paths;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

import static org.lwjgl.glfw.GLFW.*;
import static org.lwjgl.opengl.GL33C.*;

// Run the game from window creation through the last save and resource cleanup.
public final class Game {
    private static final String MODE_LABEL = GameConfig.CREATIVE_MODE_ONLY ? "CREATIVE" : "SURVIVAL";

    // Walking shifts the camera and the targeting ray without shifting the player's collision box.
    private static final float WALK_BOB_VERTICAL_BASE = 0.020f;
    private static final float WALK_BOB_VERTICAL_SCALE = 0.024f;
    private static final float WALK_BOB_HORIZONTAL_FACTOR = 0.60f;
    private static final float WALK_BOB_RESET_SPEED = 8.0f;

    // Keys 1 through 9 select these slots, and the inventory can replace their contents.
    private final BlockType[] hotbar = {
            BlockType.GRASS,
            BlockType.DIRT,
            BlockType.STONE,
            BlockType.COBBLESTONE,
            BlockType.PLANKS,
            BlockType.LOG,
            BlockType.GLASS,
            BlockType.TORCH,
            BlockType.CRAFTING_TABLE
    };

    private final BlockType[] creativeBlocks = BlockType.creativePalette();
    private final int creativeTotalPages = HudRenderer.creativeTotalPages(creativeBlocks.length);

    private final Window window = new Window();
    private final InputState input = new InputState();
    private final Camera camera = new Camera();
    private final Player player = new Player();
    private final World world;

    // Reuse vectors across frames to avoid temporary allocations.
    private final Vector3f tmpCameraRight = new Vector3f();
    private final Vector3f tmpRayOrigin = new Vector3f();
    private final Vector3f tmpRayDirection = new Vector3f();

    private WorldRenderer worldRenderer;
    private HudRenderer hudRenderer;

    private boolean cursorCaptured = false;

    // Ignore world interaction until both mouse buttons are released after capturing the cursor.
    private boolean suppressInteractionUntilRelease;

    private int hotbarIndex;

    // Show the selected block name for this many simulation seconds.
    private static final float HOTBAR_LABEL_SECONDS = 2.0f;
    private float hotbarLabelTimer;

    private boolean creativeInventoryOpen;
    // Remember whether the mouse controlled the camera before the inventory opened.
    private boolean recaptureCursorAfterInventory;
    private int creativeInventoryPage;

    // The chest panel shows empty slots and cannot store or move items.
    private boolean chestOpen;
    private boolean recaptureCursorAfterChest;

    private float breakCooldown;
    private float placeCooldown;
    private float autosaveTimer;
    private final SaveController saves = new SaveController();
    private boolean recaptureAfterSavePrompt;
    private long sampledHeapUsed;
    private long sampledHeapMax = Runtime.getRuntime().maxMemory();
    private long savedFileBytes;

    private int loadedCenterX = Integer.MIN_VALUE;
    private int loadedCenterZ = Integer.MIN_VALUE;

    private RaycastHit targetedBlock;

    private double fpsTimer;
    private int fpsFrames;
    private int lastFps;

    private boolean debugOverlayVisible;

    // Skip the final save if the world failed to load.
    // Only record a new respawn point after placing the player successfully.
    private boolean worldInitialized;
    private boolean playerSpawnInitialized;

    private float walkBobPhase;
    private float walkBobVertical;
    private float walkBobHorizontal;

    public Game() {
        this(new World(Paths.get(GameConfig.WORLD_FILE), GameConfig.DEFAULT_WORLD_SEED));
    }

    Game(World world) {
        this.world = java.util.Objects.requireNonNull(world);
    }

    // Open the window and world, restore the player, then run the game loop.
    // The resource scope releases everything in reverse order even if startup fails.
    public void run() {
        try (ResourceScope resources = new ResourceScope()) {
            // Register the window first so a failed setup still closes it.
            // Graphics resources must be released while the window's OpenGL context is available.
            resources.add(window);
            Throwable primaryFailure = null;
            try {
                window.create();
                input.attach(window.handle());

                initGraphicsState();

                resources.add(world);
                world.initialize();
                worldInitialized = true;

                // The on-screen display shares the world renderer's texture atlas and must close first.
                worldRenderer = resources.add(new WorldRenderer());
                hudRenderer = resources.add(new HudRenderer(worldRenderer.atlas()));

                // Start at the saved exit position if available, or ask the world for a spawn point.
                Vector3f spawn = new Vector3f();
                if (!world.tryGetSavedRespawnPosition(spawn)) {
                    world.defaultSpawn(spawn);
                }

                player.restorePosition(world, spawn.x, spawn.y, spawn.z);
                playerSpawnInitialized = true;
                camera.setRotation(-90.0f, -15.0f);
                updateCameraFromPlayer(0.0f);

                window.captureCursor(false);
                input.resetMouseTracking();

                sampleResources();
                loop();
            } catch (RuntimeException | Error failure) {
                primaryFailure = failure;
                throw failure;
            } finally {
                saveOnUnexpectedExit(primaryFailure);
            }
        }
    }

    // Try one last save if an error interrupts play after the world loads.
    // If saving also fails, attach the save error to the original error so both remain available.
    private void saveOnUnexpectedExit(Throwable primaryFailure) {
        if (!worldInitialized || saves.exitReady()) return;
        try {
            if (playerSpawnInitialized) {
                world.setRespawnPosition(player.position().x, player.position().y, player.position().z);
            }
            if (!safeSaveWorld(false)) {
                throw new IllegalStateException("Final world save failed", saves.failure());
            }
        } catch (RuntimeException | Error saveFailure) {
            if (primaryFailure != null) primaryFailure.addSuppressed(saveFailure);
            else throw saveFailure;
        }
    }

    // Use depth to hide surfaces behind closer ones and use opacity to blend their colors.
    private void initGraphicsState() {
        glEnable(GL_DEPTH_TEST);
        glDepthFunc(GL_LEQUAL);

        glEnable(GL_BLEND);
        glBlendFunc(GL_SRC_ALPHA, GL_ONE_MINUS_SRC_ALPHA);

        // Render both sides of water, glass, and thin block geometry.
        glDisable(GL_CULL_FACE);
    }

    // Read input, update the world and draw each frame.
    // Keep the window open after a failed exit save so the player can choose what to do.
    private void loop() {
        double lastTime = glfwGetTime();

        while (!saves.exitReady()) {
            double now = glfwGetTime();

            // Limit each update to 50 milliseconds so a slow frame cannot move the player too far.
            // Discarding the extra time can make game timers run behind real time.
            float delta = (float) Math.min(0.05, now - lastTime);
            lastTime = now;

            window.pollEvents();
            if (window.shouldClose()) {
                glfwSetWindowShouldClose(window.handle(), false);
                if (!saves.exitPromptOpen()) requestExit();
            }
            if (saves.exitReady()) break;
            handleInputState();
            if (saves.exitReady()) break;

            // Load one extra ring to reduce missing neighbors at the edge of the view.
            // Some diagonal neighbors still fall outside the circular loading radius.
            int playerChunkX = Math.floorDiv((int) Math.floor(player.position().x), GameConfig.CHUNK_SIZE);
            int playerChunkZ = Math.floorDiv((int) Math.floor(player.position().z), GameConfig.CHUNK_SIZE);
            if (playerChunkX != loadedCenterX || playerChunkZ != loadedCenterZ) {
                world.ensureChunksAround(playerChunkX, playerChunkZ, GameConfig.RENDER_DISTANCE_CHUNKS + 1);
                loadedCenterX = playerChunkX;
                loadedCenterZ = playerChunkZ;
            }

            if (cursorCaptured) {
                applyLookFromMouse();
                player.update(input, camera, world, delta);
            }

            updateCameraFromPlayer(delta);
            updateTargetBlock();
            if (cursorCaptured) {
                updateBlockInteraction(delta);
            }

            // The inventory and chest let time and water advance, but the exit prompt pauses both.
            if (!saves.exitPromptOpen()) {
                world.update(delta);
                worldRenderer.update(delta);
            }

            hotbarLabelTimer = Math.max(0.0f, hotbarLabelTimer - delta);

            worldRenderer.render(world, camera, window.width(), window.height(), targetedBlock);
            hudRenderer.render(hotbar, hotbarIndex, hotbarLabelTimer > 0.0f, creativeInventoryOpen, creativeBlocks,
                    creativeInventoryPage, creativeTotalPages, chestOpen, buildOverlayLines(), window.width(), window.height());

            updateDebugTitle(now);

            window.swapBuffers();
            input.endFrame();

            // Check for edits or a new respawn point every 20 seconds unless the exit prompt is open.
            // A save writes all loaded chunks, and a failure stays visible until a save succeeds.
            autosaveTimer += delta;
            if (autosaveTimer >= 20.0f && !saves.exitPromptOpen()) {
                if (world.hasPendingSave()) {
                    safeSaveWorld(false);
                }
                autosaveTimer = 0.0f;
            }
        }
    }

    // While the exit prompt is open, send input only to that prompt.
    // Otherwise, let the active panel handle its controls before any world interaction.
    private void handleInputState() {
        if (saves.exitPromptOpen()) {
            handleSavePrompt();
            return;
        }
        if (saves.hasFailure() && input.wasKeyPressed(GLFW_KEY_R)) {
            safeSaveWorld(false);
        }
        if (input.wasFocusLost() || !cursorCaptured) {
            player.resetControlSequence();
        }
        // Allow F3 in the inventory and chest as well as during play.
        if (input.wasKeyPressed(GLFW_KEY_F3)) {
            debugOverlayVisible = !debugOverlayVisible;
        }

        if (chestOpen) {
            // Consume panel controls here so they cannot also trigger inventory or world actions.
            if (input.wasKeyPressed(GLFW_KEY_E) || input.wasKeyPressed(GLFW_KEY_ESCAPE)) {
                closeChest(true);
            }
            return;
        }

        if (input.wasKeyPressed(GLFW_KEY_E)) {
            if (creativeInventoryOpen) {
                closeCreativeInventory(true);
            } else {
                openCreativeInventory();
            }
        }

        if (creativeInventoryOpen) {
            if (input.wasKeyPressed(GLFW_KEY_ESCAPE)) {
                closeCreativeInventory(true);
            }
            handleHotbarKeySelection();
            // Route clicks to inventory selection while the panel is open.
            handleCreativeInventorySelection();
            return;
        }

        if (input.wasKeyPressed(GLFW_KEY_ESCAPE) && cursorCaptured) {
            setCursorCaptured(false);
        }

        // The click that captures the cursor must not also break the targeted block.
        if (!cursorCaptured && input.wasMousePressed(GLFW_MOUSE_BUTTON_LEFT)) {
            setCursorCaptured(true);
        }

        handleHotbarKeySelection();

        double scroll = input.consumeScrollDeltaY();
        if (scroll != 0.0) {
            int direction = scroll > 0.0 ? -1 : 1;
            hotbarIndex = Math.floorMod(hotbarIndex + direction, hotbar.length);
            hotbarLabelTimer = HOTBAR_LABEL_SECONDS;
        }
    }

    // Reset mouse movement and the Space double-tap timer when switching between aiming and menus.
    private void setCursorCaptured(boolean captured) {
        player.resetControlSequence();
        cursorCaptured = captured;
        if (captured) {
            suppressInteractionUntilRelease = true;
        }
        window.captureCursor(captured);
        input.resetMouseTracking();
    }

    // Map the number keys to hotbar slots and briefly display the chosen block's name.
    private void handleHotbarKeySelection() {
        for (int i = 0; i < hotbar.length && i < 9; i++) {
            int key = GLFW_KEY_1 + i;
            if (input.wasKeyPressed(key)) {
                hotbarIndex = i;
                hotbarLabelTimer = HOTBAR_LABEL_SECONDS;
            }
        }
    }

    // Use the same slot layout as the renderer to copy a clicked block into the active hotbar slot.
    private void handleCreativeInventorySelection() {
        // Scrolling here changes inventory pages while leaving the selected hotbar slot alone.
        double scroll = input.consumeScrollDeltaY();
        if (scroll != 0.0) {
            int direction = scroll > 0.0 ? -1 : 1;
            setCreativeInventoryPage(creativeInventoryPage + direction);
        }

        boolean leftClick = input.wasMousePressed(GLFW_MOUSE_BUTTON_LEFT);
        boolean rightClick = input.wasMousePressed(GLFW_MOUSE_BUTTON_RIGHT);
        if (!leftClick && !rightClick) {
            return;
        }

        int blockIndex = HudRenderer.creativeSlotAt(
                input.mouseX(),
                input.mouseY(),
                window.windowWidth(),
                window.windowHeight(),
                creativeInventoryPage,
                creativeBlocks.length);

        if (blockIndex < 0 || blockIndex >= creativeBlocks.length) {
            return;
        }

        hotbar[hotbarIndex] = creativeBlocks[blockIndex];
        hotbarLabelTimer = HOTBAR_LABEL_SECONDS;

        // Right-click closes the inventory after selection, while left-click keeps it open.
        if (rightClick) {
            closeCreativeInventory(true);
        }
    }

    // Free the cursor and show the page containing the selected block.
    private void openCreativeInventory() {
        recaptureCursorAfterInventory = cursorCaptured;
        creativeInventoryOpen = true;
        setCursorCaptured(false);
        focusCreativePageOnSelectedBlock();
    }

    // Restore camera control only if it was active before opening the inventory and the caller requests it.
    private void closeCreativeInventory(boolean recaptureIfNeeded) {
        if (!creativeInventoryOpen) {
            return;
        }

        creativeInventoryOpen = false;
        if (recaptureIfNeeded && recaptureCursorAfterInventory) {
            setCursorCaptured(true);
        }
        recaptureCursorAfterInventory = false;
    }

    // Close the inventory before opening a chest so only one panel controls the cursor.
    private void openChest() {
        closeCreativeInventory(false);
        recaptureCursorAfterChest = cursorCaptured;
        chestOpen = true;
        setCursorCaptured(false);
    }

    // Skip cursor capture when another prompt needs the mouse after the chest closes.
    private void closeChest(boolean recaptureIfNeeded) {
        if (!chestOpen) {
            return;
        }

        chestOpen = false;
        if (recaptureIfNeeded && recaptureCursorAfterChest) {
            setCursorCaptured(true);
        }
        recaptureCursorAfterChest = false;
    }

    // Find the page containing the active hotbar block, or keep the current page within valid bounds.
    private void focusCreativePageOnSelectedBlock() {
        BlockType selected = hotbar[hotbarIndex];
        for (int i = 0; i < creativeBlocks.length; i++) {
            if (creativeBlocks[i] == selected) {
                creativeInventoryPage = i / HudRenderer.CREATIVE_SLOTS_PER_PAGE;
                return;
            }
        }
        setCreativeInventoryPage(creativeInventoryPage);
    }

    private void setCreativeInventoryPage(int page) {
        creativeInventoryPage = Math.max(0, Math.min(page, creativeTotalPages - 1));
    }

    // Invert the vertical mouse movement so moving the mouse up raises the view.
    private void applyLookFromMouse() {
        float yawDelta = (float) input.mouseDeltaX() * GameConfig.MOUSE_SENSITIVITY;
        float pitchDelta = (float) -input.mouseDeltaY() * GameConfig.MOUSE_SENSITIVITY;
        camera.rotate(yawDelta, pitchDelta);
    }

    // Place the camera at eye level and add the visual motion of walking and climbing steps.
    private void updateCameraFromPlayer(float deltaSeconds) {
        updateWalkBob(deltaSeconds);

        // Apply sideways movement along the camera's right axis so it follows the direction of view.
        Vector3f right = camera.right(tmpCameraRight);
        camera.setPosition(
                player.position().x + right.x * walkBobHorizontal,
                player.position().y + player.eyeHeight() + walkBobVertical + player.stepSmoothingOffset(),
                player.position().z + right.z * walkBobHorizontal);
    }

    // Use walking speed to set the rhythm and size of the camera's up-and-down and sideways motion.
    private void updateWalkBob(float deltaSeconds) {
        if (deltaSeconds <= 0.0f) {
            walkBobVertical = 0.0f;
            walkBobHorizontal = 0.0f;
            return;
        }

        // Ease bobbing back to zero when walking stops or control mode changes.
        if (!cursorCaptured || player.isFlying() || !player.isOnGround()) {
            walkBobVertical = approach(walkBobVertical, 0.0f, WALK_BOB_RESET_SPEED * deltaSeconds);
            walkBobHorizontal = approach(walkBobHorizontal, 0.0f, WALK_BOB_RESET_SPEED * deltaSeconds);
            return;
        }

        float speedRatio = Math.min(player.horizontalSpeed() / Math.max(GameConfig.WALK_SPEED, 0.001f), 1.6f);

        if (speedRatio < 0.06f) {
            walkBobVertical = approach(walkBobVertical, 0.0f, WALK_BOB_RESET_SPEED * deltaSeconds);
            walkBobHorizontal = approach(walkBobHorizontal, 0.0f, WALK_BOB_RESET_SPEED * deltaSeconds);
            return;
        }

        walkBobPhase += deltaSeconds * (8.0f + 4.0f * speedRatio);
        if (walkBobPhase > (float) (Math.PI * 2.0)) {
            walkBobPhase -= (float) (Math.PI * 2.0);
        }

        float amplitude = WALK_BOB_VERTICAL_BASE + WALK_BOB_VERTICAL_SCALE * speedRatio;
        walkBobVertical = (float) Math.sin(walkBobPhase * 2.0f) * amplitude;
        walkBobHorizontal = (float) Math.cos(walkBobPhase) * amplitude * WALK_BOB_HORIZONTAL_FACTOR;
    }

    // Trace a line from the camera to find the block within reach under the crosshair.
    private void updateTargetBlock() {
        tmpRayOrigin.set(camera.position());
        camera.forward(tmpRayDirection);
        targetedBlock = world.raycast(tmpRayOrigin, tmpRayDirection, GameConfig.BLOCK_REACH);
    }

    // Handle breaking before placement so a second action uses the newly exposed target.
    private void updateBlockInteraction(float deltaSeconds) {
        breakCooldown -= deltaSeconds;
        placeCooldown -= deltaSeconds;

        // Wait for both buttons to be released so recapturing the cursor cannot edit the world.
        if (suppressInteractionUntilRelease) {
            if (input.isMouseDown(GLFW_MOUSE_BUTTON_LEFT) || input.isMouseDown(GLFW_MOUSE_BUTTON_RIGHT)) {
                return;
            }
            suppressInteractionUntilRelease = false;
            // Skip this frame even if a press and release arrived together.
            return;
        }

        // A fresh press acts immediately because the delay applies only to held buttons.
        if (input.wasMousePressed(GLFW_MOUSE_BUTTON_LEFT)) {
            breakCooldown = 0.0f;
        }
        if (input.wasMousePressed(GLFW_MOUSE_BUTTON_RIGHT)) {
            placeCooldown = 0.0f;
        }

        // Holding the left button repeats the break action, but bedrock stays intact.
        if (targetedBlock != null
                && (input.wasMousePressed(GLFW_MOUSE_BUTTON_LEFT) || input.isMouseDown(GLFW_MOUSE_BUTTON_LEFT))
                && breakCooldown <= 0.0f) {
            if (targetedBlock.block() != BlockType.BEDROCK) {
                breakTargetedBlock();
                updateTargetBlock();
            }
            breakCooldown = GameConfig.BREAK_COOLDOWN_SECONDS;
        }

        // Right-click interaction takes priority over block placement.
        if (targetedBlock != null
                && (input.wasMousePressed(GLFW_MOUSE_BUTTON_RIGHT) || input.isMouseDown(GLFW_MOUSE_BUTTON_RIGHT))
                && placeCooldown <= 0.0f) {
            if (!interactWithTargetedBlock()) {
                int px = targetedBlock.x() + targetedBlock.normalX();
                int py = targetedBlock.y() + targetedBlock.normalY();
                int pz = targetedBlock.z() + targetedBlock.normalZ();

                placeSelectedBlock(px, py, pz);
            }

            placeCooldown = GameConfig.PLACE_COOLDOWN_SECONDS;
        }
    }

    // Doors, trapdoors and chests use the click even if the player blocks a door from moving.
    private boolean interactWithTargetedBlock() {
        BlockType block = targetedBlock.block();

        if (block.isDoorBlock()) {
            toggleDoorBlock();
            return true;
        }

        if (block.isTrapdoorBlock()) {
            toggleTrapdoorBlock();
            return true;
        }

        if (block == BlockType.CHEST) {
            openChest();
            return true;
        }

        return false;
    }

    // Check that the door halves match and that neither new shape would overlap the player.
    // Update both halves only after these checks pass.
    private void toggleDoorBlock() {
        int x = targetedBlock.x();
        int y = targetedBlock.y();
        int z = targetedBlock.z();
        BlockType hitBlock = targetedBlock.block();
        int bottomY = hitBlock.isDoorTop() ? y - 1 : y;
        BlockType bottom = world.getBlock(x, bottomY, z);
        BlockType top = world.getBlock(x, bottomY + 1, z);

        if (!bottom.isDoorBlock() || bottom.isDoorTop() || top != bottom.matchingDoorHalf()) {
            return;
        }

        BlockType newBottom = bottom.toggledDoorVariant();
        BlockType newTop = newBottom.doorTopVariant();
        if (player.intersectsBlock(x, bottomY, z, newBottom)
                || player.intersectsBlock(x, bottomY + 1, z, newTop)) {
            return;
        }

        world.setBlock(x, bottomY, z, newBottom);
        world.setBlock(x, bottomY + 1, z, newTop);
    }

    // Leave the trapdoor in place if its new shape would overlap the player.
    private void toggleTrapdoorBlock() {
        int x = targetedBlock.x();
        int y = targetedBlock.y();
        int z = targetedBlock.z();
        BlockType next = targetedBlock.block().toggledTrapdoorVariant();

        if (player.intersectsBlock(x, y, z, next)) {
            return;
        }

        world.setBlock(x, y, z, next);
    }

    // Remove the other door half only if it matches the targeted half's orientation and state.
    private void breakTargetedBlock() {
        BlockType block = targetedBlock.block();
        int x = targetedBlock.x();
        int y = targetedBlock.y();
        int z = targetedBlock.z();

        worldRenderer.spawnBlockBreakEffect(world, block, x, y, z);
        world.setBlock(x, y, z, BlockType.AIR);

        if (!block.isDoorBlock()) {
            return;
        }

        int otherY = block.isDoorTop() ? y - 1 : y + 1;
        BlockType other = world.getBlock(x, otherY, z);
        if (other == block.matchingDoorHalf()) {
            worldRenderer.spawnBlockBreakEffect(world, other, x, otherY, z);
            world.setBlock(x, otherY, z, BlockType.AIR);
        }
    }

    // Choose the block's facing before checking whether its shape fits the target space.
    private void placeSelectedBlock(int x, int y, int z) {
        BlockType selected = hotbar[hotbarIndex];
        int facing = selected == BlockType.LADDER ? ladderFacingFromTargetNormal() : facingFromCamera();
        BlockType placed = selected.placedVariantForFacing(facing);

        if (selected.placesAsDoor()) {
            placeDoorBlock(x, y, z, placed);
            return;
        }

        if (!canPlaceAt(x, y, z, placed)) {
            return;
        }

        world.setBlock(x, y, z, placed);
    }

    // Check space for both door halves before placing either one.
    // If placing the top returns false, replace the new bottom half with air.
    // An exception skips this cleanup.
    private void placeDoorBlock(int x, int y, int z, BlockType bottom) {
        BlockType top = bottom.doorTopVariant();
        int topY = y + 1;

        if (!canPlaceAt(x, y, z, bottom) || !canPlaceAt(x, topY, z, top)) {
            return;
        }

        if (world.setBlock(x, y, z, bottom) && !world.setBlock(x, topY, z, top)) {
            world.setBlock(x, y, z, BlockType.AIR);
        }
    }

    // Only air or water can be replaced, and the new shape must leave room for the player.
    // Checking a valid cell can generate and light its chunk even when placement is rejected.
    private boolean canPlaceAt(int x, int y, int z, BlockType type) {
        if (!WorldBounds.containsCell(x, y, z)) {
            return false;
        }

        BlockType current = world.getBlock(x, y, z);
        return (current == BlockType.AIR || current.isWaterBlock()) && !player.intersectsBlock(x, y, z, type);
    }

    // Choose the main horizontal direction of the camera, favoring the Z axis on a tie.
    // BlockType numbers north, east, south and west from 0 through 3.
    private int facingFromCamera() {
        camera.forward(tmpRayDirection);
        float absX = Math.abs(tmpRayDirection.x);
        float absZ = Math.abs(tmpRayDirection.z);

        if (absX > absZ) {
            return tmpRayDirection.x >= 0.0f ? 1 : 3;
        }
        return tmpRayDirection.z >= 0.0f ? 2 : 0;
    }

    // Choose the ladder's side from the hit face, using the camera direction for top or bottom hits.
    private int ladderFacingFromTargetNormal() {
        if (targetedBlock.normalZ() > 0) {
            return 0;
        }
        if (targetedBlock.normalX() < 0) {
            return 1;
        }
        if (targetedBlock.normalZ() < 0) {
            return 2;
        }
        if (targetedBlock.normalX() > 0) {
            return 3;
        }
        return facingFromCamera();
    }

    // Build the F3 display from the player's position and local conditions, or return null if hidden.
    private String[] buildDebugLines() {
        if (!debugOverlayVisible) {
            return null;
        }

        Vector3f position = player.position();
        int blockX = (int) Math.floor(position.x);
        int blockY = (int) Math.floor(position.y);
        int blockZ = (int) Math.floor(position.z);
        int chunkX = Math.floorDiv(blockX, GameConfig.CHUNK_SIZE);
        int chunkZ = Math.floorDiv(blockZ, GameConfig.CHUNK_SIZE);

        // World time zero represents 06:00.
        float dayHours = (6.0f + world.timeOfDay() * 24.0f) % 24.0f;
        int hour = (int) dayHours;
        int minute = (int) ((dayHours - hour) * 60.0f);

        String facing = switch (facingFromCamera()) {
            case 0 -> "north";
            case 1 -> "east";
            case 2 -> "south";
            default -> "west";
        };

        return new String[] {
                "Minecraftin " + lastFps + " fps",
                String.format(Locale.ROOT, "XYZ: %.2f / %.2f / %.2f", position.x, position.y, position.z),
                "Block: " + blockX + " " + blockY + " " + blockZ,
                "Chunk: " + chunkX + " " + chunkZ + " loaded: " + world.chunkCount(),
                "Facing: " + facing,
                "Light: " + world.skyLightAt(blockX, blockY, blockZ) + " sky, "
                        + world.blockLightAt(blockX, blockY, blockZ) + " block",
                String.format(Locale.ROOT, "Time: %02d:%02d", hour, minute),
        };
    }

    // Show the average frame rate and current game state in the window title about once per second.
    private void updateDebugTitle(double now) {
        fpsFrames++;

        if (fpsTimer == 0.0) {
            fpsTimer = now;
        }

        double elapsed = now - fpsTimer;

        if (elapsed >= 1.0) {
            sampleResources();
            int fps = (int) Math.round(fpsFrames / elapsed);
            lastFps = fps;
            BlockType selected = hotbar[hotbarIndex];

            String title = GameConfig.WINDOW_TITLE
                    + " | " + MODE_LABEL
                    + " | Flight: " + (player.isFlying() ? "ON" : "OFF")
                    + " | FPS: " + fps
                    + " | Chunks: " + world.chunkCount()
                    + " | Block: " + selected.displayName();

            glfwSetWindowTitle(window.handle(), title);

            fpsFrames = 0;
            fpsTimer = now;
        }
    }

    // Save the player's location before exiting and release the cursor if the save fails.
    private void requestExit() {
        world.setRespawnPosition(player.position().x, player.position().y, player.position().z);
        if (!safeSaveWorld(true)) {
            recaptureAfterSavePrompt = cursorCaptured;
            closeCreativeInventory(false);
            closeChest(false);
            setCursorCaptured(false);
        }
    }

    // After an exit save fails, R retries and Escape goes back one step.
    // Press D and then Y to confirm leaving without saving.
    private void handleSavePrompt() {
        if (input.wasKeyPressed(GLFW_KEY_ESCAPE)) {
            saves.cancel();
            if (!saves.exitPromptOpen()) setCursorCaptured(recaptureAfterSavePrompt);
        } else if (saves.exitState() == SaveController.ExitState.CONFIRM_DISCARD) {
            if (input.wasKeyPressed(GLFW_KEY_Y)) saves.confirmDiscard();
        } else if (input.wasKeyPressed(GLFW_KEY_R)) {
            safeSaveWorld(true);
        } else if (input.wasKeyPressed(GLFW_KEY_D)) {
            saves.requestDiscard();
        }
    }

    // Record the save result for the next frame and send any error details to the console.
    private boolean safeSaveWorld(boolean exiting) {
        boolean saved = saves.attempt(world::save, exiting);
        if (!saved) {
            System.err.println("World save failed: " + saves.failure().getMessage());
            saves.failure().printStackTrace(System.err);
        }
        sampleResources();
        return saved;
    }

    // Sample Java heap usage and the save file size for the on-screen display.
    private void sampleResources() {
        Runtime runtime = Runtime.getRuntime();
        sampledHeapUsed = runtime.totalMemory() - runtime.freeMemory();
        sampledHeapMax = runtime.maxMemory();
        try {
            var path = Paths.get(GameConfig.WORLD_FILE);
            savedFileBytes = Files.exists(path) ? Files.size(path) : 0;
        } catch (java.io.IOException ignored) {
            // Keep the save result even if the file size is unavailable.
        }
    }

    // Show save errors and resource warnings even when the F3 display is hidden.
    private String[] buildOverlayLines() {
        List<String> lines = new ArrayList<>();
        if (saves.hasFailure()) {
            lines.add("SAVE FAILED - CHANGES ARE NOT SAVED");
            if (saves.exitState() == SaveController.ExitState.CONFIRM_DISCARD) {
                lines.add("DISCARD UNSAVED CHANGES AND EXIT?");
                lines.add("Y: CONFIRM DISCARD   ESC: BACK");
            } else if (saves.exitPromptOpen()) {
                lines.add("R: RETRY SAVE AND EXIT   ESC: RETURN TO GAME");
                lines.add("D: REVIEW DISCARD AND EXIT");
            } else {
                lines.add("R: RETRY SAVE. CHECK DISK SPACE AND PERMISSIONS.");
            }
        }
        if (ResourceBudget.exceeded(world.chunkCount(), sampledHeapUsed, sampledHeapMax, saves.lastSaveMillis())) {
            lines.add("RESOURCE BUDGET REACHED - STOP EXPLORING");
            lines.add("SAVE AND EXIT; BACK UP BEFORE STARTING A NEW WORLD");
        }
        String[] debug = buildDebugLines();
        if (debug != null) {
            java.util.Collections.addAll(lines, debug);
            lines.add(String.format(Locale.ROOT, "Heap: %d / %d MiB (warning at 75%%)",
                    sampledHeapUsed / 1048576, sampledHeapMax / 1048576));
            lines.add(String.format(Locale.ROOT, "Chunk arrays: %d MiB; budget: %d chunks",
                    ResourceBudget.chunkPayloadBytes(world.chunkCount()) / 1048576, ResourceBudget.CHUNK_WARNING));
            lines.add(String.format(Locale.ROOT, "Save: %.1f MiB / %.0f ms (budget: 1000 ms)",
                    savedFileBytes / 1048576.0, saves.lastSaveMillis()));
        }
        return lines.isEmpty() ? null : lines.toArray(String[]::new);
    }

    // Move toward the target by at most delta without overshooting it.
    private float approach(float current, float target, float delta) {
        if (current < target) {
            return Math.min(current + delta, target);
        }
        return Math.max(current - delta, target);
    }
}
