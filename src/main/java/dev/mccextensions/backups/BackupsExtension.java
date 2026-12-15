package dev.mccextensions.backups;

import dev.mccextensions.api.Extension;
import dev.mccextensions.api.ExtensionContext;
import dev.mccextensions.api.ShutdownContext;
import dev.mccextensions.api.WorldContext;
import dev.mccextensions.api.command.CommandCompletions;
import dev.mccextensions.api.command.CommandSender;
import dev.mccextensions.api.command.CommandSpec;
import dev.mccextensions.api.command.TextBuilder;
import dev.mccextensions.api.command.TextComponent;
import dev.mccextensions.api.command.TextComponent.Color;
import dev.mccextensions.api.event.TickEvent;
import dev.mccextensions.api.rule.RuleCategoryTag;
import dev.mccextensions.api.rule.RuleDefinition;
import dev.mccextensions.api.rule.RuleHandle;
import dev.mccextensions.api.rule.ValidationResult;

import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.io.UncheckedIOException;
import java.math.BigInteger;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.StandardOpenOption;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.LinkOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.util.regex.Pattern;
import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.TimeUnit;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

public final class BackupsExtension implements Extension {
    private static final Pattern REGION_FILE = Pattern.compile("(?:DIM-?[0-9]+/)?region/r[.]-?[0-9]+[.]-?[0-9]+[.]mca");
    private static final Pattern REGION_CHILD = Pattern.compile(REGION_FILE.pattern() + "/");
    private static final Pattern WORLD_DIRECTORY = Pattern.compile("DIM-?[0-9]+|(?:DIM-?[0-9]+/)?region");
    private static final Pattern SLOT = Pattern.compile("slot-[0-9]{8}-[0-9]{6}(-[0-9]{1,32})?");
    private static final DateTimeFormatter SLOT_FMT =
            DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss").withZone(ZoneOffset.UTC);

    private final Map<String, PendingAction> pending = new HashMap<>();

    private static final class PendingAction {
        final String token = UUID.randomUUID().toString();
        final String id;
        final boolean restore;
        final BasicFileAttributes archive;
        final String comment;
        byte[] digest;
        long requested = System.nanoTime();

