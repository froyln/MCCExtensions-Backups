package dev.mccextensions.backups;

import dev.mccextensions.api.ExtensionMetadata;
import dev.mccextensions.api.command.TextComponent;
import dev.mccextensions.api.event.TickEvent;
import dev.mccextensions.testkit.MockServerHarness;
import dev.mccextensions.testkit.TestCommandSender;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.io.DataOutputStream;
import java.io.IOException;
import java.util.zip.GZIPOutputStream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class BackupsTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    private final BackupsExtension ext = new BackupsExtension();
    private final TestCommandSender op = TestCommandSender.player("Admin", 2);
    private MockServerHarness harness;
    private Path root;
    private Path slots;
    private Path level;

    @org.junit.Before
    public void setup() throws Exception {
        root = tmp.newFolder().toPath();
        harness = new MockServerHarness(root);
        slots = root.resolve("data/backups/slots");
        level = harness.worldDirectory().resolve("level.dat");
        try (DataOutputStream out = new DataOutputStream(new GZIPOutputStream(Files.newOutputStream(level)))) {
            out.writeByte(10);
            out.writeUTF("");
            out.writeByte(10);
            out.writeUTF("Data");
            out.writeByte(8);
            out.writeUTF("LevelName");
            out.writeUTF("Test world");
            out.writeByte(9);
            out.writeUTF("Pos");
            out.writeByte(6);
            out.writeInt(3);
            out.writeDouble(1);
            out.writeDouble(64);
            out.writeDouble(1);
            out.writeByte(11);
            out.writeUTF("Coordinates");
            out.writeInt(2);
            out.writeInt(10);
            out.writeInt(-10);
            out.writeByte(0);
            out.writeByte(0);
        }
        harness.loadExtension(ext, metadata());
    }

    @org.junit.After
    public void releaseLocks() {
        harness.shutdownExtension(ext);
    }

    private static ExtensionMetadata metadata() {
        return ExtensionMetadata.parse("{"
                + "\"schemaVersion\":1,\"id\":\"backups\",\"name\":\"Backups\",\"version\":\"1.0.0\","
                + "\"javaVersion\":8,\"entrypoint\":\"dev.mccextensions.backups.BackupsExtension\",\"apiVersion\":\"^1.0.0\"}");
    }

    @Test
    public void createsConsistentBackupAndStagesRestoreSafely() throws Exception {
        Files.createFile(harness.worldDirectory().resolve("session.lock"));
        Files.write(harness.worldDirectory().resolve("carpet.conf"), "pushLimit 16\n".getBytes(StandardCharsets.UTF_8));

        harness.executeCommand(op, "/backup make before perimeter");
        assertEquals(1, harness.broadcasts().size());
        assertTrue(harness.broadcasts().get(0).contains("The server is saving a backup"));
        assertEquals(1, ext.listSlotNames().size());
        String slot = ext.listSlotNames().get(0);
        assertTrue(op.plainMessages().get(0).matches(
                java.util.regex.Pattern.quote("[Backups] Created backup slot: ") + slot + " in [0-9]+[.][0-9]{3} seconds[.]"));

        harness.executeCommand(op, "/backup restore " + slot);
        harness.executeCommand(op, "/backup confirm");
        assertTrue(harness.isShutdownRequested());
        assertNotNull(harness.lastStagedRestoreArchive());
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(harness.lastStagedRestoreArchive().toFile())) {
            assertEquals(Files.size(level), zip.getEntry("level.dat").getSize());
            assertNotNull(zip.getEntry("carpet.conf"));
            assertNull(zip.getEntry("session.lock"));
        }
    }

    @Test
    public void refusesLiveRestoreUnderMcdr() throws Exception {

        harness.setManagedByExternal(true);
        String slot = ext.makeBackup("mcdr-test");
        harness.executeCommand(op, "/backup restore " + slot);
        harness.executeCommand(op, "/backup confirm");
        assertFalse(harness.isShutdownRequested());
        assertTrue(op.plainMessages().get(0).contains("MCDReforged"));
        assertTrue(op.plainMessages().get(0).contains(slot + ".zip"));
        assertNull(harness.lastStagedRestoreArchive());
    }

    @Test
    public void failedSnapshotLeavesNoTemporaryArchive() throws Exception {
        Files.createSymbolicLink(harness.worldDirectory().resolve("broken"), root.resolve("missing"));
        try {
            ext.makeBackup("");
            fail("Expected unreadable world file");
        } catch (java.io.IOException expected) {
            try (java.util.stream.Stream<Path> files = Files.list(root.resolve("data/backups/slots"))) {
                assertEquals(0, files.count());
            }
        }
    }

    @Test
    public void ordersSameSecondSlotsNumerically() {
        String slot = "slot-20260101-120000";
        assertTrue(BackupsExtension.newestFirst(slot + "-10", slot + "-9") < 0);
        assertTrue(BackupsExtension.newestFirst(slot + "-1", slot) < 0);
        assertEquals(slot + "-11", BackupsExtension.nextSlot(slot,
                java.util.Collections.singletonList(slot + "-10")));
    }

    @Test
    public void automaticBackupsFollowLiveInterval() throws Exception {
        assertTrue(harness.setRule("backupAutoIntervalMinutes", "1"));
        for (int i = 1; i < 1200; i++) harness.fireEvent(new TickEvent(i, TickEvent.Phase.END));
        assertTrue(ext.listSlotNames().isEmpty());
        harness.fireEvent(new TickEvent(1200, TickEvent.Phase.END));
        assertEquals(1, ext.listSlotNames().size());
        assertTrue(harness.broadcasts().isEmpty());
        assertTrue(harness.setRule("backupAutoIntervalMinutes", "0"));
        for (int i = 1201; i <= 2400; i++) harness.fireEvent(new TickEvent(i, TickEvent.Phase.END));
        assertEquals(1, ext.listSlotNames().size());
    }

    @Test
    public void missingOrEmptyLevelCannotReplaceGoodBackup() throws Exception {
        assertTrue(harness.setRule("backupMaxSlots", "1"));
        String good = ext.makeBackup("");
        Files.delete(level);
        for (int i = 0; i < 2; i++) {
            if (i == 1) Files.createFile(level);
            try {
                ext.makeBackup("");
                fail("Accepted missing or empty level.dat");
            } catch (java.io.IOException expected) {
                assertTrue(expected.getMessage().contains("level.dat"));
            }
            assertEquals(java.util.Collections.singletonList(good), ext.listSlotNames());
        }
    }

    @Test
    public void rejectsLinkedRegionInsteadOfOmittingIt() throws Exception {
        Path other = Files.createDirectory(root.resolve("other"));
        Files.write(other.resolve("data"), new byte[]{1});
        Files.createSymbolicLink(harness.worldDirectory().resolve("region"), other);
        try {
            ext.makeBackup("");
            fail("Accepted linked region");
        } catch (java.io.IOException expected) {
            assertTrue(expected.getMessage().contains("region"));
        }
        assertTrue(ext.listSlotNames().isEmpty());
    }

    @Test
    public void clockRollbackKeepsNewBackup() throws Exception {
        assertTrue(harness.setRule("backupMaxSlots", "1"));
        Files.createFile(slots.resolve("slot-99991231-235959.zip"));
        String fresh = ext.makeBackup("");
        assertEquals(java.util.Collections.singletonList(fresh), ext.listSlotNames());
    }

    @Test
    public void directoryFailureIsVisibleToOperator() throws Exception {
        Files.delete(slots);
        Files.createFile(slots);
        harness.executeCommand(op, "/backup list");
        assertTrue(op.plainMessages().get(0).contains("Cannot list"));
    }

    @Test
    public void corruptRestoreDoesNotStopServerOrBlockNextBackup() throws Exception {
        String slot = ext.makeBackup("");
        Path zip = slots.resolve(slot + ".zip");
        byte[] data = Files.readAllBytes(zip);
        data[30 + "level.dat".length()] ^= 1;
        Files.write(zip, data);
        harness.executeCommand(op, "/backup restore " + slot);
        harness.executeCommand(op, "/backup confirm");
        assertFalse(harness.isShutdownRequested());
        assertNull(harness.lastStagedRestoreArchive());
        assertTrue(op.plainMessages().get(op.plainMessages().size() - 1).contains("verification failed"));
        assertNotNull(ext.makeBackup(""));
    }

    @Test
    public void stagedSlotSurvivesDeleteAndBackupRequests() throws Exception {
        assertTrue(harness.setRule("backupMaxSlots", "1"));
        String slot = ext.makeBackup("");
        harness.executeCommand(op, "/backup restore " + slot);
        harness.executeCommand(op, "/backup confirm");
        harness.executeCommand(op, "/backup make");
        harness.executeCommand(op, "/backup delete " + slot);
        harness.executeCommand(op, "/backup confirm");
        assertTrue(Files.isRegularFile(harness.lastStagedRestoreArchive()));
        assertEquals(java.util.Collections.singletonList(slot), ext.listSlotNames());
    }

    @Test
    public void corruptLevelCannotReplaceOrRestoreWorld() throws Exception {
        assertTrue(harness.setRule("backupMaxSlots", "1"));
        String good = ext.makeBackup("");
        byte[] broken = Files.readAllBytes(level);
        broken[broken.length - 8] ^= 1;
        Files.write(level, broken);
        try {
            ext.makeBackup("");
            fail("Accepted invalid gzip checksum");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("level.dat"));
        }
        assertEquals(java.util.Collections.singletonList(good), ext.listSlotNames());
        rejectRestore("level.dat");
        try (GZIPOutputStream gzip = new GZIPOutputStream(Files.newOutputStream(level))) {
            gzip.write(new byte[]{10, 0, 0, 10, 0, 4, 'D', 'a', 't', 'a', 3});
        }
        rejectRestore("level.dat");
    }

    private void rejectRestore(String... entries) throws Exception {
        String id = "slot-20000101-000000";
        try (ZipOutputStream zip = new ZipOutputStream(Files.newOutputStream(slots.resolve(id + ".zip")))) {
            for (String name : entries) {
                zip.putNextEntry(new ZipEntry(name));
                if ("level.dat".equals(name)) Files.copy(level, zip);
                zip.closeEntry();
            }
        }
        harness.executeCommand(op, "/backup restore " + id);
        harness.executeCommand(op, "/backup confirm");
        assertFalse(harness.isShutdownRequested());
        assertNull(harness.lastStagedRestoreArchive());
        assertTrue(op.plainMessages().get(op.plainMessages().size() - 1).contains("verification failed"));
    }

    @Test
    public void rejectsConflictingPathsInEitherOrder() throws Exception {
        rejectRestore("level.dat", "region", "region/file");
        rejectRestore("level.dat", "region/file", "region");
        rejectRestore("level.dat", "region/", "region");
    }

    @Test
    public void deleteRequiresAnExistingSlot() throws Exception {
        for (String name : new String[]{"notes", "slot-20000101-000000"}) {
            Path note = Files.createFile(slots.resolve(name + ".txt"));
            harness.executeCommand(op, "/backup delete " + name);
            harness.executeCommand(op, "/backup confirm");
            assertTrue(Files.exists(note));
        }
        String slot = ext.makeBackup("remove me");
        harness.executeCommand(op, "/backup delete " + slot);
        harness.executeCommand(op, "/backup confirm");
        assertFalse(Files.exists(slots.resolve(slot + ".zip")));
        assertFalse(Files.exists(slots.resolve(slot + ".txt")));
    }

    @Test
    public void ignoresDirectoriesDuringRetention() throws Exception {
        assertTrue(harness.setRule("backupMaxSlots", "2"));
        String good = ext.makeBackup("");
        Path directory = Files.createDirectory(slots.resolve("slot-99991231-235959.zip"));
        ext.makeBackup("");
        assertTrue(Files.isDirectory(directory));
        assertTrue(ext.listSlotNames().contains(good));
        assertEquals(2, ext.listSlotNames().size());
    }

    @Test
    public void skipsOccupiedNamesDuringClockRollback() throws Exception {
        String base = "slot-99991231-235959";
        Files.createFile(slots.resolve(base + ".zip"));
        Path conflict = Files.createDirectory(slots.resolve(base + "-1.txt"));
        Path orphan = Files.write(slots.resolve(base + "-2.txt"), new byte[]{1});
        Path temporary = Files.createFile(slots.resolve(base + "-3.zip.tmp"));
        assertTrue(harness.setRule("backupAutoIntervalMinutes", "1"));
        for (int i = 1; i <= 1200; i++) harness.fireEvent(new TickEvent(i, TickEvent.Phase.END));
        assertTrue(Files.isRegularFile(slots.resolve(base + "-4.zip")));
        assertEquals("Automatic backup", new String(Files.readAllBytes(slots.resolve(base + "-4.txt")), StandardCharsets.UTF_8));
        assertTrue(Files.isDirectory(conflict));
        assertArrayEquals(new byte[]{1}, Files.readAllBytes(orphan));
        assertTrue(Files.exists(temporary));
    }

    @Test
    public void commentlessBackupNeverInheritsAnOrphan() throws Exception {
        String base = "slot-99991231-235959";
        Files.createFile(slots.resolve(base + ".zip"));
        Files.write(slots.resolve(base + "-1.txt"), "stale".getBytes(StandardCharsets.UTF_8));
        String slot = ext.makeBackup("");
        harness.executeCommand(op, "/backup info " + slot);
        assertTrue(op.plainMessages().get(1).contains("No comment"));
    }

    @Test
    public void emptyDataCannotReplaceGoodBackupOrTriggerShutdown() throws Exception {
        assertTrue(harness.setRule("backupMaxSlots", "1"));
        String good = ext.makeBackup("");
        try (GZIPOutputStream gzip = new GZIPOutputStream(Files.newOutputStream(level))) {
            gzip.write(new byte[]{10, 0, 0, 10, 0, 4, 'D', 'a', 't', 'a', 0, 0});
        }
        try {
            ext.makeBackup("");
            fail("Accepted empty Data");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("Empty Data"));
        }
        assertEquals(java.util.Collections.singletonList(good), ext.listSlotNames());
        rejectRestore("level.dat");
    }

    @Test
    public void rejectsOverlongComponentsBeforeShutdown() throws Exception {
        rejectRestore("level.dat", "region/" + String.join("", java.util.Collections.nCopies(256, "a")));
        rejectRestore("level.dat", String.join("", java.util.Collections.nCopies(128, "é")) + "/file");
    }

    @Test
    public void pruningLeavesNonCommentDirectoryAndReportsSuccess() throws Exception {
        assertTrue(harness.setRule("backupMaxSlots", "1"));
        String old = ext.makeBackup("");
        Path child = Files.createFile(Files.createDirectory(slots.resolve(old + ".txt")).resolve("child"));
        String fresh = ext.makeBackup("");
        assertEquals(java.util.Collections.singletonList(fresh), ext.listSlotNames());
        assertTrue(Files.exists(child));
    }

    @Test
    public void manualDeletionLeavesCommentDirectory() throws Exception {
        String id = ext.makeBackup("");
        Path directory = Files.createDirectory(slots.resolve(id + ".txt"));
        harness.executeCommand(op, "/backup delete " + id);
        harness.executeCommand(op, "/backup confirm");
        assertTrue(Files.isDirectory(directory));
        assertTrue(ext.listSlotNames().isEmpty());
    }

    @Test
    public void preservesEmptyDirectoriesInRestorableArchive() throws Exception {
        Files.createDirectories(level.getParent().resolve("data/empty"));
        String id = ext.makeBackup("");
        try (ZipFile zip = new ZipFile(slots.resolve(id + ".zip").toFile())) {
            assertTrue(zip.getEntry("data/empty/").isDirectory());
        }
        harness.executeCommand(op, "/backup restore " + id);
        harness.executeCommand(op, "/backup confirm");
        assertTrue(harness.isShutdownRequested());
    }

    @Test
    public void preservesNestedSessionLock() throws Exception {
        Files.createFile(Files.createDirectory(level.getParent().resolve("data")).resolve("session.lock"));
        try (ZipFile zip = new ZipFile(slots.resolve(ext.makeBackup("") + ".zip").toFile())) {
            assertNotNull(zip.getEntry("data/session.lock"));
        }
    }

    @Test
    public void rejectsLiteralBackslashesInsteadOfChangingPaths() throws Exception {
        org.junit.Assume.assumeTrue(java.io.File.separatorChar == '/');
        Files.createFile(level.getParent().resolve("a\\b"));
        try {
            ext.makeBackup("");
            fail("Expected nonportable path rejection");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("backslash"));
        }
        assertTrue(ext.listSlotNames().isEmpty());
    }

    @Test
    public void refusesExcessiveTotalPathBeforeShutdown() throws Exception {
        rejectRestore("level.dat", String.join("/", java.util.Collections.nCopies(32,
                String.join("", java.util.Collections.nCopies(128, "a")))));
    }

    @Test
    public void reportsSnapshotFailureToCommandSender() throws Exception {
        Files.delete(level);
        harness.executeCommand(op, "/backup make");
        assertTrue(harness.broadcasts().get(0).contains("The server is saving a backup"));
        assertTrue(op.plainMessages().get(0).contains("Backup failed"));
        assertTrue(ext.listSlotNames().isEmpty());
    }

    @Test
    public void rejectsDirectoryInPlaceOfSessionLock() throws Exception {
        Files.createDirectory(level.getParent().resolve("session.lock"));
        try {
            ext.makeBackup("");
            fail("Silently skipped a directory");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("session.lock"));
        }
    }

    @Test
    public void refusesSessionLockDirectoryOnRestore() throws Exception {
        rejectRestore("level.dat", "session.lock/child");
    }

    @Test(timeout = 5000)
    public void rejectsNamedPipeBeforeOpeningIt() throws Exception {
        org.junit.Assume.assumeTrue(Files.isExecutable(java.nio.file.Paths.get("/usr/bin/mkfifo")));
        Path pipe = level.getParent().resolve("pipe");
        assertEquals(0, new ProcessBuilder("/usr/bin/mkfifo", pipe.toString()).start().waitFor());
        try {
            ext.makeBackup("");
            fail("Accepted a named pipe");
        } catch (IOException expected) {
            assertTrue(expected.getMessage().contains("special file"));
        }
        assertTrue(ext.listSlotNames().isEmpty());
    }

    @Test
    public void regionMustBeDirectoryInWorldAndDimensions() throws Exception {
        Files.createFile(level.getParent().resolve("region"));
        try {
            ext.makeBackup("");
            fail("Accepted region file");
        } catch (java.util.concurrent.ExecutionException expected) {
            assertTrue(expected.getCause().getMessage().contains("world directory"));
        }
        assertTrue(ext.listSlotNames().isEmpty());
        rejectRestore("level.dat", "region");
        rejectRestore("level.dat", "DIM-1/region");
    }

    @Test
    public void oversizedSlotCannotBlockPublication() throws Exception {
        String suffix = String.join("", java.util.Collections.nCopies(230, "9"));
        Path oversized = Files.createFile(slots.resolve("slot-99991231-235959-" + suffix + ".zip"));
        String fresh = ext.makeBackup("");
        assertEquals(java.util.Collections.singletonList(fresh), ext.listSlotNames());
        assertTrue(Files.exists(oversized));
    }

    @Test
    public void truncatedRegionCannotReplaceGoodSlotOrTriggerRestore() throws Exception {
        assertTrue(harness.setRule("backupMaxSlots", "1"));
        String good = ext.makeBackup("");
        Path region = Files.createDirectory(level.getParent().resolve("region")).resolve("r.0.0.mca");
        Files.write(region, new byte[]{1});
        try {
            ext.makeBackup("");
            fail("Accepted truncated region");
        } catch (java.util.concurrent.ExecutionException expected) {
            assertTrue(expected.getCause().getMessage().contains("region"));
        }
        assertEquals(java.util.Collections.singletonList(good), ext.listSlotNames());
        rejectRestore("level.dat", "DIM-1/region/r.-1.0.mca");
    }

    @Test
    public void checksRegionSectorAllocationAndChunkCompression() throws Exception {
        byte[] bytes = new byte[12288];
        java.nio.ByteBuffer region = java.nio.ByteBuffer.wrap(bytes);
        region.putInt(0, 513);
        java.io.ByteArrayOutputStream payload = new java.io.ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(new java.util.zip.DeflaterOutputStream(payload))) {
            out.writeByte(10);
            out.writeUTF("");
            out.writeByte(10);
            out.writeUTF("Level");
            out.writeByte(3);
            out.writeUTF("xPos");
            out.writeInt(0);
            out.writeShort(0);
        }
        region.position(8192);
        region.putInt(payload.size() + 1).put((byte) 2).put(payload.toByteArray());
        RegionData.validate(new java.io.ByteArrayInputStream(bytes), bytes.length);
        region.putInt(4, 513);
        assertInvalidRegion(bytes);
        region.putInt(4, 0);
        bytes[8197] ^= 1;
        assertInvalidRegion(bytes);
    }

    private static void assertInvalidRegion(byte[] bytes) {
        try {
            RegionData.validate(new java.io.ByteArrayInputStream(bytes), bytes.length);
            fail("Accepted invalid region");
        } catch (IOException expected) {
            assertNotNull(expected);
        }
    }

    @Test
    public void corruptSlotDoesNotDisplaceHealthyBackup() throws Exception {
        assertTrue(harness.setRule("backupMaxSlots", "2"));
        String good = ext.makeBackup("");
        Path corrupt = Files.createFile(slots.resolve("slot-99991231-235959.zip"));
        String fresh = ext.makeBackup("");
        assertTrue(Files.exists(slots.resolve(good + ".zip")));
        assertTrue(Files.exists(slots.resolve(fresh + ".zip")));
        assertTrue(Files.exists(corrupt));
        String newest = ext.makeBackup("");
        assertEquals(java.util.Arrays.asList(newest, fresh), ext.listSlotNames());
    }

    @Test
    public void startupRemovesInterruptedBackupAndReleasesLock() throws Exception {
        Files.createDirectories(slots.resolve(".snapshot-12345/region"));
        Files.createFile(slots.resolve(".snapshot-12345/region/partial"));
        Files.createFile(slots.resolve("slot-20000101-000000.zip.tmp"));
        Path unrelated = Files.createFile(slots.resolve("notes.zip.tmp"));
        Path directory = Files.createDirectory(slots.resolve(".snapshot-manual"));
        Path saved = slots.resolve(ext.makeBackup("saved") + ".zip");
        BackupsExtension restarted = new BackupsExtension();
        new MockServerHarness(root).loadExtension(restarted, metadata());
        assertTrue(Files.exists(saved));
        assertTrue(Files.exists(unrelated));
        assertTrue(Files.isDirectory(directory));
        assertFalse(Files.exists(slots.resolve(".snapshot-12345")));
        assertFalse(Files.exists(slots.resolve("slot-20000101-000000.zip.tmp")));
        assertNotNull(restarted.makeBackup(""));
    }

    @Test
    public void occupiedDirectoryBlocksConcurrentBackup() throws Exception {
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                slots.getParent().resolve("slots.lock"), java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock lock = channel.lock()) {
            try {
                ext.makeBackup("");
                fail("Wrote to a locked slot directory");
            } catch (java.nio.channels.OverlappingFileLockException expected) {
                assertTrue(lock.isValid());
            }
        }
        assertNotNull(ext.makeBackup(""));
    }

    @Test
    public void exhaustedSuffixDoesNotPreventMoreBackups() throws Exception {
        String max = "slot-99991231-235959-" + String.join("", java.util.Collections.nCopies(32, "9"));
        Path occupied = Files.createFile(slots.resolve(max + ".zip"));
        String first = ext.makeBackup("");
        String second = ext.makeBackup("");
        assertNotEquals(first, second);
        assertTrue(ext.listSlotNames().contains(first));
        assertTrue(ext.listSlotNames().contains(second));
        assertTrue(Files.isRegularFile(occupied));
    }

    @Test
    public void rejectsRegionFileUsedAsDirectory() throws Exception {
        rejectRestore("level.dat", "region/r.0.0.mca/");
        rejectRestore("level.dat", "DIM-1/region/r.-2.3.mca/child");
        Files.createDirectories(level.getParent().resolve("region/r.0.0.mca"));
        harness.executeCommand(op, "/backup make");
        assertTrue(op.plainMessages().get(op.plainMessages().size() - 1).contains("Backup failed"));
    }

    @Test
    public void rejectsFileInPlaceOfDimensionDirectory() throws Exception {
        rejectRestore("level.dat", "DIM-1");
        rejectRestore("level.dat", "DIM1");
        Files.createFile(level.getParent().resolve("DIM-1"));
        harness.executeCommand(op, "/backup make");
        assertTrue(op.plainMessages().get(op.plainMessages().size() - 1).contains("Backup failed"));
    }

    @Test
    public void deleteHonorsSlotLock() throws Exception {
        String id = ext.makeBackup("keep");
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                slots.getParent().resolve("slots.lock"), java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock lock = channel.lock()) {
            harness.executeCommand(op, "/backup delete " + id);
            harness.executeCommand(op, "/backup confirm");
            assertTrue(Files.exists(slots.resolve(id + ".zip")));
            assertTrue(Files.exists(slots.resolve(id + ".txt")));
        }
        harness.executeCommand(op, "/backup delete " + id);
        harness.executeCommand(op, "/backup confirm");
        assertTrue(ext.listSlotNames().isEmpty());
    }

    @Test
    public void restoreHonorsSlotLock() throws Exception {
        String id = ext.makeBackup("");
        try (java.nio.channels.FileChannel channel = java.nio.channels.FileChannel.open(
                slots.getParent().resolve("slots.lock"), java.nio.file.StandardOpenOption.WRITE);
             java.nio.channels.FileLock lock = channel.lock()) {
            harness.executeCommand(op, "/backup restore " + id);
            harness.executeCommand(op, "/backup confirm");
            assertFalse(harness.isShutdownRequested());
            assertNull(harness.lastStagedRestoreArchive());
        }
        harness.executeCommand(op, "/backup restore " + id);
        harness.executeCommand(op, "/backup confirm");
        assertTrue(harness.isShutdownRequested());
    }

    @Test
    public void stagedRestoreReservesSlotUntilExtensionShutdown() throws Exception {
        String id = ext.makeBackup("");
        BackupsExtension other = new BackupsExtension();
        MockServerHarness second = new MockServerHarness(root);
        second.loadExtension(other, metadata());
        harness.executeCommand(op, "/backup restore " + id);
        harness.executeCommand(op, "/backup confirm");
        assertTrue(harness.isShutdownRequested());
        second.executeCommand(op, "/backup delete " + id);
        second.executeCommand(op, "/backup confirm");
        assertTrue(Files.isRegularFile(harness.lastStagedRestoreArchive()));
        harness.shutdownExtension(ext);
        second.executeCommand(op, "/backup delete " + id);
        second.executeCommand(op, "/backup confirm");
        assertFalse(Files.exists(slots.resolve(id + ".zip")));
    }

    @Test
    public void formatsSizesInMegabytesAndGigabytes() {
        assertEquals("<0.01 MB", BackupsExtension.formatSize(1));
        assertEquals("1.50 MB", BackupsExtension.formatSize(1536 * 1024));
        assertEquals("1.00 GB", BackupsExtension.formatSize(1L << 30));
        assertEquals("5.50 GB", BackupsExtension.formatSize(11L << 29));
    }

    @Test
    public void infoDisplaysTheSizeAndSavedComment() throws Exception {
        String id = ext.makeBackup("#Backup De Prueba");
        harness.executeCommand(op, "/backup info " + id);
        String details = op.plainMessages().get(1);
        assertTrue(details.contains("Slot 1  #Backup De Prueba"));
        assertTrue(details.contains("MB"));
        assertFalse(details.contains("bytes"));
        assertEquals(TextComponent.Color.GOLD, op.messages().get(0).siblings().get(0).color());
        assertEquals(TextComponent.Color.AQUA, op.messages().get(1).siblings().get(0).color());
    }

    @Test
    public void restoreMenuAndPreviewKeepTheSelectedIdAndComment() throws Exception {
        String id = ext.makeBackup("Backup De Prueba");
        harness.executeCommand(op, "/backup restore");
        assertTrue(op.plainMessages().get(1).contains("Slot 1  #Backup De Prueba"));
        TextComponent link = op.messages().get(1).siblings().get(2);
        assertEquals(TextComponent.ClickAction.SUGGEST_COMMAND, link.clickAction());
        assertEquals("/backup restore " + id, link.clickValue());
        ext.makeBackup("Newer");
        harness.executeCommand(op, link.clickValue());
        assertTrue(op.plainMessages().get(3).contains("Slot 2  #Backup De Prueba"));
        assertFalse(harness.isShutdownRequested());
        TextComponent confirm = op.messages().get(4).siblings().get(0);
        assertEquals(TextComponent.ClickAction.SUGGEST_COMMAND, confirm.clickAction());
        assertTrue(confirm.clickValue().startsWith("/backup confirm "));
        harness.executeCommand(op, confirm.clickValue());
        assertTrue(op.plainMessages().get(5).contains("Slot 2  #Backup De Prueba"));
        assertEquals(slots.resolve(id + ".zip"), harness.lastStagedRestoreArchive());
    }

    @Test
    public void restoreCompletionShowsCommentAndStillRequiresConfirmation() throws Exception {
        String id = ext.makeBackup("#Backup De Prueba");
        String suggestion = id + "#Backup_De_Prueba";
        assertEquals(java.util.Collections.singletonList(suggestion),
                harness.completeCommand(op, "backup", "restore", ""));
        assertEquals(java.util.Collections.singletonList("confirm"),
                harness.completeCommand(op, "backup", "conf"));
        harness.executeCommand(op, "/backup restore " + suggestion);
        assertFalse(harness.isShutdownRequested());
        assertTrue(op.plainMessages().get(1).contains("#Backup De Prueba"));
        harness.executeCommand(op, "/backup confirm");
        assertEquals(slots.resolve(id + ".zip"), harness.lastStagedRestoreArchive());
    }

    @Test
    public void deleteCompletionKeepsSlotIdentityAndHandlesMissingComments() throws Exception {
        String id = ext.makeBackup("First backup");
        String suggestion = id + "#First_backup";
        String other = ext.makeBackup("");
        assertTrue(harness.completeCommand(op, "backup", "delete", "").contains(other));
        assertEquals(java.util.Collections.singletonList(suggestion),
                harness.completeCommand(op, "backup", "delete", id + "#Fir"));
        assertFalse(harness.completeCommand(op, "backup", "info", "").contains(suggestion));
        harness.executeCommand(op, "/backup delete " + suggestion);
        assertTrue(Files.exists(slots.resolve(id + ".zip")));
        TextComponent confirm = op.messages().get(2).siblings().get(0);
        assertEquals(TextComponent.ClickAction.SUGGEST_COMMAND, confirm.clickAction());
        assertTrue(confirm.clickValue().startsWith("/backup confirm "));
        harness.executeCommand(op, confirm.clickValue());
        assertEquals(java.util.Collections.singletonList(other), ext.listSlotNames());
        assertFalse(Files.exists(slots.resolve(id + ".txt")));
    }

    @Test
    public void confirmationIsPrivateAndSingleUse() throws Exception {
        String id = ext.makeBackup("keep");
        TestCommandSender other = TestCommandSender.player("OtherAdmin", 2);
        harness.executeCommand(op, "/backup delete " + id);
        harness.executeCommand(other, "/backup confirm");
        assertTrue(other.plainMessages().get(0).contains("No pending request"));
        assertTrue(Files.exists(slots.resolve(id + ".zip")));
        harness.executeCommand(op, "/backup confirm");
        assertFalse(Files.exists(slots.resolve(id + ".zip")));
        harness.executeCommand(op, "/backup confirm");
        assertTrue(op.plainMessages().get(op.plainMessages().size() - 1).contains("No pending request"));
    }

    @Test
    public void newRequestReplacesPreviousActionAndRejectsChangedArchive() throws Exception {
        String first = ext.makeBackup("one");
        String second = ext.makeBackup("two");
        harness.executeCommand(op, "/backup restore " + first);
        harness.executeCommand(op, "/backup delete " + second);
        Files.write(slots.resolve(second + ".zip"), new byte[]{1});
        harness.executeCommand(op, "/backup confirm");
        assertFalse(harness.isShutdownRequested());
        assertEquals(2, ext.listSlotNames().size());
        assertTrue(op.plainMessages().get(op.plainMessages().size() - 1).contains("changed"));
    }

    @Test
    public void inlineConfirmationCannotBypassPrompt() throws Exception {
        String id = ext.makeBackup("");
        harness.executeCommand(op, "/backup restore " + id + " confirm");
        harness.executeCommand(op, "/backup delete " + id + " confirm");
        assertFalse(harness.isShutdownRequested());
        assertTrue(Files.exists(slots.resolve(id + ".zip")));
    }

    @Test
    public void oldClickCannotConfirmOrConsumeNewerRequest() throws Exception {
        String first = ext.makeBackup("first");
        String second = ext.makeBackup("second");
        harness.executeCommand(op, "/backup restore " + first);
        String oldClick = op.messages().get(2).siblings().get(0).clickValue();
        harness.executeCommand(op, "/backup delete " + second);
        String current = op.messages().get(5).siblings().get(0).clickValue();
        harness.executeCommand(op, oldClick);
        assertEquals(2, ext.listSlotNames().size());
        assertFalse(harness.isShutdownRequested());
        harness.executeCommand(op, current);
        assertEquals(java.util.Collections.singletonList(first), ext.listSlotNames());
    }

    @Test
    public void openingRestoreMenuCancelsDeletion() throws Exception {
        String id = ext.makeBackup("");
        harness.executeCommand(op, "/backup delete " + id);
        harness.executeCommand(op, "/backup restore");
        harness.executeCommand(op, "/backup confirm");
        assertTrue(Files.exists(slots.resolve(id + ".zip")));
    }

    @Test
    public void suggestionsMatchListOrder() throws Exception {
        String first = ext.makeBackup("first");
        String second = ext.makeBackup("second");
        for (String command : new String[]{"delete", "restore"}) {
            assertEquals(java.util.Arrays.asList(second + "#second", first + "#first"),
                    harness.completeCommand(op, "backup", command, ""));
        }
    }

    @Test
    public void failedPromptDoesNotAuthorizeDeletion() throws Exception {
        String id = ext.makeBackup("");
        Class<dev.mccextensions.api.command.CommandSender> type = dev.mccextensions.api.command.CommandSender.class;
        dev.mccextensions.api.command.CommandSender disconnected = type.cast(java.lang.reflect.Proxy.newProxyInstance(
                type.getClassLoader(), new Class<?>[]{type}, (proxy, method, args) -> {
                    if (method.getName().equals("sendMessage")) throw new IllegalStateException("Disconnected");
                    return method.invoke(op, args);
                }));
        try {
            harness.executeCommand(disconnected, "/backup delete " + id);
        } catch (IllegalStateException expected) {
            assertEquals("Disconnected", expected.getMessage());
        }
        harness.executeCommand(op, "/backup confirm");
        assertTrue(Files.exists(slots.resolve(id + ".zip")));
    }

    @Test
    public void sameLengthChangeWithPreservedTimestampCancelsDeletion() throws Exception {
        String id = ext.makeBackup("original");
        Path zip = slots.resolve(id + ".zip");
        java.nio.file.attribute.FileTime time = java.nio.file.attribute.FileTime.fromMillis(1700000000000L);
        Files.setLastModifiedTime(zip, time);
        harness.executeCommand(op, "/backup delete " + id);
        byte[] bytes = Files.readAllBytes(zip);
        bytes[10] ^= 1;
        Files.write(zip, bytes);
        Files.setLastModifiedTime(zip, time);
        harness.executeCommand(op, "/backup confirm");
        assertTrue(Files.exists(zip));
        assertTrue(op.plainMessages().get(3).contains("changed"));
    }

    @Test
    public void changedCommentCancelsRestoreAndDeletion() throws Exception {
        for (String command : new String[]{"restore", "delete"}) {
            String id = ext.makeBackup("before");
            harness.executeCommand(op, "/backup " + command + " " + id);
            Files.write(slots.resolve(id + ".txt"), "after".getBytes(StandardCharsets.UTF_8));
            harness.executeCommand(op, "/backup confirm");
            assertFalse(harness.isShutdownRequested());
            assertTrue(Files.exists(slots.resolve(id + ".zip")));
        }
    }

    @Test
    public void retentionRechecksChangedArchiveEvenWhenSizeAndTimestampMatch() throws Exception {
        assertTrue(harness.setRule("backupMaxSlots", "2"));
        String good = ext.makeBackup("keep");
        Path damaged = slots.resolve(ext.makeBackup("damaged") + ".zip");
        java.nio.file.attribute.FileTime original = Files.getLastModifiedTime(damaged);
        byte[] bytes = Files.readAllBytes(damaged);
        bytes[0] = 0;
        Files.write(damaged, bytes);
        Files.setLastModifiedTime(damaged, original);

        String fresh = ext.makeBackup("fresh");
        assertTrue(Files.isRegularFile(slots.resolve(good + ".zip")));
        assertTrue(Files.isRegularFile(slots.resolve(fresh + ".zip")));
    }

    @Test
    public void failedVerificationReleasesSlotLockForNextBackup() throws Exception {
        String good = ext.makeBackup("original");
        Path region = Files.createDirectory(level.getParent().resolve("region")).resolve("r.0.0.mca");
        Files.write(region, new byte[]{1});
        try {
            ext.makeBackup("broken");
            fail("Accepted truncated region");
        } catch (java.util.concurrent.ExecutionException expected) {
            assertTrue(expected.getCause() instanceof IOException);
        }
        Files.delete(region);
        String next = ext.makeBackup("retry");
        assertEquals(java.util.Arrays.asList(next, good), ext.listSlotNames());
        try (java.util.stream.Stream<Path> files = Files.list(slots)) {
            assertFalse(files.anyMatch(path -> path.toString().endsWith(".tmp")));
        }
    }
}
