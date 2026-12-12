package com.laker.postman.util;

import lombok.experimental.UtilityClass;
import lombok.extern.slf4j.Slf4j;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Safe read/write utilities for workspace data files.
 * <p>
 * Data files may be modified externally by IDEs, AI tools or Git, so writes must be atomic replacements and a
 * failed read must preserve the original file: never delete it or overwrite it with default content.
 */
@Slf4j
@UtilityClass
public class SafeFileUtil {

    private static final String ABSENT = "";
    /**
     * Disk state and corresponding in-memory content for each data file at its last load/save, used to skip
     * unchanged writes and to recognize the app's own writes.
     */
    private static final Map<Path, Baseline> BASELINES = new ConcurrentHashMap<>();
    /**
     * Disk digest captured before loading begins: the baseline must correspond to the version actually read;
     * taking the digest after the read could capture a version rewritten externally in the meantime.
     */
    private static final Map<Path, String> LOADING_DIGESTS = new ConcurrentHashMap<>();

    /**
     * @param contentDigest digest of the loaded data serialized in save format; may be computed lazily
     *                      (see {@link #rememberLoaded(Path, Supplier)})
     */
    private record Baseline(String diskDigest, LazyDigest contentDigest) {

        Baseline(String diskDigest, String contentDigest) {
            this(diskDigest, LazyDigest.of(contentDigest));
        }
    }

    /**
     * Content digest computed at most once, on first use.
     */
    private static final class LazyDigest {
        private Supplier<String> content;
        private String digest;

        private LazyDigest(Supplier<String> content, String digest) {
            this.content = content;
            this.digest = digest;
        }

        static LazyDigest of(String digest) {
            return new LazyDigest(null, digest);
        }

        static LazyDigest ofContent(Supplier<String> content) {
            return new LazyDigest(content, null);
        }

        synchronized boolean isPending() {
            return content != null;
        }

        synchronized String get() {
            if (content != null) {
                String value = content.get();
                digest = value == null ? null : digest(value.getBytes(StandardCharsets.UTF_8));
                content = null;
            }
            return digest;
        }
    }

    /**
     * Reads a data file for loading and records the digest of the bytes read as a pending baseline for the
     * subsequent {@link #rememberLoaded} call. The digest and the returned content come from the same read, so the
     * parsed data can never be an older version than the baseline.
     *
     * @return file content; empty when the file does not exist ("does not exist" is also recorded as a baseline)
     */
    public static Optional<String> readForLoad(Path file) throws IOException {
        Path key = registryKey(file);
        if (!Files.isRegularFile(file)) {
            LOADING_DIGESTS.put(key, ABSENT);
            return Optional.empty();
        }
        byte[] bytes = Files.readAllBytes(file);
        LOADING_DIGESTS.put(key, digest(bytes));
        return Optional.of(new String(bytes, StandardCharsets.UTF_8));
    }

    /**
     * Records the load baseline: the on-disk state at load time (a missing file is also a state) and the content
     * serialized in save format from the loaded result. The disk state comes from {@link #readForLoad}; when no
     * load is in progress, the disk state of the existing baseline is reused (only the in-memory content is
     * updated, for example when the UI fills in default data after loading). Only when neither exists is the
     * current disk state read.
     *
     * @param loadedContent the loaded in-memory data serialized in save format; {@code null} when unavailable
     */
    public static void rememberLoaded(Path file, String loadedContent) {
        rememberLoaded(file, LazyDigest.of(
                loadedContent == null ? null : digest(loadedContent.getBytes(StandardCharsets.UTF_8))));
    }

    /**
     * Same as {@link #rememberLoaded(Path, String)}, but the loaded data is only serialized when actually needed:
     * a save whose content equals the disk version read at load time is skipped without serializing anything,
     * which saves a full serialization when loading large files.
     * <p>
     * {@code loadedContent} must serialize the data <b>as loaded</b> (for example by re-parsing the text that was
     * read), never in-memory objects that may be modified afterwards.
     */
    public static void rememberLoaded(Path file, Supplier<String> loadedContent) {
        rememberLoaded(file, loadedContent == null ? LazyDigest.of(null) : LazyDigest.ofContent(loadedContent));
    }

    private static void rememberLoaded(Path file, LazyDigest contentDigest) {
        if (file == null) {
            return;
        }
        Path key = registryKey(file);
        String diskDigest = LOADING_DIGESTS.remove(key);
        if (diskDigest == null) {
            Baseline existing = BASELINES.get(key);
            diskDigest = existing == null ? null : existing.diskDigest();
        }
        BASELINES.put(key, new Baseline(
                diskDigest != null ? diskDigest : fileDigest(file).orElse(ABSENT),
                contentDigest));
    }

    /**
     * Whether the current on-disk content (digest; {@code null} when the file does not exist) is the version most
     * recently loaded or saved by this process, meaning the in-memory data matches the on-disk version and no
     * reload is needed.
     */
    public static boolean isLoadedVersion(Path file, String currentDigest) {
        if (file == null) {
            return false;
        }
        Baseline baseline = BASELINES.get(registryKey(file));
        return baseline != null && baseline.diskDigest().equals(currentDigest == null ? ABSENT : currentDigest);
    }