        PendingAction(String id, boolean restore, Path zip, String comment) throws IOException {
            this.comment = comment;
            this.id = id;
            this.restore = restore;
            this.archive = Files.readAttributes(zip, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        }

        boolean expired() {
            return digest != null && System.nanoTime() - requested >= TimeUnit.SECONDS.toNanos(60);
        }

        boolean matches(Path zip) throws IOException {
            if (!isSlot(zip)) return false;
            BasicFileAttributes current = Files.readAttributes(zip, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
            return archive.isRegularFile() && current.isRegularFile()
                    && Objects.equals(archive.fileKey(), current.fileKey())
                    && archive.size() == current.size() && archive.lastModifiedTime().equals(current.lastModifiedTime());
        }
    }

    private ExtensionContext ctx;
    private Path backupsDir;
    private volatile FileChannel actionLock;
    private volatile Path worldDirectory;
    private volatile String levelName = "world";
    private int elapsedTicks;
    private RuleHandle<Integer> maxSlots;
    private final AtomicBoolean busy = new AtomicBoolean(false);

    @Override
    public void onInitialize(ExtensionContext ctx) throws Exception {
        this.ctx = ctx;
        this.backupsDir = ctx.dataDirectory().resolve("slots");
        Files.createDirectories(backupsDir);
        try (FileChannel lock = lockSlots()) {
            cleanAbandonedFiles();
        }

        RuleHandle<Integer> autoIntervalMinutes = ctx.rules().register(RuleDefinition.integer("backupAutoIntervalMinutes", 0)
                .desc("Automatic backup interval in minutes (0 disables automatic backups)")
                .categories(RuleCategoryTag.FEATURE)
                .tags("backups")
                .options(0, 30, 60, 180, 360)
                .validator((c, v) -> v >= 0 && v <= 10080
                        ? ValidationResult.accept()
                        : ValidationResult.reject("Must be 0..10080 minutes"))
                .build());

        this.maxSlots = ctx.rules().register(RuleDefinition.integer("backupMaxSlots", 5)
                .desc("Maximum backup slots retained before pruning oldest")
                .categories(RuleCategoryTag.FEATURE)
                .tags("backups")
                .options(3, 5, 10, 20)
                .validator((c, v) -> v >= 1 && v <= 100
                        ? ValidationResult.accept()
                        : ValidationResult.reject("Must be 1..100"))
                .build());

        ctx.events().subscribe(TickEvent.class, event -> {
            if (event.phase() != TickEvent.Phase.END) return;
            int minutes = autoIntervalMinutes.get();
            if (minutes == 0) {
                elapsedTicks = 0;
                return;
            }
            if (++elapsedTicks < minutes * 1200 || busy.get()) return;
            elapsedTicks = 0;
            try {
                startBackup("Automatic backup", false).whenComplete((slot, failure) -> {
                    if (failure != null) ctx.logger().warning("Automatic backup failed: " + failure);
                });
            } catch (Exception failure) {
                ctx.logger().warning("Automatic snapshot failed: " + failure);
            }
        });

        ctx.commands().register(CommandSpec.builder("backup")
                .usage("/backup <make [comment]|list|info <slot>|delete <slot>|restore [slot]|confirm>")
                .requiredOpLevel(2)
                .completer(c -> {
                    if (c.args().length <= 1) {
                        String p = c.args().length == 0 ? "" : c.args()[0];
                        return CommandCompletions.matchingPrefix(p, "make", "list", "info", "delete", "restore", "confirm");
                    }
                    if (c.args().length == 2 && ("info".equalsIgnoreCase(c.args()[0])
                            || "delete".equalsIgnoreCase(c.args()[0])
                            || "restore".equalsIgnoreCase(c.args()[0]))) {
                        try {
                            String prefix = c.args()[1];
                            if ("info".equalsIgnoreCase(c.args()[0])) {
                                return CommandCompletions.matchingPrefix(prefix, listSlotNames());
                            }
                            List<String> suggestions = new ArrayList<>();
                            for (String id : listSlotNames()) {
                                if (!id.regionMatches(true, 0, prefix, 0, Math.min(id.length(), prefix.length()))) continue;
                                String comment = readComment(id);
                                if (comment == null || comment.isEmpty()) {
                                    suggestions.add(id);
                                } else {
                                    String label = comment.replaceFirst("^#", "").replaceAll("[\\s\\p{Z}\\p{Cc}]+", "_");
                                    suggestions.add(id + "#" + label.substring(0, label.offsetByCodePoints(0,
                                            Math.min(80, label.codePointCount(0, label.length())))));
                                }
                            }
                            suggestions.removeIf(value -> !value.regionMatches(true, 0, prefix, 0, prefix.length()));
                            return suggestions;
                        } catch (UncheckedIOException failure) {
                            ctx.logger().warning("Cannot list backup slots: " + failure.getMessage());
                            return Collections.emptyList();
                        }
                    }
                    return Collections.emptyList();
                })
                .executor(c -> {
                    if (c.args().length >= 1 && c.args().length <= 2 && "confirm".equalsIgnoreCase(c.args()[0])) {
                        confirm(c.sender(), c.args().length == 2 ? c.args()[1] : null);
                        return;
                    }
                    boolean restoreMenu = c.args().length == 1 && "restore".equalsIgnoreCase(c.args()[0]);
                    if (restoreMenu) pending.remove(senderKey(c.sender()));
                    if (restoreMenu || c.args().length == 0 || "list".equalsIgnoreCase(c.args()[0])) {
                        List<String> slots;
                        try {
                            slots = listSlotNames();
                        } catch (UncheckedIOException failure) {
                            c.sender().sendMessage(notice("Cannot list backup slots. Check the server log.", Color.RED));
                            ctx.logger().warning(failure.getMessage());
                            return;
                        }
                        if (slots.isEmpty()) {
                            c.sender().sendMessage(notice("No backups available.", Color.YELLOW));
                        } else {
                            c.sender().sendMessage(header().append(restoreMenu ? "Restore" : "Slots", Color.WHITE)
                                    .append("  " + slots.size() + " / " + maxSlots.get(), Color.GRAY).build());
                            for (int i = 0; i < slots.size(); i++) {
                                String id = slots.get(i);
                                String command = "/backup " + (restoreMenu ? "restore " : "info ") + id;
                                c.sender().sendMessage(slotLabel(i + 1, readComment(id))
                                        .appendClickable("  " + id, Color.GRAY, command,
                                                TextComponent.ClickAction.SUGGEST_COMMAND, command).build());
                            }
                        }
                        return;
                    }
                    String sub = c.args()[0];
                    String id = c.args().length >= 2 ? c.args()[1] : "";
                    boolean usesSuggestion = "delete".equalsIgnoreCase(sub) || "restore".equalsIgnoreCase(sub);
                    if (usesSuggestion) pending.remove(senderKey(c.sender()));
                    int separator = id.indexOf('#');
                    if (usesSuggestion && separator >= 0) id = id.substring(0, separator);
                    if (c.args().length >= 2 && (usesSuggestion || "info".equalsIgnoreCase(sub))
                            && !SLOT.matcher(id).matches()) {
                        c.sender().sendMessage(notice("Invalid slot name.", Color.RED));
                        return;
                    }
                    if ("make".equalsIgnoreCase(sub)) {
                        String comment = c.args().length > 1 ? String.join(" ", java.util.Arrays.copyOfRange(c.args(), 1, c.args().length)) : "";
                        if (busy.get()) {
                            c.sender().sendMessage(notice("Backup or restore in progress.", Color.YELLOW));
                            return;
                        }
                        try {
                            long started = System.nanoTime();
                            startBackup(comment, true).whenComplete((slot, failure) -> {
                                double seconds = (System.nanoTime() - started) / 1_000_000_000.0;
                                TextComponent message = failure == null
                                        ? header().append("Created backup slot: ", Color.GREEN).append(slot, Color.AQUA)
                                                .append(String.format(Locale.ROOT, " in %.3f seconds.", seconds), Color.YELLOW).build()
                                        : notice("Backup failed: " + failure, Color.RED);
                                ctx.server().runOnMainThread(() -> c.sender().sendMessage(message));
                            });
                        } catch (Exception failure) {
                            ctx.logger().warning("Manual snapshot failed: " + failure);
                            c.sender().sendMessage(notice("Backup failed. Check the server log.", Color.RED));
                        }
                    } else if ("info".equalsIgnoreCase(sub) && c.args().length >= 2) {
                        Path zip = backupsDir.resolve(id + ".zip");
                        if (!isSlot(zip)) {
                            c.sender().sendMessage(notice("Unknown slot: " + id, Color.RED));
                            return;
                        }
                        c.sender().sendMessage(header().append("Backup info", Color.WHITE).build());
                        c.sender().sendMessage(slotDetails(id)
                                .append("  |  ", Color.DARK_GRAY).append(formatSize(Files.size(zip)), Color.GREEN).build());
                    } else if (usesSuggestion && c.args().length == 2) {
                        Path zip = backupsDir.resolve(id + ".zip");
                        if (!isSlot(zip)) {
                            c.sender().sendMessage(notice("Unknown slot: " + id, Color.RED));
                            return;
                        }
                        if (busy.get()) {
                            c.sender().sendMessage(notice("Backup or restore in progress.", Color.YELLOW));
                            return;
                        }
                        boolean restore = "restore".equalsIgnoreCase(sub);
                        if (restore && ctx.lifecycle().isManagedByExternalSupervisor()) {
                            c.sender().sendMessage(notice("Live restore is disabled under MCDReforged. Use " + zip.getFileName(), Color.YELLOW));
                            c.sender().sendMessage(slotDetails(id).build());
                            c.sender().sendMessage(notice("Stop the server and disable automatic restarts. Extract the ZIP into an empty directory and verify level.dat.", Color.GRAY));
                            c.sender().sendMessage(notice("Move the old world aside and rename the extracted directory to " + levelName + " before starting.", Color.GRAY));
                            return;
                        }
                        prepareAction(c.sender(), id, restore, zip);
                    } else {
                        c.sender().sendMessage(notice("Usage: /backup <make | list | info | delete | restore | confirm>", Color.YELLOW));
                    }
                })
                .build());
    }

    private static TextBuilder header() {
        return TextBuilder.create().append("[Backups] ", Color.GOLD);
    }

    private static TextComponent notice(String text, Color color) {
        return header().append(text, color).build();
    }

    static String formatSize(long bytes) {
        double mb = bytes / (1024.0 * 1024);
        if (bytes > 0 && mb < 0.01) return "<0.01 MB";
        return mb >= 1024 ? String.format(Locale.ROOT, "%.2f GB", mb / 1024)
                : String.format(Locale.ROOT, "%.2f MB", mb);
    }

    private TextBuilder slotDetails(String id) {
        int number = listSlotNames().indexOf(id) + 1;
        return slotLabel(number, readComment(id)).append("  " + id, Color.GRAY);
    }

    private TextBuilder slotLabel(int number, String comment) {
        TextBuilder label = TextBuilder.create().append(number > 0 ? "  Slot " + number : "  Slot", Color.AQUA);
        if (comment == null) return label.append("  Comment unavailable", Color.RED);
        if (comment.isEmpty()) return label.append("  No comment", Color.GRAY);
        return label.append("  " + (comment.startsWith("#") ? comment : "#" + comment), Color.YELLOW);
    }

    private String readComment(String id) {
        Path file = backupsDir.resolve(id + ".txt");
        if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) return "";
        try {
            return new String(Files.readAllBytes(file), StandardCharsets.UTF_8).trim();
        } catch (IOException failure) {
            ctx.logger().warning("Cannot read backup comment: " + failure);
            return null;
        }
    }

