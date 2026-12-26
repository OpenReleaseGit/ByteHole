package app.bytehole.engine;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class RebuildTest {
    @TempDir Path temp;

    @Test
    void keepsTheDataAndClaimsTheRest() throws Exception {
        byte[] data = new byte[(9 << 20) + 123];
        new Random(1).nextBytes(data);
        Path file = Files.write(temp.resolve("part.bin"), data);
        int full = 20 << 20;
        CompletableFuture<IOException> done = new CompletableFuture<>();
        Rebuild rebuild = new Rebuild(java.util.List.of(new Rebuild.Part(file, file, full)));
        rebuild.start(done::complete);
        assertEquals(null, done.get(20, TimeUnit.SECONDS));
        assertArrayEquals(Arrays.copyOf(data, full), Files.readAllBytes(file));
        assertEquals(1, rebuild.fraction());
        assertFalse(rebuild.originalChanged());
        assertFalse(Files.exists(Rebuild.copyOf(file)));
    }

    @Test
    void cancellingLeavesTheOriginalAlone() throws Exception {
        Path file = Files.write(temp.resolve("part.bin"), new byte[] {1, 2, 3});
        Rebuild rebuild = new Rebuild(java.util.List.of(new Rebuild.Part(file, file, 8L << 30)));
        rebuild.start(problem -> { throw new AssertionError("not called after a cancel"); });
        Thread.sleep(50);
        rebuild.cancel();
        rebuild.join(20_000);
        assertArrayEquals(new byte[] {1, 2, 3}, Files.readAllBytes(file));
        assertFalse(Files.exists(Rebuild.copyOf(file)));
    }
}
