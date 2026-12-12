package com.minecraftin.clone.game;

// Track save failures and exit decisions independently of the window and keyboard.
final class SaveController {
    // An exit can proceed after a successful save or after the player confirms a discard.
    enum ExitState { RUNNING, FAILED, CONFIRM_DISCARD, READY }

    // The caller supplies the save action so tests can simulate a failed write.
    @FunctionalInterface
    interface SaveOperation {
        void save() throws Exception;
    }

    private ExitState exitState = ExitState.RUNNING;
    private Exception failure;
    private boolean discarded;
    private double lastSaveMillis;

    // Time each save attempt and keep the latest error for the on-screen warning.
    // An autosave can update the warning without opening or closing the exit prompt.
    boolean attempt(SaveOperation operation, boolean exiting) {
        long started = System.nanoTime();
        try {
            operation.save();
            failure = null;
            if (exiting) exitState = ExitState.READY;
            return true;
        } catch (Exception error) {
            failure = error;
            if (exiting) exitState = ExitState.FAILED;
            return false;
        } finally {
            lastSaveMillis = (System.nanoTime() - started) / 1_000_000.0;
        }
    }

    boolean hasFailure() { return failure != null; }
    Exception failure() { return failure; }
    double lastSaveMillis() { return lastSaveMillis; }
    ExitState exitState() { return exitState; }
    boolean discarded() { return discarded; }
    boolean exitReady() { return exitState == ExitState.READY; }
    boolean exitPromptOpen() { return exitState == ExitState.FAILED || exitState == ExitState.CONFIRM_DISCARD; }

    // Ask for confirmation before allowing an exit that would lose unsaved changes.
    void requestDiscard() {
        if (exitState == ExitState.FAILED) exitState = ExitState.CONFIRM_DISCARD;
    }

    // Allow an exit without saving only if the player has already requested a discard.
    void confirmDiscard() {
        if (exitState == ExitState.CONFIRM_DISCARD) {
            discarded = true;
            exitState = ExitState.READY;
        }
    }

    // Canceling a discard returns to the retry prompt.
    // Canceling the retry prompt returns to the game.
    void cancel() {
        exitState = exitState == ExitState.CONFIRM_DISCARD ? ExitState.FAILED : ExitState.RUNNING;
    }
}