    @Override
    public void onWorldsLoaded(WorldContext context) {
        this.levelName = context.levelName();
        this.worldDirectory = context.worldDirectory().toAbsolutePath().normalize();
    }

    private static String senderKey(CommandSender sender) {
        return sender.isPlayer() && sender.playerUuid() != null
                ? "player:" + sender.playerUuid() : sender.isPlayer() + ":" + sender.name();
    }

    private static byte[] fingerprint(Path zip) throws IOException {
        try (InputStream in = Files.newInputStream(zip, LinkOption.NOFOLLOW_LINKS)) {
            MessageDigest hash = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[65536];
            int count;
            while ((count = in.read(buffer)) != -1) hash.update(buffer, 0, count);
            return hash.digest();
        } catch (NoSuchAlgorithmException impossible) {
            throw new AssertionError(impossible);
        }
    }

    private void prepareAction(CommandSender sender, String id, boolean restore, Path zip) throws IOException {
        String key = senderKey(sender);
        String comment = readComment(id);
        if (comment == null) {
            sender.sendMessage(notice("Cannot read the backup comment. Try again.", Color.RED));
            return;
        }
        PendingAction action = new PendingAction(id, restore, zip, comment);
        pending.values().removeIf(PendingAction::expired);
        pending.put(key, action);
        ctx.scheduler().runAsync(() -> {
            try {
                byte[] digest = fingerprint(zip);
                ctx.server().runOnMainThread(() -> {
                    if (pending.get(key) != action) return;
                    pending.remove(key);
                    sender.sendMessage(notice(restore ? "Restore will restart the server."
                            : "Delete this backup permanently?", restore ? Color.YELLOW : Color.RED));
                    int number = listSlotNames().indexOf(id) + 1;
                    sender.sendMessage(slotLabel(number, comment).append("  " + id, Color.GRAY).build());
                    sender.sendMessage(TextBuilder.create().appendClickable("  /backup confirm", Color.GREEN,
                            "Click to fill in the command, then press Enter", TextComponent.ClickAction.SUGGEST_COMMAND,
                            "/backup confirm " + action.token).append("  (expires in 60 seconds)", Color.GRAY).build());
                    action.requested = System.nanoTime();
                    action.digest = digest;
                    pending.put(key, action);
                });
            } catch (IOException failure) {
                ctx.logger().warning("Cannot read " + zip + ": " + failure);
                ctx.server().runOnMainThread(() -> {
                    if (pending.remove(key, action)) sender.sendMessage(notice("Cannot read the backup.", Color.RED));
                });
            }
        });
    }

