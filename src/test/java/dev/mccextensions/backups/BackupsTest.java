package dev.mccextensions.backups;

import dev.mccextensions.api.ExtensionMetadata;
import dev.mccextensions.api.event.TickEvent;
import dev.mccextensions.testkit.MockServerHarness;
import dev.mccextensions.testkit.TestCommandSender;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.Assert.*;

public class BackupsTest {
    @Rule
    public TemporaryFolder tmp = new TemporaryFolder();

    @Test
    public void createsConsistentBackupAndStagesRestoreSafely() throws Exception {
        MockServerHarness harness = new MockServerHarness(tmp.newFolder().toPath());
        Files.write(harness.worldDirectory().resolve("level.dat"), "world-data".getBytes(StandardCharsets.UTF_8));
        Files.createFile(harness.worldDirectory().resolve("session.lock"));
        Files.write(harness.worldDirectory().resolve("carpet.conf"), "pushLimit 16\n".getBytes(StandardCharsets.UTF_8));

        ExtensionMetadata meta = ExtensionMetadata.parse("{"
                + "\"schemaVersion\":1,\"id\":\"backups\",\"name\":\"Backups\",\"version\":\"1.0.0\","
                + "\"javaVersion\":8,\"entrypoint\":\"dev.mccextensions.backups.BackupsExtension\",\"apiVersion\":\"^1.0.0\"}");
        BackupsExtension ext = new BackupsExtension();
        harness.loadExtension(ext, meta);

        TestCommandSender op = TestCommandSender.player("Admin", 2);
        harness.executeCommand(op, "/backup make before perimeter");
        assertEquals(1, ext.listSlotNames().size());
        String slot = ext.listSlotNames().get(0);

        harness.executeCommand(op, "/backup restore " + slot + " confirm");
        assertTrue(harness.isShutdownRequested());
        assertNotNull(harness.lastStagedRestoreArchive());
        try (java.util.zip.ZipFile zip = new java.util.zip.ZipFile(harness.lastStagedRestoreArchive().toFile())) {
            assertEquals(10, zip.getEntry("level.dat").getSize());
            assertNotNull(zip.getEntry("carpet.conf"));
            assertNull(zip.getEntry("session.lock"));
        }
    }

    @Test
    public void refusesLiveRestoreUnderMcdr() throws Exception {
        MockServerHarness harness = new MockServerHarness(tmp.newFolder().toPath()).setManagedByExternal(true);
        Files.write(harness.worldDirectory().resolve("level.dat"), "world-data".getBytes(StandardCharsets.UTF_8));

        ExtensionMetadata meta = ExtensionMetadata.parse("{"
                + "\"schemaVersion\":1,\"id\":\"backups\",\"name\":\"Backups\",\"version\":\"1.0.0\","
                + "\"javaVersion\":8,\"entrypoint\":\"dev.mccextensions.backups.BackupsExtension\",\"apiVersion\":\"^1.0.0\"}");
        BackupsExtension ext = new BackupsExtension();
        harness.loadExtension(ext, meta);

        TestCommandSender op = TestCommandSender.player("Admin", 2);
        String slot = ext.makeBackup("mcdr-test");
        harness.executeCommand(op, "/backup restore " + slot + " confirm");
        assertFalse(harness.isShutdownRequested());
        assertTrue(op.plainMessages().get(0).contains("MCDReforged"));
        assertTrue(op.plainMessages().get(0).contains(slot + ".zip"));
        assertNull(harness.lastStagedRestoreArchive());
    }

    @Test
    public void failedSnapshotLeavesNoTemporaryArchive() throws Exception {
        Path root = tmp.newFolder().toPath();
        MockServerHarness harness = new MockServerHarness(root);
        ExtensionMetadata meta = ExtensionMetadata.parse("{"
                + "\"schemaVersion\":1,\"id\":\"backups\",\"name\":\"Backups\",\"version\":\"1.0.0\","
                + "\"javaVersion\":8,\"entrypoint\":\"dev.mccextensions.backups.BackupsExtension\",\"apiVersion\":\"^1.0.0\"}");
        BackupsExtension ext = new BackupsExtension();
        harness.loadExtension(ext, meta);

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
        MockServerHarness harness = new MockServerHarness(tmp.newFolder().toPath());
        Files.write(harness.worldDirectory().resolve("level.dat"), new byte[]{1});
        ExtensionMetadata meta = ExtensionMetadata.parse("{"
                + "\"schemaVersion\":1,\"id\":\"backups\",\"name\":\"Backups\",\"version\":\"1.0.0\","
                + "\"javaVersion\":8,\"entrypoint\":\"dev.mccextensions.backups.BackupsExtension\",\"apiVersion\":\"^1.0.0\"}");
        BackupsExtension ext = new BackupsExtension();
        harness.loadExtension(ext, meta);

        assertTrue(harness.setRule("backupAutoIntervalMinutes", "1"));
        for (int i = 1; i < 1200; i++) harness.fireEvent(new TickEvent(i, TickEvent.Phase.END));
        assertTrue(ext.listSlotNames().isEmpty());
        harness.fireEvent(new TickEvent(1200, TickEvent.Phase.END));
        assertEquals(1, ext.listSlotNames().size());
        assertTrue(harness.setRule("backupAutoIntervalMinutes", "0"));
        for (int i = 1201; i <= 2400; i++) harness.fireEvent(new TickEvent(i, TickEvent.Phase.END));
        assertEquals(1, ext.listSlotNames().size());
    }
}
