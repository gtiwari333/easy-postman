package com.laker.postman.util;

import org.testng.annotations.Test;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

import static org.testng.Assert.assertEquals;
import static org.testng.Assert.assertFalse;
import static org.testng.Assert.assertTrue;

public class SafeFileUtilTest {

    @Test
    public void lazyLoadedContentShouldNotBeSerializedWhenSavedContentMatchesDisk() throws Exception {
        Path target = Files.createTempDirectory("safe-file-lazy").resolve("collections.json");
        Files.writeString(target, "[1]", StandardCharsets.UTF_8);
        SafeFileUtil.readForLoad(target);
        AtomicInteger serializations = new AtomicInteger();
        SafeFileUtil.rememberLoaded(target, () -> {
            serializations.incrementAndGet();
            return "[1]";
        });

        assertFalse(SafeFileUtil.writeIfChanged(target, "[1]"));
        assertEquals(serializations.get(), 0);
    }

    @Test
    public void lazyLoadedContentShouldBeUsedOnceWhenDiskIsNotCanonical() throws Exception {
        Path target = Files.createTempDirectory("safe-file-lazy-canonical").resolve("collections.json");
        Files.writeString(target, "[ 1 ]", StandardCharsets.UTF_8);
        SafeFileUtil.readForLoad(target);
        AtomicInteger serializations = new AtomicInteger();
        SafeFileUtil.rememberLoaded(target, () -> {
            serializations.incrementAndGet();
            return "[1]";
        });

        // In-memory data unchanged: matches the serialized loaded data, so nothing is written
        assertFalse(SafeFileUtil.writeIfChanged(target, "[1]"));
        assertFalse(SafeFileUtil.writeIfChanged(target, "[1]"));
        assertEquals(Files.readString(target), "[ 1 ]");
        assertEquals(serializations.get(), 1);

        assertTrue(SafeFileUtil.writeIfChanged(target, "[2]"));
        assertEquals(Files.readString(target), "[2]");
    }

    @Test
    public void lazyLoadedContentShouldNotRecreateDeletedFile() throws Exception {
        Path target = Files.createTempDirectory("safe-file-lazy-absent").resolve("collections.json");
        assertTrue(SafeFileUtil.readForLoad(target).isEmpty());
        SafeFileUtil.rememberLoaded(target, () -> "[]");

        assertFalse(SafeFileUtil.writeIfChanged(target, "[]"));
        assertFalse(Files.exists(target));
    }

    @Test
    public void writeStringAtomicallyShouldReplaceContentWithoutLeavingTempFiles() throws Exception {
        Path dir = Files.createTempDirectory("safe-file-write");
        Path target = dir.resolve("nested").resolve("collections.json");

        SafeFileUtil.writeStringAtomically(target, "[1]");
        SafeFileUtil.writeStringAtomically(target, "[2]");

        assertEquals(Files.readString(target, StandardCharsets.UTF_8), "[2]");
        try (Stream<Path> files = Files.list(target.getParent())) {
            assertEquals(files.count(), 1L);
        }
    }

    @Test
    public void backupUnreadableShouldKeepOriginalAndDeduplicateSameContent() throws Exception {
        Path dir = Files.createTempDirectory("safe-file-backup");
        Path file = dir.resolve("environments.json");
        Files.writeString(file, "[{broken", StandardCharsets.UTF_8);
        Path backupDir = dir.resolve("backups");

        Optional<Path> first = SafeFileUtil.backupUnreadable(file, backupDir);
        Optional<Path> second = SafeFileUtil.backupUnreadable(file, backupDir);

        assertTrue(first.isPresent());
        assertEquals(second, first);
        assertEquals(Files.readString(file, StandardCharsets.UTF_8), "[{broken");
        assertEquals(Files.readString(first.get(), StandardCharsets.UTF_8), "[{broken");
        try (Stream<Path> backups = Files.list(backupDir)) {
            assertEquals(backups.count(), 1L);
        }
    }

    @Test
    public void backupUnreadableShouldIgnoreMissingFile() throws Exception {
        Path dir = Files.createTempDirectory("safe-file-missing");

        assertFalse(SafeFileUtil.backupUnreadable(dir.resolve("missing.json"), dir.resolve("backups")).isPresent());
    }