    private void confirm(CommandSender sender, String token) {
        String key = senderKey(sender);
        PendingAction action = pending.get(key);
        if (action != null && token != null && !action.token.equals(token)) {
            sender.sendMessage(notice("That prompt is out of date. Use the latest prompt.", Color.YELLOW));
            return;
        }
        if (action != null && action.digest == null) {
            sender.sendMessage(notice("Wait for the confirmation prompt.", Color.YELLOW));
            return;
        }
        pending.remove(key);
        if (action == null || action.expired()) {
            sender.sendMessage(notice("No pending request. Select a backup to restore or delete first.", Color.YELLOW));
            return;
        }
        if (!busy.compareAndSet(false, true)) {
            sender.sendMessage(notice("Backup or restore in progress.", Color.YELLOW));
            return;
        }
        String id = action.id;
        Path zip = backupsDir.resolve(id + ".zip");
        try {
            actionLock = lockSlots();
            if (action.restore) {
                sender.sendMessage(slotDetails(id).append("  Verifying...", Color.YELLOW).build());
            }
            ctx.scheduler().runAsync(() -> {
                try {
                    if (!action.matches(zip) || !MessageDigest.isEqual(action.digest, fingerprint(zip))
                            || !action.matches(zip) || !action.comment.equals(readComment(id))) {
                        releaseActionLock();
                        ctx.server().runOnMainThread(() -> sender.sendMessage(
                                notice("Backup changed or disappeared. Select it again.", Color.RED)));
                        return;
                    }
                    if (action.restore) {
                        verifyArchive(zip);
                        ctx.server().runOnMainThread(() -> stageRestore(zip, sender));
                    } else {
                        if (actionLock == null) return;
                        Files.delete(zip);
                        deleteComment(id);
                        releaseActionLock();
                        ctx.server().runOnMainThread(() -> sender.sendMessage(notice("Deleted slot " + id, Color.GREEN)));
                    }
                } catch (IOException | RuntimeException failure) {
                    releaseActionLock();
                    ctx.logger().warning("Cannot complete backup request for " + zip + ": " + failure);
                    String message = action.restore ? "Archive verification failed. Restore cancelled."
                            : "Cannot complete deletion. Check the server log.";
                    ctx.server().runOnMainThread(() -> sender.sendMessage(notice(message, Color.RED)));
                }
            });
        } catch (IOException | RuntimeException failure) {
            releaseActionLock();
            String message = action.restore ? "Cannot start restore" : "Cannot complete deletion";
            ctx.logger().warning(message + ": " + failure);
            sender.sendMessage(notice(message + ". Check the server log.", Color.RED));
        }
    }

