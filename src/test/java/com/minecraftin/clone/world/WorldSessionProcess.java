package com.minecraftin.clone.world;

import java.nio.file.Path;

// This helper opens a world in a separate Java process so tests exercise the operating system's file lock.
public final class WorldSessionProcess {
    private WorldSessionProcess() {
    }

    // Tell the parent process whether the world opened.
    // In hold mode, wait for input so the parent can try to open the world while it is locked.
    public static void main(String[] args) throws Exception {
        try (World world = new World(Path.of(args[0]), 123)) {
            try {
                world.initialize();
            } catch (IllegalStateException e) {
                System.out.println("REJECTED: " + e.getMessage());
                return;
            }
            System.out.println("OPEN");
            System.out.flush();
            if (args.length > 1 && args[1].equals("hold")) System.in.read();
        }
    }
}
