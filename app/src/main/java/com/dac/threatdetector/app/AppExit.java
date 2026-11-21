package com.dac.threatdetector.app;

import javafx.application.Platform;

/** Orderly process shutdown. */
final class AppExit {

    private AppExit() {
    }

    static void exit(int code) {
        // Platform.exit starts the toolkit shutdown; WebKit needs a moment to
        // flush its localStorage journal before the hard System.exit kills the
        // process. Without this grace period the last settings write (e.g. a
        // theme change made just before closing) can be lost.
        Platform.exit();
        Thread killer = new Thread(() -> {
            try {
                Thread.sleep(600);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            System.exit(code);
        }, "dac-exit");
        killer.setDaemon(true);
        killer.start();
    }
}