    private void stageRestore(Path zip, CommandSender sender) {
        if (actionLock == null) return;
        try {
            ctx.lifecycle().requestStagedRestore(zip, levelName, true);
        } catch (RuntimeException failure) {
            releaseActionLock();
            ctx.logger().warning("Cannot stage restore: " + failure);
            sender.sendMessage(notice("Could not stage restore.", Color.RED));
            return;
        }
        ctx.messages().broadcast(header().append("Restoring ", Color.YELLOW)
                .append(zip.getFileName().toString(), Color.AQUA).append("  Restarting server...", Color.YELLOW).build(), "backups");
    }

    @Override
    public void onShutdown(ShutdownContext context) {
        pending.clear();
        if (actionLock != null) releaseActionLock();
    }

    private void releaseActionLock() {
        FileChannel lock = actionLock;
        actionLock = null;
        try {
            if (lock != null) lock.close();
        } catch (IOException failure) {
            ctx.logger().warning("Cannot release action lock: " + failure);
        } finally {
            busy.set(false);
        }
    }

    private static void checkZipPath(String name) throws IOException {
        if (REGION_CHILD.matcher(name).lookingAt()) throw new IOException("Expected a region file: " + name);
        if (WORLD_DIRECTORY.matcher(name).matches()) throw new IOException("Expected a world directory: " + name);
        for (String part : name.split("/")) {
            if (part.getBytes(StandardCharsets.UTF_8).length > 255) {
                throw new IOException("ZIP path component exceeds 255 UTF-8 bytes: " + part);
            }
        }
    }

