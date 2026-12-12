package com.laker.postman.service.collections;

import com.laker.postman.collection.model.CollectionDocument;
import com.laker.postman.collection.model.CollectionNode;
import com.laker.postman.collection.model.RequestGroup;
import org.testng.annotations.Test;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.testng.Assert.assertEquals;

public class CollectionFilePersistenceTest {

    @Test
    public void shouldSaveAndLoadCollectionDocumentWithoutSwingTreeState() throws Exception {
        Path file = Files.createTempFile("collection-file-store", ".json");
        CollectionFilePersistence persistence = new CollectionFilePersistence(file.toString());
        CollectionDocument document = document("group-1", "Group");

        persistence.save(document);
        CollectionDocument loaded = persistence.load();

        assertEquals(loaded.getRoots().size(), 1);
        assertEquals(loaded.getRoots().get(0).asGroup().getId(), "group-1");
    }

    @Test
    public void shouldLoadMissingFileAsEmptyWithoutCreatingIt() throws Exception {
        Path file = Files.createTempDirectory("collection-file-store")
                .resolve("missing-collections.json");
        CollectionFilePersistence persistence = new CollectionFilePersistence(file.toString());

        CollectionDocument loaded = persistence.load();

        assertEquals(loaded.getRoots().size(), 0);
        assertEquals(Files.exists(file), false);
    }

    @Test
    public void shouldSwitchFilePathAndLoadTargetDocument() throws Exception {
        Path firstFile = Files.createTempFile("collection-file-store-first", ".json");
        Path secondFile = Files.createTempFile("collection-file-store-second", ".json");
        CollectionFilePersistence first = new CollectionFilePersistence(firstFile.toString());
        CollectionFilePersistence second = new CollectionFilePersistence(secondFile.toString());
        second.save(document("target-group", "Target"));

        CollectionDocument loaded = first.switchFilePathAndLoad(secondFile.toString());

        assertEquals(loaded.getRoots().get(0).asGroup().getId(), "target-group");
    }

    @Test
    public void shouldKeepUnreadableFileUnchangedAndReturnEmptyDocument() throws Exception {
        Path file = Files.createTempFile("collection-file-store-broken", ".json");
        Files.writeString(file, "[{\"broken\"");
        CollectionFilePersistence persistence = new CollectionFilePersistence(file.toString());

        CollectionDocument loaded = persistence.load();

        assertEquals(loaded.getRoots().size(), 0);
        assertEquals(Files.readString(file), "[{\"broken\"");
    }

    @Test
    public void shouldNotRewriteUnchangedDocumentLoadedFromNonCanonicalFile() throws Exception {
        Path file = Files.createTempFile("collection-file-store-compact", ".json");
        CollectionFilePersistence writer = new CollectionFilePersistence(file.toString());
        writer.save(document("compact-group", "Compact"));
        String compact = Files.readString(file).replaceAll("\\s+", "");
        Files.writeString(file, compact);
        CollectionFilePersistence persistence = new CollectionFilePersistence(file.toString());

        CollectionDocument loaded = persistence.load();
        persistence.save(loaded);
        assertEquals(Files.readString(file), compact);

        loaded.getRoots().get(0).asGroup().setName("Renamed");
        persistence.save(loaded);
        assertEquals(persistence.load().getRoots().get(0).asGroup().getName(), "Renamed");
    }

    @Test
    public void shouldSaveDocumentEditedBeforeFirstSaveOfNonCanonicalFile() throws Exception {
        Path file = Files.createTempFile("collection-file-store-compact-edit", ".json");
        new CollectionFilePersistence(file.toString()).save(document("edit-group", "Original"));
        Files.writeString(file, Files.readString(file).replaceAll("\\s+", ""));
        CollectionFilePersistence persistence = new CollectionFilePersistence(file.toString());

        CollectionDocument loaded = persistence.load();
        loaded.getRoots().get(0).asGroup().setName("Edited");
        persistence.save(loaded);

        assertEquals(persistence.load().getRoots().get(0).asGroup().getName(), "Edited");
    }

    @Test
    public void shouldNotRewriteUnchangedNonAsciiDocumentLoadedFromNonCanonicalFile() throws Exception {
        Path file = Files.createTempFile("collection-file-store-non-ascii", ".json");
        new CollectionFilePersistence(file.toString()).save(document("non-ascii-group", "接口 – Ünïcødé ✓"));
        String compact = Files.readString(file).replaceAll("\\n\\s*", "");
        Files.writeString(file, compact);
        CollectionFilePersistence persistence = new CollectionFilePersistence(file.toString());

        CollectionDocument loaded = persistence.load();
        persistence.save(loaded);

        assertEquals(Files.readString(file), compact);
        assertEquals(loaded.getRoots().get(0).asGroup().getName(), "接口 – Ünïcødé ✓");
    }

    @Test
    public void shouldNotRewriteUnchangedDocumentLoadedFromCanonicalFile() throws Exception {
        Path file = Files.createTempFile("collection-file-store-canonical", ".json");
        new CollectionFilePersistence(file.toString()).save(document("canonical-group", "Canonical"));
        Files.setLastModifiedTime(file, java.nio.file.attribute.FileTime.fromMillis(0));
        CollectionFilePersistence persistence = new CollectionFilePersistence(file.toString());

        persistence.save(persistence.load());

        assertEquals(Files.getLastModifiedTime(file).toMillis(), 0L);
    }

    private CollectionDocument document(String id, String name) {
        RequestGroup group = new RequestGroup(name);
        group.setId(id);
        return new CollectionDocument(List.of(CollectionNode.group(group)));
    }
}
