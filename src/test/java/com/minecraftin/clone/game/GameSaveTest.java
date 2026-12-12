package com.minecraftin.clone.game;

import com.minecraftin.clone.world.World;
import java.lang.reflect.InvocationTargetException;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import static org.junit.jupiter.api.Assertions.*;

// These tests check how the game reports save failures during play and shutdown.
final class GameSaveTest {
    @TempDir Path directory;

    // Use a nonempty directory at the save path so the temporary file cannot replace it.
    // The warning should appear with debug text off and disappear after a successful retry.
    @Test
    void actualWriteFailureIsVisibleWithoutF3AndRetryClearsIt() throws Exception {
        Path file = directory.resolve("world.dat");
        try (World world = new World(file, 123)) {
            world.initialize();
            Game game = new Game(world);
            Files.createDirectory(file);
            Path blocker = Files.writeString(file.resolve("blocker"), "preserve me");
            assertEquals(false, invoke(game, "safeSaveWorld", new Class<?>[] {boolean.class}, false));
            String[] lines = (String[]) invoke(game, "buildOverlayLines", new Class<?>[0]);
            assertTrue(lines[0].contains("SAVE FAILED"));
            assertTrue(Files.exists(blocker));
            Files.delete(blocker);
            Files.delete(file);
            assertEquals(true, invoke(game, "safeSaveWorld", new Class<?>[] {boolean.class}, false));
            assertNull(invoke(game, "buildOverlayLines", new Class<?>[0]));
            assertTrue(Files.isRegularFile(file));
        }
    }

    // A failed final save should attach its error to an existing crash or throw it on its own.
    @Test
    void finalSaveFailureIsSuppressedUnderPrimaryCrash() throws Exception {
        Game game = new Game(new World(directory.resolve("unopened.dat"), 123));
        // Set Game.worldInitialized so the game attempts a final save.
        // Leave the World session unopened so World.save() rejects the write.
        var field = Game.class.getDeclaredField("worldInitialized");
        field.setAccessible(true);
        field.setBoolean(game, true);
        RuntimeException primary = new RuntimeException("renderer failure");
        invoke(game, "saveOnUnexpectedExit", new Class<?>[] {Throwable.class}, primary);
        assertEquals("renderer failure", primary.getMessage());
        assertEquals(1, primary.getSuppressed().length);
        assertEquals("Final world save failed", primary.getSuppressed()[0].getMessage());
        InvocationTargetException onlySave = assertThrows(InvocationTargetException.class, () ->
                invoke(game, "saveOnUnexpectedExit", new Class<?>[] {Throwable.class}, (Object) null));
        assertEquals("Final world save failed", onlySave.getCause().getMessage());
    }

    // Call the private save and display methods without starting the game window.
    private static Object invoke(Game game, String name, Class<?>[] types, Object... arguments) throws Exception {
        var method = Game.class.getDeclaredMethod(name, types);
        method.setAccessible(true);
        return method.invoke(game, arguments);
    }
}