    private void verifyArchive(Path path) throws IOException {
        if (worldDirectory == null) throw new IOException("World directory unavailable");
        try (ZipFile archive = new ZipFile(path.toFile());
             ZipInputStream stream = new ZipInputStream(Files.newInputStream(path))) {
            Set<String> names = new HashSet<>();
            Set<String> directories = new HashSet<>();
            ZipEntry entry;
            while ((entry = stream.getNextEntry()) != null) {
                String name = entry.getName();
                checkZipPath(name);
                if (name.startsWith("session.lock/")) {
                    throw new IOException("World session.lock cannot be a directory");
                }
                if (worldDirectory.resolve(name).toString().getBytes(StandardCharsets.UTF_8).length > 4095) {
                    throw new IOException("Restored path exceeds 4095 UTF-8 bytes");
                }
                ZipEntry metadata = archive.getEntry(name);
                if (metadata == null || !names.add(name) || name.startsWith("/") || name.contains("\\")
                        || name.isEmpty() || name.contains("//") || ("/" + name + "/").contains("/./")
                        || ("/" + name + "/").contains("/../") || directories.contains(name)) {
                    throw new IOException("Invalid ZIP entry: " + name);
                }
                for (int slash = name.indexOf('/'); slash >= 0; slash = name.indexOf('/', slash + 1)) {
                    String parent = name.substring(0, slash);
                    if (names.contains(parent)) throw new IOException("File used as directory: " + parent);
                    directories.add(parent);
                }
                if (REGION_FILE.matcher(name).matches()) {
                    RegionData.validate(stream, metadata.getSize());
                }
                stream.closeEntry(); // Drain the entry and verify its CRC.
                if (entry.getCrc() != metadata.getCrc() || entry.getSize() != metadata.getSize()) {
                    throw new IOException("ZIP metadata mismatch: " + name);
                }
            }
            if (names.size() != archive.size() || !names.contains("level.dat")
                    || archive.getEntry("level.dat").getSize() <= 0) {
                throw new IOException("Incomplete world archive");
            }
            LevelData.validate(archive.getInputStream(archive.getEntry("level.dat")));
        }
    }

    public String makeBackup(String comment) throws Exception {
        return startBackup(comment, false).get();
    }

    private FileChannel lockSlots() throws IOException {
        FileChannel channel = FileChannel.open(ctx.dataDirectory().resolve("slots.lock"),
                StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
        try {
            if (channel.tryLock() == null) throw new IOException("Backup directory is in use");
            return channel;
        } catch (IOException | RuntimeException failure) {
            channel.close();
            throw failure;
        }
    }

    private void cleanAbandonedFiles() throws IOException {
        try (Stream<Path> paths = Files.list(backupsDir)) {
            for (Path path : (Iterable<Path>) paths::iterator) {
                String name = path.getFileName().toString();
                if (name.matches("[.]snapshot-[0-9]{1,20}") && Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)) {
                    removeSnapshot(path);
                } else if (name.endsWith(".zip.tmp") && SLOT.matcher(name.substring(0, name.length() - 8)).matches()
                        && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) {
                    Files.deleteIfExists(path);
                }
            }
        }
    }