    /**
     * Does not write when the content matches the load baseline: this avoids recreating a file deleted by Git just
     * because of a switch/exit, and avoids overwriting an external change the user postponed reloading with
     * unmodified in-memory data.
     *
     * @return whether anything was actually written
     */
    public static boolean writeIfChanged(Path target, String content) throws IOException {
        Baseline baseline = BASELINES.get(registryKey(target));
        String contentDigest = digest((content == null ? "" : content).getBytes(StandardCharsets.UTF_8));
        if (baseline != null && isUnchangedSinceLoad(baseline, contentDigest)) {
            return false;
        }
        writeStringAtomically(target, content);
        return true;
    }

    /**
     * While the lazy digest is still pending, content identical to the disk version read at load time is treated as
     * unchanged (the loaded data normally serializes back to exactly that text), so the loaded data need not be
     * serialized; otherwise the loaded-content digest is computed and compared.
     */
    private static boolean isUnchangedSinceLoad(Baseline baseline, String contentDigest) {
        LazyDigest loaded = baseline.contentDigest();
        if (loaded.isPending() && contentDigest.equals(baseline.diskDigest())) {
            return true;
        }
        return Objects.equals(loaded.get(), contentDigest);
    }

    /**
     * Writes to a temporary file in the same directory first, then atomically replaces the target file so external
     * readers never see a half-written file.
     */
    public static void writeStringAtomically(Path target, String content) throws IOException {
        Path absoluteTarget = target.toAbsolutePath();
        Path parent = absoluteTarget.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        Path temporary = Files.createTempFile(parent, "." + absoluteTarget.getFileName(), ".tmp");
        byte[] bytes = (content == null ? "" : content).getBytes(StandardCharsets.UTF_8);
        try {
            Files.write(temporary, bytes);
            backupExternalVersion(absoluteTarget, digest(bytes));
            try {
                Files.move(temporary, absoluteTarget, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temporary, absoluteTarget, StandardCopyOption.REPLACE_EXISTING);
            }
            String written = digest(bytes);
            LOADING_DIGESTS.remove(registryKey(absoluteTarget));
            BASELINES.put(registryKey(absoluteTarget), new Baseline(written, written));
        } finally {
            Files.deleteIfExists(temporary);
        }
    }

    /**
     * When the disk content was modified externally after the last load/save (for example, the user postponed a
     * reload), backs up the external version before overwriting it.
     */
    private static void backupExternalVersion(Path target, String newDigest) {
        Baseline baseline = BASELINES.get(registryKey(target));
        String current = fileDigest(target).orElse(ABSENT);
        if (baseline != null && !current.equals(ABSENT) && !current.equals(baseline.diskDigest())
                && !current.equals(newDigest)) {
            backupUnreadable(target, overwrittenBackupDirectory());
        }
    }

    /**
     * Backs up a data version that is about to be discarded (for example, an external version read during a reload
     * but not adopted because of local edits). The version was already recorded as the load baseline when read, so
     * later saves will not back it up automatically; the caller must do so explicitly.
     */
    public static Optional<Path> backupDiscardedVersion(Path file, String content) {
        if (file == null || content == null) {
            return Optional.empty();
        }
        return writeBackup(file, content.getBytes(StandardCharsets.UTF_8), overwrittenBackupDirectory());
    }

    static Path overwrittenBackupDirectory() {
        return Paths.get(SystemUtil.getEasyPostmanPath(), "backups", "overwritten");
    }

    /**
     * Copies an unparseable data file to a backup directory under the application data directory; the original file
     * is left unchanged. Backups live outside the workspace so they do not pollute the workspace's Git repository.
     */
    public static Optional<Path> backupUnreadable(Path file) {
        return backupUnreadable(file, Paths.get(SystemUtil.getEasyPostmanPath(), "backups", "unreadable"));
    }

    static Optional<Path> backupUnreadable(Path file, Path backupDirectory) {
        if (file == null || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return writeBackup(file, Files.readAllBytes(file), backupDirectory);
        } catch (IOException e) {
            log.error("Failed to back up unreadable data file: {}", file.toAbsolutePath(), e);
            return Optional.empty();
        }
    }

    private static Optional<Path> writeBackup(Path file, byte[] content, Path backupDirectory) {
        try {
            // Name the backup by content digest so repeated backups of the same content keep only one copy.
            String backupName = file.getFileName() + "." + shortDigest(content) + ".bak";
            Path backup = backupDirectory.resolve(backupName);
            if (!Files.exists(backup)) {
                Files.createDirectories(backupDirectory);
                Files.write(backup, content);
            }
            log.warn("Data file backed up: {}, backup: {}", file.toAbsolutePath(), backup);
            return Optional.of(backup);
        } catch (IOException e) {
            log.error("Failed to back up data file: {}", file.toAbsolutePath(), e);
            return Optional.empty();
        }
    }

    /**
     * SHA-256 digest of the file content; empty when the file does not exist or cannot be read.
     */
    public static Optional<String> fileDigest(Path file) {
        if (file == null || !Files.isRegularFile(file)) {
            return Optional.empty();
        }
        try {
            return Optional.of(digest(Files.readAllBytes(file)));
        } catch (IOException e) {
            log.debug("Failed to read file for digest: {}", file, e);
            return Optional.empty();
        }
    }

    public static String digest(byte[] content) {
        return HexFormat.of().formatHex(sha256(content));
    }

    private static Path registryKey(Path file) {
        return file.toAbsolutePath().normalize();
    }

    private static String shortDigest(byte[] content) {
        return HexFormat.of().formatHex(sha256(content), 0, 6);
    }

    private static byte[] sha256(byte[] content) {
        try {
            return MessageDigest.getInstance("SHA-256").digest(content);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