    @Test
    public void loadedVersionShouldFollowLatestLoadOrSave() throws Exception {
        Path target = Files.createTempDirectory("safe-file-version").resolve("collections.json");
        SafeFileUtil.writeStringAtomically(target, "[1]");
        String written = SafeFileUtil.fileDigest(target).orElseThrow();
        assertTrue(SafeFileUtil.isLoadedVersion(target.getParent().resolve("./collections.json"), written));

        // After the file is changed externally to [2] and reloaded, going back to the app's previously written [1] is also an external change
        Files.writeString(target, "[2]", StandardCharsets.UTF_8);
        assertEquals(SafeFileUtil.readForLoad(target).orElseThrow(), "[2]");
        SafeFileUtil.rememberLoaded(target, "[2]");
        assertFalse(SafeFileUtil.isLoadedVersion(target, written));
        assertTrue(SafeFileUtil.isLoadedVersion(target, SafeFileUtil.fileDigest(target).orElseThrow()));
    }

    @Test
    public void baselineShouldUseTheBytesThatWereRead() throws Exception {
        Path target = Files.createTempDirectory("safe-file-race").resolve("environments.json");
        Files.writeString(target, "[]", StandardCharsets.UTF_8);
        String content = SafeFileUtil.readForLoad(target).orElseThrow();
        String loaded = SafeFileUtil.digest(content.getBytes(StandardCharsets.UTF_8));
        // The file is rewritten externally after the read completes but before the baseline is recorded
        Files.writeString(target, "[{\"external\":true}]", StandardCharsets.UTF_8);
        SafeFileUtil.rememberLoaded(target, content);

        assertTrue(SafeFileUtil.isLoadedVersion(target, loaded));
        assertFalse(SafeFileUtil.isLoadedVersion(target, SafeFileUtil.fileDigest(target).orElseThrow()));
    }

    @Test
    public void missingFileShouldBeRecordedAsLoadedAbsence() throws Exception {
        Path target = Files.createTempDirectory("safe-file-absent").resolve("mock_servers.json");
        assertTrue(SafeFileUtil.readForLoad(target).isEmpty());
        SafeFileUtil.rememberLoaded(target, "[]");
        assertTrue(SafeFileUtil.isLoadedVersion(target, null));
        // Unchanged empty data does not recreate a deleted file
        assertFalse(SafeFileUtil.writeIfChanged(target, "[]"));
        assertFalse(Files.exists(target));
    }

    @Test
    public void writeIfChangedShouldNotRecreateDeletedFileWhenContentIsUnchanged() throws Exception {
        Path target = Files.createTempDirectory("safe-file-baseline").resolve("performance_config.json");
        SafeFileUtil.rememberLoaded(target, "{}");

        assertFalse(SafeFileUtil.writeIfChanged(target, "{}"));
        assertFalse(Files.exists(target));

        assertTrue(SafeFileUtil.writeIfChanged(target, "{\"a\":1}"));
        assertEquals(Files.readString(target), "{\"a\":1}");
    }

    @Test
    public void overwritingPostponedExternalChangeShouldKeepBackup() throws Exception {
        Path target = Files.createTempDirectory("safe-file-external").resolve("mock_servers.json");
        Files.writeString(target, "[]", StandardCharsets.UTF_8);
        SafeFileUtil.rememberLoaded(target, "[]");
        String external = "[{\"external\":\"" + System.nanoTime() + "\"}]";
        Files.writeString(target, external, StandardCharsets.UTF_8);

        SafeFileUtil.writeStringAtomically(target, "[{\"mine\":true}]");

        assertEquals(Files.readString(target), "[{\"mine\":true}]");
        Path backup;
        try (Stream<Path> files = Files.list(SafeFileUtil.overwrittenBackupDirectory())) {
            backup = files.filter(p -> {
                try {
                    return Files.readString(p).equals(external);
                } catch (Exception e) {
                    return false;
                }
            }).findFirst().orElseThrow();
        }
        Files.delete(backup);

        // The app's own write no longer triggers a backup
        SafeFileUtil.writeStringAtomically(target, "[]");
        try (Stream<Path> files = Files.list(SafeFileUtil.overwrittenBackupDirectory())) {
            assertTrue(files.noneMatch(p -> p.getFileName().toString().startsWith("mock_servers.json")
                    && readQuietly(p).contains("mine")));
        }
    }

    private static String readQuietly(Path path) {
        try {
            return Files.readString(path);
        } catch (Exception e) {
            return "";
        }
    }
}