    private void removeSnapshot(Path snapshot) {
        try (Stream<Path> files = Files.walk(snapshot)) {
            for (Path file : (Iterable<Path>) files.sorted(Comparator.reverseOrder())::iterator) {
                Files.deleteIfExists(file);
            }
        } catch (IOException | UncheckedIOException failure) {
            ctx.logger().warning("Cannot clean snapshot " + snapshot + ": " + failure);
        }
    }

    private CompletableFuture<String> startBackup(String comment, boolean announce) throws Exception {
        if (!busy.compareAndSet(false, true)) {
            throw new IllegalStateException("A backup operation is already in progress");
        }
        CompletableFuture<String> result = new CompletableFuture<>();
        try {
            int limit = maxSlots.get();
            FileChannel lock = lockSlots();
            Path snapshot;
            try {
                snapshot = Files.createTempDirectory(backupsDir, ".snapshot-");
            } catch (IOException | RuntimeException failure) {
                lock.close();
                throw failure;
            }
            result.whenComplete((slot, failure) -> {
                try (FileChannel held = lock) {
                    removeSnapshot(snapshot);
                } catch (IOException error) {
                    ctx.logger().warning("Cannot release backup lock: " + error);
                } finally {
                    busy.set(false);
                }
            });
            if (announce) {
                ctx.messages().broadcast(notice("The server is saving a backup...", Color.YELLOW), "backups");
            }
            ctx.worldSave().withConsistentSnapshot(world -> {
                try (Stream<Path> files = Files.walk(world)) {
                    for (Path file : (Iterable<Path>) files::iterator) {
                        if (file.equals(world.resolve("session.lock"))) {
                            if (!Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                                throw new IOException("Expected a regular session.lock file");
                            }
                            continue;
                        }
                        if (file.getFileName().toString().contains("\\")) {
                            throw new IOException("Cannot preserve backslash in ZIP path: " + file);
                        }
                        if (Files.isSymbolicLink(file)) {
                            throw new IOException("Cannot snapshot symbolic link: " + file);
                        }
                        if (!Files.isDirectory(file, LinkOption.NOFOLLOW_LINKS)
                                && !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
                            throw new IOException("Cannot snapshot special file: " + file);
                        }
                        if (!file.equals(world)) Files.copy(file, snapshot.resolve(world.relativize(file)));
                    }
                }
                Path level = snapshot.resolve("level.dat");
                if (!Files.isRegularFile(level) || Files.size(level) == 0) {
                    throw new IOException("World requires a nonempty level.dat");
                }
                LevelData.validate(Files.newInputStream(level));
            });
            ctx.scheduler().runAsync(() -> {
                try {
                    result.complete(writeArchive(snapshot, comment, limit));
                } catch (Exception failure) {
                    result.completeExceptionally(failure);
                }
            });
            return result;
        } catch (Exception failure) {
            result.completeExceptionally(failure);
            busy.set(false);
            throw failure;
        }
    }

