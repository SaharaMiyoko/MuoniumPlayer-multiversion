package com.muoniumplayer.ffmpeg.bridge;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.FileLockInterruptionException;

/**
 * {@link FileChannel#lock()} throws {@link FileLockInterruptionException} when the caller
 * thread's interrupt status is already set, and again if it is interrupted while waiting.
 * Playback threads keep that bit after an earlier HTTP cancel; the native install then dies
 * before any audio is decoded. One stale interrupt is dropped so the lock can be taken.
 * A second interrupt is a real cancellation and is propagated with the status restored.
 */
final class NativeFileLocks {
    private NativeFileLocks() { }

    static FileLock lock(FileChannel channel) throws IOException {
        Thread.interrupted();
        try {
            return channel.lock();
        } catch (FileLockInterruptionException first) {
            Thread.interrupted();
            try {
                return channel.lock();
            } catch (FileLockInterruptionException again) {
                Thread.currentThread().interrupt();
                throw again;
            }
        }
    }
}
