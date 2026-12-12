package com.laker.postman.service.collections;

import com.laker.postman.collection.model.CollectionDocument;
import com.laker.postman.util.SafeFileUtil;
import lombok.extern.slf4j.Slf4j;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.Optional;
import java.util.concurrent.ConcurrentHashMap;

@Slf4j
public class CollectionFilePersistence {
    private static final ConcurrentHashMap<String, Object> FILE_LOCKS = new ConcurrentHashMap<>();
    private static final ConcurrentHashMap<String, Boolean> LOADING_STATUS = new ConcurrentHashMap<>();

    private volatile String filePath;

    public CollectionFilePersistence(String filePath) {
        this.filePath = filePath;
    }

    public String getFilePath() {
        return filePath;
    }

    /**
     * Switches only the target file for subsequent saves without reading; used when the new file has already
     * been read in the background and the target is switched on the EDT together with replacing the tree.
     */
    public void switchFilePath(String path) {
        if (path == null || path.isBlank()) {
            return;
        }
        synchronized (FILE_LOCKS.computeIfAbsent(filePath, ignored -> new Object())) {
            this.filePath = path;
        }
    }

    public CollectionDocument load() throws IOException {
        synchronized (fileLock()) {
            setFileLoading(true);
            try {
                File file = new File(filePath);
                Optional<String> content = SafeFileUtil.readForLoad(file.toPath());
                if (content.isEmpty()) {
                    // When the file is missing (for example, it was deleted by switching branches), load an empty
                    // collection and do not create a default file; sample data is written only when a workspace is created.
                    log.info("Collection file not found, loading empty collections without creating it: {}", filePath);
                    return remember(file, CollectionDocument.empty());
                }
                String raw = content.get();
                CollectionDocument document = readOrEmpty(file, raw);
                if (document.getRoots().isEmpty()) {
                    return remember(file, document);
                }
                // Re-serializing a large collection is expensive: the baseline digest is only computed when saved
                // content differs from the text on disk, by re-parsing the text that was read, so it never sees
                // later in-memory edits. The text is kept as UTF-8 bytes until then: a String holding any
                // non-Latin-1 character uses two bytes per character.
                byte[] rawUtf8 = raw.getBytes(StandardCharsets.UTF_8);
                SafeFileUtil.rememberLoaded(file.toPath(), () -> CollectionDocumentJsonCodec.toJson(
                        CollectionDocumentJsonCodec.read(new String(rawUtf8, StandardCharsets.UTF_8))).toStringPretty());
                return document;
            } finally {
                setFileLoading(false);
            }
        }
    }

    public boolean save(CollectionDocument document) {
        if (isFileLoading()) {
            log.warn("Skipping save operation for file '{}' because it is being loaded", filePath);
            return false;
        }

        synchronized (fileLock()) {
            if (isFileLoading()) {
                log.warn("Skipping save operation for file '{}' because it is being loaded (double-check)", filePath);
                return false;
            }
            try {
                saveIgnoringLoadGuard(document);
                log.debug("Saved collection document to: {}", filePath);
                return true;
            } catch (Exception ex) {
                log.error("Error saving collection document to file: {}", filePath, ex);
                return false;
            }
        }
    }

    public void export(CollectionDocument document, File fileToSave) throws IOException {
        CollectionDocumentJsonCodec.write(fileToSave, document);
    }

    public CollectionDocument switchFilePathAndLoad(String path) throws IOException {
        if (path == null || path.isBlank()) {
            return load();
        }

        String oldPath = this.filePath;
        synchronized (FILE_LOCKS.computeIfAbsent(oldPath, ignored -> new Object())) {
            this.filePath = path;
            return load();
        }
    }

    private CollectionDocument readOrEmpty(File file, String content) {
        try {
            return CollectionDocumentJsonCodec.read(content);
        } catch (Exception e) {
            // External edits may leave incomplete JSON: keep the original file and back it up; never overwrite it
            // with default content.
            log.error("Failed to parse collection file, keeping it unchanged: {}", filePath, e);
            SafeFileUtil.backupUnreadable(file.toPath());
            return CollectionDocument.empty();
        }
    }

    /**
     * Uses the load result as the save baseline: unchanged content is not written (a deleted file is not
     * recreated, and a postponed external change is not overwritten);
     */
    private CollectionDocument remember(File file, CollectionDocument document) {
        SafeFileUtil.rememberLoaded(file.toPath(), CollectionDocumentJsonCodec.toJson(document).toStringPretty());
        return document;
    }

    private void saveIgnoringLoadGuard(CollectionDocument document) throws IOException {
        SafeFileUtil.writeIfChanged(Path.of(filePath), CollectionDocumentJsonCodec.toJson(document).toStringPretty());
    }

    private Object fileLock() {
        return FILE_LOCKS.computeIfAbsent(filePath, ignored -> new Object());
    }

    private boolean isFileLoading() {
        return LOADING_STATUS.getOrDefault(filePath, false);
    }

    private void setFileLoading(boolean loading) {
        if (loading) {
            LOADING_STATUS.put(filePath, true);
        } else {
            LOADING_STATUS.remove(filePath);
        }
    }
}