    private String writeArchive(Path snapshot, String comment, int limit) throws IOException {
        String slotId = nextSlot("slot-" + SLOT_FMT.format(Instant.now()), listSlotNames());
        while (Files.exists(backupsDir.resolve(slotId + ".txt"), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(backupsDir.resolve(slotId + ".zip"), LinkOption.NOFOLLOW_LINKS)
                || Files.exists(backupsDir.resolve(slotId + ".zip.tmp"), LinkOption.NOFOLLOW_LINKS)) {
            slotId = incrementSlot(slotId);
        }
        Path targetZip = backupsDir.resolve(slotId + ".zip");
        Path tmpZip = backupsDir.resolve(slotId + ".zip.tmp");
        Path note = backupsDir.resolve(slotId + ".txt");
        boolean createdNote = false;
        try {
            zipDirectory(snapshot, tmpZip);
            verifyArchive(tmpZip);
            if (comment != null && !comment.trim().isEmpty()) {
                Files.createFile(note);
                createdNote = true;
                Files.write(note, comment.trim().getBytes(StandardCharsets.UTF_8));
            }
            Files.move(tmpZip, targetZip);
        } catch (IOException failure) {
            if (createdNote) Files.deleteIfExists(note);
            throw failure;
        } finally {
            Files.deleteIfExists(tmpZip);
        }
        try {
            pruneOldSlots(slotId, limit);
        } catch (IOException | UncheckedIOException failure) {
            ctx.logger().warning("Created " + slotId + " but could not prune old backups: " + failure);
        }
        return slotId;
    }

    public List<String> listSlotNames() {
        List<String> out = new ArrayList<>();
        try (Stream<Path> s = Files.list(backupsDir)) {
            s.filter(BackupsExtension::isSlot)
             .map(p -> p.getFileName().toString().replaceFirst("[.]zip$", ""))
             .sorted(BackupsExtension::newestFirst)
             .forEach(out::add);
        } catch (IOException failure) {
            throw new UncheckedIOException("Cannot list " + backupsDir + ": " + failure, failure);
        }
        return out;
    }

    static String nextSlot(String base, List<String> newestFirst) {
        if (newestFirst.isEmpty()) return base;
        String latest = newestFirst.get(0);
        String timestamp = latest.substring(0, 20);
        if (base.compareTo(timestamp) > 0) return base;
        return incrementSlot(latest);
    }

    private static String incrementSlot(String slot) {
        String timestamp = slot.substring(0, 20);
        String next = timestamp + "-" + suffix(slot).add(BigInteger.ONE);
        return SLOT.matcher(next).matches() ? next : timestamp;
    }

    static int newestFirst(String left, String right) {
        int time = right.substring(0, 20).compareTo(left.substring(0, 20));
        if (time != 0) return time;
        return suffix(right).compareTo(suffix(left));
    }

    private static BigInteger suffix(String slot) {
        return slot.length() == 20 ? BigInteger.ZERO : new BigInteger(slot.substring(21));
    }

    private static boolean isSlot(Path path) {
        String name = path.getFileName().toString();
        return name.endsWith(".zip") && SLOT.matcher(name.substring(0, name.length() - 4)).matches()
                && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS);
    }

    private void deleteComment(String slot) throws IOException {
        Path note = backupsDir.resolve(slot + ".txt");
        if (Files.isRegularFile(note, LinkOption.NOFOLLOW_LINKS)) Files.deleteIfExists(note);
    }

    private void pruneOldSlots(String published, int limit) throws IOException {
        List<String> slots = listSlotNames();
        if (slots.size() <= limit || !slots.remove(published)) return;
        int verified = 1;
        for (String slot : slots) {
            Path archive = backupsDir.resolve(slot + ".zip");
            if (verified < limit) {
                try {
                    verifyArchive(archive);
                    verified++;
                } catch (IOException | IllegalArgumentException failure) {
                    ctx.logger().warning("Skipping unreadable slot " + slot + " during retention: " + failure);
                }
            } else if (Files.deleteIfExists(archive)) {
                deleteComment(slot);
            }
        }
    }

    private static void zipDirectory(Path sourceDir, Path zipOut) throws IOException {
        try (ZipOutputStream zos = new ZipOutputStream(new FileOutputStream(zipOut.toFile()));
             Stream<Path> walk = Files.walk(sourceDir)) {
            for (Path p : (Iterable<Path>) walk::iterator) {
                if (p.equals(sourceDir)) continue;
                boolean directory = Files.isDirectory(p);
                String rel = sourceDir.relativize(p).toString().replace('\\', '/');
                if (directory) rel += "/";
                checkZipPath(rel);
                zos.putNextEntry(new ZipEntry(rel));
                if (!directory) Files.copy(p, zos);
                zos.closeEntry();
            }
        }
    }
}
