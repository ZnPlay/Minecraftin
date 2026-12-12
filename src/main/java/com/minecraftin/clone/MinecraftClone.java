package com.minecraftin.clone;

import com.minecraftin.clone.game.Game;

// This class provides the entry point for the desktop game.
public final class MinecraftClone {

    private MinecraftClone() {
    }

    // Let Game.run() manage the window and release resources when the game stops.
    public static void main(String[] args) {
        new Game().run();
    }
}
